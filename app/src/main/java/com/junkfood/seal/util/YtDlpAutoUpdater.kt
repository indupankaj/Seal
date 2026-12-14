package com.junkfood.seal.util

import android.util.Log
import com.junkfood.seal.App.Companion.context
import com.junkfood.seal.util.PreferenceUtil.getBoolean
import com.junkfood.seal.util.PreferenceUtil.getLong
import com.junkfood.seal.util.PreferenceUtil.getString
import com.junkfood.seal.util.PreferenceUtil.updateBoolean
import com.junkfood.seal.util.PreferenceUtil.updateInt
import com.junkfood.seal.util.PreferenceUtil.updateLong
import com.junkfood.seal.util.PreferenceUtil.updateString
import com.yausername.youtubedl_android.YoutubeDL
import java.io.File
import java.util.zip.ZipFile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Videa: keeps yt-dlp up to date automatically (nightly channel by default), so that sites such as
 * YouTube keep working. Only contacts the yt-dlp release hosts that youtubedl-android already uses;
 * nothing about the user or their downloads is sent.
 */
object YtDlpAutoUpdater {
    private const val TAG = "YtDlpAutoUpdater"

    /** One-time migration marker for Videa 1.1. */
    private const val MIGRATION_KEY = "videa_ytdlp_auto_update_migrated_1_1"
    private const val DAY_MS = 86_400_000L
    private const val WEEK_MS = DAY_MS * 7

    private val mutex = Mutex()

    /** Completed once YoutubeDL.init() has finished (successfully or not). */
    private val initDone = CompletableDeferred<Unit>()

    /** True once an update attempt succeeded (updated or already up to date) in this process. */
    @Volatile var updatedThisSession = false
        private set

    @Volatile private var retryUpdateAttemptedThisSession = false

    /** Completed when the startup update attempt is finished (or skipped). */
    private val startupDone = CompletableDeferred<Unit>()

    fun onEngineInitialized() {
        initDone.complete(Unit)
    }

    fun onStartupUpdateFinished() {
        startupDone.complete(Unit)
    }

    /** Force auto-update ON and the nightly channel ONCE when upgrading from Videa 1.0. */
    fun migratePreferences() {
        try {
            doMigratePreferences()
        } catch (t: Throwable) {
            Log.w(TAG, "preference migration failed", t)
        }
    }

    private fun doMigratePreferences() {
        if (!PreferenceUtil.containsKey(MIGRATION_KEY)) {
            YT_DLP_AUTO_UPDATE.updateBoolean(true)
            YT_DLP_UPDATE_CHANNEL.updateInt(YT_DLP_NIGHTLY)
            // Old default interval was weekly; switch to daily unless the user picked another.
            if (
                !PreferenceUtil.containsKey(YT_DLP_UPDATE_INTERVAL) ||
                    YT_DLP_UPDATE_INTERVAL.getLong() == WEEK_MS
            ) {
                YT_DLP_UPDATE_INTERVAL.updateLong(DAY_MS)
            }
            PreferenceUtil.updateValue(MIGRATION_KEY, true)
        }
    }

    /**
     * Called on app start (in the background). Updates yt-dlp if auto-update is on and either it
     * was never updated or the configured interval has passed.
     */
    suspend fun updateOnAppStart() {
        try {
            initDone.await()
            if (!YT_DLP_AUTO_UPDATE.getBoolean()) return
            val neverUpdated = YT_DLP_VERSION.getString().isEmpty()
            val due =
                System.currentTimeMillis() >=
                    YT_DLP_UPDATE_TIME.getLong() + YT_DLP_UPDATE_INTERVAL.getLong()
            if (!neverUpdated && !due) return
            if (!PreferenceUtil.isNetworkAvailableForDownload()) return
            runUpdate(showToast = true)
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            // The automatic update must never be able to crash the app.
            Log.w(TAG, "startup yt-dlp update failed", t)
        }
    }

    /** Waits (bounded) for the startup update so the first fetch uses the fresh yt-dlp. */
    private fun awaitStartupUpdate() {
        if (!startupDone.isCompleted) {
            runBlocking { kotlinx.coroutines.withTimeoutOrNull(90_000L) { startupDone.await() } }
        }
    }

    private suspend fun runUpdate(showToast: Boolean): Boolean =
        mutex.withLock {
            runCatching { UpdateUtil.updateYtDlp() }
                .onSuccess { status ->
                    updatedThisSession = true
                    if (showToast) {
                        val v = currentVersion()
                        ToastUtil.makeToastSuspend(
                            if (status == YoutubeDL.UpdateStatus.DONE) "yt-dlp updated to " + v
                            else "yt-dlp is up to date (" + v + ")"
                        )
                    }
                }
                .onFailure {
                    Log.w(TAG, "yt-dlp update failed", it)
                    if (showToast) {
                        ToastUtil.makeToastSuspend(
                            "yt-dlp update failed: " + (it.message ?: it.javaClass.simpleName)
                        )
                    }
                }
                .isSuccess
        }

    /**
     * Runs [block]; if it fails with a YouTube-style error (e.g. "Please sign in", "Precondition
     * check failed", HTTP 400) and yt-dlp has not been updated yet in this session, updates yt-dlp
     * and retries [block] once.
     */
    fun <T> withRetryAfterUpdate(block: () -> Result<T>): Result<T> {
        awaitStartupUpdate()
        val first = block()
        val error = first.exceptionOrNull() ?: return first
        if (updatedThisSession || retryUpdateAttemptedThisSession) return first
        if (!isYoutubeRejection(error)) return first
        if (!YT_DLP_AUTO_UPDATE.getBoolean()) return first
        retryUpdateAttemptedThisSession = true
        runBlocking {
            initDone.await()
            runUpdate(showToast = true)
        }
        if (!updatedThisSession) return first
        return block()
    }

    private fun isYoutubeRejection(th: Throwable): Boolean {
        val m = th.message ?: return false
        return listOf(
                "Please sign in",
                "Precondition check failed",
                "HTTP Error 400",
                "HTTP Error 403",
                "Sign in to confirm",
                "Unable to download API page",
            )
            .any { m.contains(it, ignoreCase = true) }
    }

    /** Installed yt-dlp version: stored value, else library value, else read from the binary. */
    fun currentVersion(): String {
        YT_DLP_VERSION.getString().takeIf { it.isNotBlank() }?.let {
            return it
        }
        runCatching { YoutubeDL.getInstance().version(context) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?.let {
                YT_DLP_VERSION.updateString(it)
                return it
            }
        val dir = File(context.noBackupFilesDir, "youtubedl-android/yt-dlp")
        val regex = Regex("__version__\\s*=\\s*['\"]([^'\"]+)['\"]")
        runCatching {
                val zip = File(dir, "yt-dlp")
                if (zip.isFile) {
                    ZipFile(zip).use { z ->
                        z.getEntry("yt_dlp/version.py")?.let { e ->
                            regex
                                .find(z.getInputStream(e).bufferedReader().readText())
                                ?.groupValues
                                ?.get(1)
                        }
                    }
                } else null
            }
            .getOrNull()
            ?.let {
                return it + " (bundled)"
            }
        runCatching {
                File(dir, "yt_dlp/version.py").takeIf { it.isFile }?.readText()?.let {
                    regex.find(it)?.groupValues?.get(1)
                }
            }
            .getOrNull()
            ?.let {
                return it + " (bundled)"
            }
        return "unknown"
    }
}

package com.junkfood.seal.util

import androidx.annotation.CheckResult

object SponsorUtil {
    // Videa: the upstream sponsor list (fetched from GitHub with the upstream author's token) is
    // disabled so the app makes no network calls on its own besides downloads and yt-dlp updates.
    @CheckResult
    fun getSponsors(): Result<SponsorData> =
        Result.failure(UnsupportedOperationException("Sponsor list disabled in Videa"))
}

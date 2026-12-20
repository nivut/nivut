package org.nivut.app.mdm

import android.content.Context
import org.nivut.app.NivutApplication
import org.nivut.app.util.PrefsHelper

/**
 * Network (DNS) blocking of **Spotify images, video and Canvas**, keeping the **music working**. It
 * cuts the CDN subdomains that serve cover art, artist photos, playlist mosaics, videos /
 * video-podcasts and the "Canvas" loops that play behind the songs.
 *
 * How it works:
 *  - Spotify audio lives on `scdn.co` (e.g. `audio-fa.scdn.co`), which stays allowed. In the DNS
 *    trie ([org.nivut.app.dns.DomainRuleTrie]) a more specific `FORCE_BLOCK` rule beats the `ALLOW`
 *    of the parent domain, so here we block ONLY these image/video subdomains and NEVER the whole
 *    `scdn.co` (otherwise the music would drop).
 *  - [WhitelistManager.currentRules] adds these domains as `FORCE_BLOCK` when the switch is on, in
 *    both whitelist and blacklist mode.
 *
 * Usage note:
 *  - It is worth clearing the Spotify cache ONCE on the device (Settings -> Apps -> Spotify ->
 *    Storage -> Clear cache) to drop cover art already downloaded; otherwise saved covers keep
 *    showing until the cache is refreshed.
 *
 * Known limits (DNS-only blocking; validate on a real phone):
 *  - A DNS block does not stop connections to a literal IP or encrypted DNS (DoH/DoT). The device
 *    filtering VPN mitigates this on another layer, but it is worth verifying.
 *  - If Spotify moves these images to a new host, it would have to be added here.
 */
object SpotifyMediaPolicy {

    const val KEY_ENABLED = "spotify_block_media"

    /**
     * Spotify CDN subdomains that serve ONLY images, video and Canvas. The audio
     * (`audio-fa.scdn.co` and the like) is NOT in this list and stays open.
     */
    val BLOCK_DOMAINS: List<String> = listOf(
        // Images (cover art, artist photos, mosaics, section covers)
        "i.scdn.co",
        "mosaic.scdn.co",
        "seed-mix-image.spotifycdn.com",
        "charts-images.scdn.co",
        "lineup-images.scdn.co",
        "dailymix-images.scdn.co",
        "thisis-images.scdn.co",
        "newjams-images.scdn.co",
        // Video and Canvas
        "video-fa.scdn.co",
        "canvaz.scdn.co"
    )

    fun isEnabled(context: Context): Boolean = try {
        NivutApplication.isStorageUnlocked(context) &&
            PrefsHelper.getMdmPrefs(context).getBoolean(KEY_ENABLED, false)
    } catch (_: Throwable) {
        false
    }

    fun setEnabled(context: Context, value: Boolean) {
        try {
            PrefsHelper.getMdmPrefs(context).edit().putBoolean(KEY_ENABLED, value).apply()
        } catch (_: Throwable) {}
    }
}

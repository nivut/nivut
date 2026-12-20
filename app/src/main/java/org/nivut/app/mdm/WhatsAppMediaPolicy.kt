package org.nivut.app.mdm

import android.content.Context
import org.nivut.app.NivutApplication
import org.nivut.app.util.PrefsHelper

/**
 * **WhatsApp media blocking over the network (DNS)**: cuts WhatsApp's media transfer server
 * (`mmg.whatsapp.net`) so images, videos, documents and audio can no longer be **downloaded or
 * uploaded**, while text chat and calls keep working.
 *
 * How it works:
 *  - `mmg.whatsapp.net` is a subdomain of `whatsapp.net`, which is normally allowed (chat needs
 *    it). In the DNS trie ([org.nivut.app.dns.DomainRuleTrie]) a more specific `FORCE_BLOCK` rule
 *    beats the `ALLOW` of the parent domain, so text chat stays open and only the media channel
 *    is cut.
 *  - [WhitelistManager.currentRules] adds these domains as `FORCE_BLOCK` when the switch is on,
 *    in both whitelist and blacklist mode.
 *
 * Known limits (DNS-only blocking; validate on a real phone):
 *  - WhatsApp also serves some media over `fbcdn.net` (dynamic hosts like `media-*.cdn.fbcdn.net`),
 *    a shared CDN: it cannot be cut by DNS without risking other apps, so it is not included here.
 *  - Voice messages and, depending on the version, thumbnails/profile photos also fall, because
 *    they share the same media server.
 *  - A DNS block does not stop connections to a literal IP or encrypted DNS (DoH/DoT). The device
 *    filtering VPN mitigates this on another layer, but it is worth verifying.
 */
object WhatsAppMediaPolicy {

    const val KEY_ENABLED = "whatsapp_block_media"

    /**
     * WhatsApp media transfer server. A subdomain of `whatsapp.net` (allowed for chat): only this
     * one is blocked, not the parent domain.
     */
    val BLOCK_DOMAINS: List<String> = listOf(
        "mmg.whatsapp.net"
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

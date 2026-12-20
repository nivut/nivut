package org.nivut.app.mdm

import android.content.Context
import org.nivut.app.NivutApplication
import org.nivut.app.util.PrefsHelper

/**
 * Network (DNS) blocking of **WhatsApp group invite links** (`chat.whatsapp.com`), to stop joining
 * groups through a shared link. Chat, calls and everything else keep working: only the invite host
 * is cut.
 *
 * How it works:
 *  - `chat.whatsapp.com` is the host behind every "Join group" invite link. It is independent of
 *    the chat/media hosts (`*.whatsapp.net`), so blocking it does not affect messaging.
 *  - [WhitelistManager.currentRules] adds it as `FORCE_BLOCK` when the switch is on, in both
 *    whitelist and blacklist mode.
 *
 * Known limits (DNS-only blocking; validate on a real phone):
 *  - A DNS block does not stop connections to a literal IP or encrypted DNS (DoH/DoT). The device
 *    filtering VPN mitigates this on another layer, but it is worth verifying.
 */
object WhatsAppGroupLinkPolicy {

    const val KEY_ENABLED = "whatsapp_block_group_links"

    val BLOCK_DOMAINS: List<String> = listOf(
        "chat.whatsapp.com"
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

package org.nivut.app.util

import android.content.Context
import org.nivut.app.R

/**
 * Texts of the Play Store "surgical window" (curtains that leave only the Install/Update
 * button visible). Resolved from string resources, so they follow the system language.
 */
object SurgicalText {

    enum class Key {
        SURGICAL_LOADING,
        SURGICAL_TAP_INSTALL,
        SURGICAL_SEARCHING,
        SURGICAL_RETRY,
        SURGICAL_RETURN_STORE,
        SURGICAL_SCROLL_DOWN,
        SURGICAL_AUTH_HINT,
        SURGICAL_CANCEL_FAILED
    }

    fun t(context: Context, key: Key, vararg args: Any): String {
        val id = when (key) {
            Key.SURGICAL_LOADING -> R.string.surgical_loading
            Key.SURGICAL_TAP_INSTALL -> R.string.surgical_tap_install
            Key.SURGICAL_SEARCHING -> R.string.surgical_searching
            Key.SURGICAL_RETRY -> R.string.surgical_retry
            Key.SURGICAL_RETURN_STORE -> R.string.surgical_return_store
            Key.SURGICAL_SCROLL_DOWN -> R.string.surgical_scroll_down
            Key.SURGICAL_AUTH_HINT -> R.string.surgical_auth_hint
            Key.SURGICAL_CANCEL_FAILED -> R.string.surgical_cancel_failed
        }
        return if (args.isEmpty()) context.getString(id) else context.getString(id, *args)
    }
}

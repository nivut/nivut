package org.nivut.app.util

import android.content.Context
import androidx.annotation.StringRes

/**
 * Access to localized strings from code that has no [Context] at hand (pure policy objects,
 * data classes). Resolves against the application context, so the text follows the current
 * system language (Hebrew by default, English when the system language is English).
 */
object AppText {
    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext ?: context
    }

    fun get(@StringRes id: Int, vararg args: Any): String = try {
        val ctx = appContext
        when {
            ctx == null -> ""
            args.isEmpty() -> ctx.getString(id)
            else -> ctx.getString(id, *args)
        }
    } catch (_: Exception) {
        ""
    }
}

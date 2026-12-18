package org.nivut.app.ui.launcher

import android.content.Context
import android.content.Intent
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.ui.graphics.Color
import org.nivut.app.R
import org.nivut.app.ui.verification.GoogleVerificationActivity

/**
 * Standalone "Google verification" tile for the kosher launcher grid and keypad mode.
 *
 * The kosher launcher excludes Nivut's own package when listing installed apps so the admin
 * panel is never exposed. This tile opens only [GoogleVerificationActivity] (a confined
 * viewer with no access to the admin panel), so users see it as a separate app, just like
 * in a standard launcher.
 */
object GoogleVerifyTile {

    const val PACKAGE = "org.nivut.app.googleverify"

    fun item(context: Context): AppItem {
        val intent = Intent(context, GoogleVerificationActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        return AppItem(
            packageName = PACKAGE,
            label = context.getString(R.string.ui_app_google_verify),
            launchIntent = intent,
            kosherIcon = LauncherAppIcon(
                label = context.getString(R.string.ui_app_google_verify),
                icon = Icons.Filled.QrCodeScanner,
                gradientStart = Color(0xFFFFB74D),
                gradientEnd = Color(0xFFE65100)
            ),
            resolveInfo = null
        )
    }
}

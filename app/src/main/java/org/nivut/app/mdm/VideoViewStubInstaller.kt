package org.nivut.app.mdm

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

/**
 * Enables or disables [org.nivut.app.ui.stub.VideoViewStubActivity], the stub that claims
 * ACTION_VIEW of video MIME types. Driven by the optional WhatsApp video/GIF sub-switch
 * ([WhatsAppVideoPolicy.KEY_INTENT_BLOCK]). The component ships disabled in the manifest, so when
 * the switch is off it does not participate in any chooser.
 */
object VideoViewStubInstaller {

    private const val STUB_CLASS = "org.nivut.app.ui.stub.VideoViewStubActivity"

    fun apply(context: Context, enabled: Boolean) {
        val ctx = context.applicationContext ?: context
        val comp = ComponentName(ctx, STUB_CLASS)
        val state = if (enabled) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        try {
            ctx.packageManager.setComponentEnabledSetting(comp, state, PackageManager.DONT_KILL_APP)
        } catch (_: Throwable) {}
    }
}

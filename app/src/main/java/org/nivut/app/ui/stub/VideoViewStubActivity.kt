package org.nivut.app.ui.stub

import android.app.Activity
import android.os.Bundle

/**
 * Invisible stub that claims ACTION_VIEW of video MIME types and finishes immediately, to deflect
 * opening a video from an external app (Gallery, Files, a player, etc.).
 *
 * It is DISABLED by default and only enabled by the optional WhatsApp video/GIF sub-switch (see
 * [org.nivut.app.mdm.WhatsAppVideoPolicy] and [org.nivut.app.mdm.VideoViewStubInstaller]).
 *
 * BEST-EFFORT: a stub cannot force-win the intent chooser on every Android version, so on some
 * devices the system may still offer another video app. Validate on a real phone.
 */
class VideoViewStubActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        finish()
    }
}

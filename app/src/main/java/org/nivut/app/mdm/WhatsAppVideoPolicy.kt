package org.nivut.app.mdm

import android.content.Context
import android.os.Environment
import org.nivut.app.NivutApplication
import org.nivut.app.util.PrefsHelper
import java.io.File

/**
 * Selective blocking of **WhatsApp videos and GIFs**, keeping PDFs, photos, voice notes and audio
 * working. This is the lighter counterpart to [WhatsAppMediaPolicy] (which cuts the whole media
 * server, "text & calls only"): here chat media keeps flowing, only video and GIF are targeted.
 *
 * It works on four layers, all gated behind the same switch ([KEY_ENABLED]):
 *  1. DNS: GIF sources `tenor.com` and `giphy.com` are FORCE_BLOCK-ed (see
 *     [WhitelistManager.currentRules]).
 *  2. Folder cleaning: a FileObserver in the watchdog foreground service deletes files that land in
 *     ONLY the "WhatsApp Video" and "WhatsApp Animated Gifs" folders (see [mediaFolders]). It never
 *     touches Documents, Images, Voice Notes or Audio. Needs MANAGE_EXTERNAL_STORAGE on Android 11+.
 *  3. Accessibility: a BEST-EFFORT bounce of WhatsApp's in-app video viewer (see
 *     NivutAccessibilityService). WhatsApp shows photos AND videos in the same MediaView activity,
 *     so detection relies on spotting a video-only node (player/seekbar). The view ids are obfuscated
 *     and change between WhatsApp versions, so THIS MUST BE VERIFIED/TUNED ON A REAL DEVICE. When in
 *     doubt it does NOT bounce, to never close a photo by mistake.
 *  4. Optional external intents: a separate switch ([KEY_INTENT_BLOCK]) installs a stub activity that
 *     claims ACTION_VIEW of video MIME types and finishes immediately (best-effort; it cannot
 *     force-win the chooser on every Android version).
 *
 * All of this is DNS/accessibility/file level and must be validated on a real phone.
 */
object WhatsAppVideoPolicy {

    const val KEY_ENABLED = "whatsapp_block_video_gif"
    const val KEY_INTENT_BLOCK = "whatsapp_block_external_video_intents"

    /** GIF sources used by WhatsApp's GIF search. Blocked by DNS when the switch is on. */
    val BLOCK_DOMAINS: List<String> = listOf(
        "tenor.com",
        "giphy.com"
    )

    /** WhatsApp packages whose media folders are watched. */
    private val PACKAGES = listOf("com.whatsapp", "com.whatsapp.w4b")

    /** Video and GIF file extensions deleted from the watched folders. */
    val VIDEO_GIF_EXTENSIONS = setOf("mp4", "3gp", "mkv", "mov", "avi", "webm", "gif")

    /**
     * Pure name test used by [WhatsAppMediaCleaner] to decide what to delete. True ONLY for the
     * video/GIF extensions in [VIDEO_GIF_EXTENSIONS]. Everything else is preserved: audio
     * (opus/mp3/m4a/aac/ogg/wav), voice notes, documents (pdf/doc/docx), and images including
     * `.webp` stickers. Case-insensitive; a name with no extension is kept.
     */
    fun isVideoOrGifFileName(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in VIDEO_GIF_EXTENSIONS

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

    fun isIntentBlockEnabled(context: Context): Boolean = try {
        NivutApplication.isStorageUnlocked(context) &&
            PrefsHelper.getMdmPrefs(context).getBoolean(KEY_INTENT_BLOCK, false)
    } catch (_: Throwable) {
        false
    }

    fun setIntentBlockEnabled(context: Context, value: Boolean) {
        try {
            PrefsHelper.getMdmPrefs(context).edit().putBoolean(KEY_INTENT_BLOCK, value).apply()
        } catch (_: Throwable) {}
    }

    /**
     * The EXACT "WhatsApp Video" and "WhatsApp Animated Gifs" folders to watch, for every WhatsApp
     * package and for both the modern (`Android/media/<pkg>/...`) and the legacy (Android <= 10,
     * `/sdcard/WhatsApp/...`) layouts. Only folders that currently exist are returned. This list
     * deliberately contains NO Documents / Images / Voice Notes / Audio folder.
     */
    fun mediaFolders(): List<File> {
        val ext = Environment.getExternalStorageDirectory() ?: return emptyList()
        val out = ArrayList<File>(8)
        for (pkg in PACKAGES) {
            // Folder label WhatsApp uses: "WhatsApp" for com.whatsapp, "WhatsApp Business" for w4b.
            val label = if (pkg == "com.whatsapp.w4b") "WhatsApp Business" else "WhatsApp"
            val videoLabel = if (pkg == "com.whatsapp.w4b") "WhatsApp Business Video" else "WhatsApp Video"
            val gifLabel =
                if (pkg == "com.whatsapp.w4b") "WhatsApp Business Animated Gifs" else "WhatsApp Animated Gifs"

            // Modern scoped layout (Android 11+): Android/media/<pkg>/<label>/Media/<sub>
            val modernBase = File(ext, "Android/media/$pkg/$label/Media")
            out.add(File(modernBase, videoLabel))
            out.add(File(modernBase, gifLabel))

            // Legacy layout (Android <= 10): /sdcard/<label>/Media/<sub>
            val legacyBase = File(ext, "$label/Media")
            out.add(File(legacyBase, videoLabel))
            out.add(File(legacyBase, gifLabel))
        }
        return out.filter { it.isDirectory }
    }
}

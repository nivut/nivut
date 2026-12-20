package org.nivut.app.mdm

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.FileObserver
import java.io.File

/**
 * Deletes WhatsApp videos and GIFs as they land, watching ONLY the "WhatsApp Video" and
 * "WhatsApp Animated Gifs" folders (see [WhatsAppVideoPolicy.mediaFolders]). It NEVER touches
 * Documents, Images, Voice Notes or Audio folders.
 *
 * It is one of the layers of the [WhatsAppVideoPolicy] switch. It is a no-op unless BOTH the switch
 * is on AND all-files access is granted (Android 11+ needs MANAGE_EXTERNAL_STORAGE; the dashboard
 * requests it when the switch is turned on). It runs inside the watchdog foreground service
 * lifecycle, which calls [sync] on create / start and [stop] on destroy.
 *
 * Limits (validate on a real phone): WhatsApp folder names and the business layout
 * ("WhatsApp Business ...") can vary by app version; [WhatsAppVideoPolicy.mediaFolders] only returns
 * folders that currently exist. FileObserver fires only for local filesystem changes.
 */
object WhatsAppMediaCleaner {

    private val observers = ArrayList<FileObserver>()
    @Volatile private var active = false

    fun hasAllFilesAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try { Environment.isExternalStorageManager() } catch (_: Throwable) { false }
        } else {
            // Pre-Android 11: the legacy external-storage model lets the FileObserver work.
            true
        }

    /** Starts or stops the observers to match the current switch + permission state. Idempotent. */
    @Synchronized
    fun sync(context: Context) {
        val on = WhatsAppVideoPolicy.isEnabled(context) && hasAllFilesAccess()
        if (on) start() else stop()
    }

    @Synchronized
    private fun start() {
        // Already watching: re-sweep in case the folders only appeared now (first video received).
        if (active) {
            sweepAll()
            return
        }
        val folders = WhatsAppVideoPolicy.mediaFolders()
        if (folders.isEmpty()) return
        for (dir in folders) {
            sweep(dir)
            try {
                val obs = makeObserver(dir)
                obs.startWatching()
                observers.add(obs)
            } catch (_: Throwable) {}
        }
        active = observers.isNotEmpty()
    }

    @Synchronized
    fun stop() {
        for (o in observers) try { o.stopWatching() } catch (_: Throwable) {}
        observers.clear()
        active = false
    }

    private fun sweepAll() {
        for (dir in WhatsAppVideoPolicy.mediaFolders()) sweep(dir)
    }

    private fun sweep(dir: File) {
        val files = try { dir.listFiles() } catch (_: Throwable) { null } ?: return
        for (f in files) deleteIfVideoGif(f)
    }

    private fun deleteIfVideoGif(f: File) {
        try {
            if (!f.isFile) return
            if (f.extension.lowercase() in WhatsAppVideoPolicy.VIDEO_GIF_EXTENSIONS) f.delete()
        } catch (_: Throwable) {}
    }

    private fun makeObserver(dir: File): FileObserver {
        val mask = FileObserver.CREATE or FileObserver.MOVED_TO or FileObserver.CLOSE_WRITE
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            object : FileObserver(dir, mask) {
                override fun onEvent(event: Int, path: String?) {
                    if (path == null) return
                    deleteIfVideoGif(File(dir, path))
                }
            }
        } else {
            @Suppress("DEPRECATION")
            object : FileObserver(dir.absolutePath, mask) {
                override fun onEvent(event: Int, path: String?) {
                    if (path == null) return
                    deleteIfVideoGif(File(dir, path))
                }
            }
        }
    }
}

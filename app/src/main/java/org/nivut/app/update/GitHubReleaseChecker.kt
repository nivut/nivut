package org.nivut.app.update

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONObject
import org.nivut.app.util.PrefsHelper
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

/**
 * Aviso de versión nueva de Nivut publicada en GitHub.
 *
 * Es la ÚNICA petición de red que Nivut hace por su cuenta:
 * `GET https://api.github.com/repos/nivut/nivut/releases/latest`, como mucho una vez por día
 * (WorkManager periódico de 24 h, con red, más un freno por fecha del último chequeo).
 *
 * Compara `tag_name` (`v1.2.3`) con el `versionName` instalado y, si es más nuevo, muestra UNA
 * notificación por versión que abre la página del release en el navegador. No descarga ni
 * instala nada: actualizar queda en manos de quien administra el equipo.
 *
 * Se puede apagar desde el panel local (Opciones avanzadas); viene encendido.
 */
object GitHubReleaseChecker {

    const val API_URL = "https://api.github.com/repos/nivut/nivut/releases/latest"
    const val RELEASES_PAGE_URL = "https://github.com/nivut/nivut/releases/latest"

    private const val TAG = "GitHubReleaseChecker"
    private const val WORK_NAME = "NivutGitHubReleaseCheck"
    private const val CHANNEL_ID = "nivut_app_updates"
    private const val NOTIFICATION_ID = 7301

    const val KEY_ENABLED = "github_release_check_enabled"
    private const val KEY_LAST_CHECK_AT = "github_release_last_check_at"
    private const val KEY_LAST_NOTIFIED_TAG = "github_release_last_notified_tag"
    private const val KEY_LAST_SEEN_TAG = "github_release_last_seen_tag"

    /** Margen bajo 24 h para no saltear un día por el corrimiento de WorkManager. */
    private const val MIN_INTERVAL_MS = 20L * 60L * 60L * 1000L
    private const val TIMEOUT_MS = 15_000
    private const val MAX_BODY_BYTES = 256 * 1024

    fun isEnabled(context: Context): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        PrefsHelper.getMdmPrefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (enabled) schedule(context) else cancel(context)
    }

    /** Último tag visto en GitHub (para mostrarlo en el panel local), o null. */
    fun lastSeenTag(context: Context): String? =
        PrefsHelper.getMdmPrefs(context).getString(KEY_LAST_SEEN_TAG, null)

    /** Programa (o deja como está) el chequeo diario. Si está apagado, lo cancela. Nunca lanza. */
    fun schedule(context: Context) {
        try {
            val ctx = context.applicationContext
            if (!isEnabled(ctx)) {
                cancel(ctx)
                return
            }
            val request = PeriodicWorkRequestBuilder<CheckWorker>(24, TimeUnit.HOURS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .build()
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Could not schedule the version check: ${t.message}")
        }
    }

    fun cancel(context: Context) {
        try {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK_NAME)
        } catch (t: Throwable) {
            Log.w(TAG, "Could not cancel the version check: ${t.message}")
        }
    }

    /** Hace el chequeo si está encendido y pasó el intervalo mínimo. Corre en un hilo de fondo. */
    internal fun checkNow(context: Context) {
        val ctx = context.applicationContext
        if (!isEnabled(ctx)) return
        val prefs = PrefsHelper.getMdmPrefs(ctx)
        val now = System.currentTimeMillis()
        val last = prefs.getLong(KEY_LAST_CHECK_AT, 0L)
        if (last in 1L..now && now - last < MIN_INTERVAL_MS) return
        prefs.edit().putLong(KEY_LAST_CHECK_AT, now).apply()

        val latest = fetchLatest() ?: return
        prefs.edit().putString(KEY_LAST_SEEN_TAG, latest.tag).apply()

        val installed = installedVersionName(ctx)
        if (!ReleaseVersion.isNewer(latest.tag, installed)) return
        if (prefs.getString(KEY_LAST_NOTIFIED_TAG, null) == latest.tag) return
        if (notifyNewVersion(ctx, latest)) {
            prefs.edit().putString(KEY_LAST_NOTIFIED_TAG, latest.tag).apply()
        }
    }

    private class Latest(val tag: String, val pageUrl: String)

    private fun fetchLatest(): Latest? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(API_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                instanceFollowRedirects = true
                useCaches = false
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "Nivut-Android")
            }
            if (conn !is HttpsURLConnection) return null
            if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                Log.i(TAG, "GitHub responded with ${conn.responseCode}")
                return null
            }
            val bytes = conn.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_BODY_BYTES) return null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
            val json = JSONObject(String(bytes, Charsets.UTF_8))
            val tag = json.optString("tag_name").trim()
            if (tag.isEmpty() || ReleaseVersion.parse(tag) == null) return null
            // Solo se abre una página de github.com: nunca una URL arbitraria de la respuesta.
            val html = json.optString("html_url").trim()
            val page = if (html.startsWith("https://github.com/nivut/nivut/releases/")) html else RELEASES_PAGE_URL
            Latest(tag, page)
        } catch (t: Throwable) {
            Log.i(TAG, "Could not query the latest version: ${t.message}")
            null
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) { }
        }
    }

    private fun installedVersionName(context: Context): String? = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    } catch (_: Exception) {
        null
    }

    private fun notifyNewVersion(context: Context, latest: Latest): Boolean {
        return try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        context.getString(org.nivut.app.R.string.release_channel_name),
                        NotificationManager.IMPORTANCE_DEFAULT
                    )
                )
            }
            val view = Intent(Intent.ACTION_VIEW, Uri.parse(latest.pageUrl)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pi = PendingIntent.getActivity(context, NOTIFICATION_ID, view, flags)
            val text = context.getString(org.nivut.app.R.string.release_notif_text, latest.tag)
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(context.getString(org.nivut.app.R.string.release_notif_title, latest.tag))
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIFICATION_ID, notification)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Could not show the new-version notice: ${t.message}")
            false
        }
    }

    /** Worker de WorkManager: delega en [checkNow]. Siempre devuelve éxito (reintenta mañana). */
    class CheckWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
        override fun doWork(): Result {
            try {
                checkNow(applicationContext)
            } catch (t: Throwable) {
                Log.w(TAG, "Version check failed: ${t.message}")
            }
            return Result.success()
        }
    }
}

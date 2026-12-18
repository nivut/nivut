package org.nivut.app.mdm

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import org.nivut.app.R
import org.nivut.app.util.AppText

/**
 * Notifications for the setup period and the profile choice.
 * Tapping a notification opens Nivut's PIN screen (the profile picker asks for the PIN).
 */
object ProfileNotifier {

    const val CHANNEL_ID = "nivut_profile_choice"
    private const val ID_REMIND = 9101
    private const val ID_ENDED = 9102

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.profile_channel_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply { description = context.getString(R.string.profile_channel_desc) }
            nm.createNotificationChannel(channel)
        } catch (_: Exception) { }
    }

    private fun openNivut(context: Context): PendingIntent {
        val intent = Intent(context, org.nivut.app.ui.auth.LoginActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        return PendingIntent.getActivity(
            context, 9100, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun post(context: Context, id: Int, title: String, text: String) {
        try {
            ensureChannel(context)
            val n = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(openNivut(context))
                .setAutoCancel(true)
                .build()
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(id, n)
        } catch (e: Exception) {
            android.util.Log.w("ProfileNotifier", "Could not show the notification: ${e.message}")
        }
    }
    /** "Time is running out: choose a profile". */
    /** "Faltan X: elegí perfil". */
    fun notifyChooseBeforeGraceEnds(context: Context, remainingMs: Long) {
        post(
            context, ID_REMIND,
            context.getString(R.string.grace_remind_title),
            context.getString(R.string.grace_remind_text, formatRemaining(remainingMs))
        )
    }
    /** The setup period ended: with the chosen profile, or Profile 1 by default. */
    /** La gracia terminó: con el perfil elegido, o con el Perfil 1 por omisión. */
    fun notifyGraceEnded(context: Context, profileId: String, isFallback: Boolean) {
        val label = EnrollmentProfiles.byId(profileId)?.label ?: profileId
        val text = if (isFallback) {
            context.getString(R.string.grace_ended_fallback_text)
        } else {
            context.getString(R.string.grace_ended_chosen_text, label)
        }
        post(context, ID_ENDED, context.getString(R.string.grace_ended_title), text)
    }

    /**
     * Localized remaining time ("2 d 3 h", "5 h 10 min", "12 min" in English). Without an
     * application context (JVM tests) it falls back to the English format.
     */
    fun formatRemaining(ms: Long): String {
        val min = (maxOf(0L, ms) / 60000L).toInt()
        return when {
            min >= 1440 -> {
                val d = min / 1440
                val h = (min % 1440) / 60
                AppText.get(R.string.duration_days_hours, d, h).ifEmpty { "$d d $h h" }
            }
            min >= 60 -> {
                val h = min / 60
                val m = min % 60
                AppText.get(R.string.duration_hours_minutes, h, m).ifEmpty { "$h h $m min" }
            }
            else -> AppText.get(R.string.duration_minutes, min).ifEmpty { "$min min" }
        }
    }
}

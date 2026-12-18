package org.nivut.app.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.nivut.app.ui.auth.LoginActivity
import org.nivut.app.ui.emergency.EmergencyActivity

class SecretCodeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == "android.provider.Telephony.SECRET_CODE") {
            val host = intent.data?.host ?: return
            when (host) {
                "64888" -> {
                    val appIntent = Intent(context, LoginActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    }
                    context.startActivity(appIntent)
                }
                "78742" -> {
                    val emergencyIntent = Intent(context, EmergencyActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    }
                    context.startActivity(emergencyIntent)
                }
            }
        }
    }
}

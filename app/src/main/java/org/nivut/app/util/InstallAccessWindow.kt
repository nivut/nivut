package org.nivut.app.util

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.os.UserManager
import android.util.Log

/**
 * Ventana corta de instalación para una sesión local de `PackageInstaller` como Device Owner
 * (hoy la usa la autorreparación de la accesibilidad, que reinstala el propio APK).
 *
 * Levanta `DISALLOW_INSTALL_APPS` / `DISALLOW_INSTALL_UNKNOWN_SOURCES` solo después de dejar
 * programado el cierre de seguridad (`INSTALL_SAFETY_TIMEOUT` en `PackageReceiver`, 2 min).
 * Si el cierre no se puede programar, no se relaja nada. El resultado de la sesión lo recibe
 * `PackageInstallStatusReceiver`, que vuelve a poner las restricciones.
 *
 * Es local: no descarga nada ni habla con ningún servidor.
 */
object InstallAccessWindow {

    private const val TAG = "InstallAccessWindow"
    private const val SAFETY_REQUEST_CODE = 9922
    private const val SAFETY_TIMEOUT_MS = 120_000L

    fun prepareTemporaryInstallAccess(context: Context): Boolean {
        try {
            PrefsHelper.getMdmPrefs(context)
                .edit()
                .putBoolean("mdm_install_in_progress", true)
                // Identidad de ESTA ventana para la red de seguridad de
                // UpdateFlowManager.healStaleInstall (la alarma no sobrevive a un reinicio).
                .putLong(UpdateFlowManager.KEY_INSTALL_STARTED_AT, System.currentTimeMillis())
                .apply()

            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
                ?: throw IllegalStateException("DevicePolicyManager no disponible")
            val adminComponent = ComponentName(context, org.nivut.app.receiver.NivutAdminReceiver::class.java)
            if (!dpm.isDeviceOwnerApp(context.packageName)) {
                throw IllegalStateException("Nivut is not the device owner")
            }
            if (!scheduleInstallSafetyTimeout(context)) {
                throw IllegalStateException("Could not schedule the install safety close")
            }
            dpm.clearUserRestriction(adminComponent, UserManager.DISALLOW_INSTALL_APPS)
            dpm.clearUserRestriction(adminComponent, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES)
            // Esperar a que Android propague el cambio de política antes de createSession.
            Thread.sleep(500)
            return true
        } catch (e: Exception) {
            Log.w(TAG, "Error preparing temporary install permissions: ${e.message}")
            org.nivut.app.mdm.PolicyManager(context).restoreInstallRestrictions()
            return false
        }
    }

    private fun scheduleInstallSafetyTimeout(context: Context): Boolean {
        return try {
            val intent = Intent(context, org.nivut.app.receiver.PackageReceiver::class.java).apply {
                action = "INSTALL_SAFETY_TIMEOUT"
            }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pendingIntent = PendingIntent.getBroadcast(context, SAFETY_REQUEST_CODE, intent, flags)
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val triggerAtMs = SystemClock.elapsedRealtime() + SAFETY_TIMEOUT_MS
            // Android 12+: sin permiso de alarma exacta se cae a una alarma inexacta (mejor
            // un cierre unos minutos tarde que no poder abrir la ventana).
            val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
                alarmManager.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtMs, pendingIntent)
            } else if (canExact) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtMs, pendingIntent)
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtMs, pendingIntent)
                Log.w(TAG, "No exact-alarm permission: install close scheduled inexact")
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "Error scheduling the install close: ${e.message}")
            false
        }
    }
}

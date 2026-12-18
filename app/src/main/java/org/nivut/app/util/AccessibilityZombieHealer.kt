package org.nivut.app.util

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import org.nivut.app.diag.DiagLog
import java.io.File
import java.io.FileInputStream

/**
 * AUTORREPARACIÓN DE LA ACCESIBILIDAD «ZOMBI».
 *
 * Hasta un zombi (servicio «Activado» en Ajustes pero que Android no vuelve a enlazar
 * después de que el proceso murió) solo se curaba con una persona apagando y prendiendo el
 * interruptor en Ajustes, o reinstalando la app. Esto lo cura solo, en minutos. El porqué de cada paso y los límites que impiden un
 * bucle están en `ZombieHealPolicy` (lógica pura, con pruebas).
 *
 * Cómo se usa:
 *  - `tick` desde el ciclo de accesibilidad del Watchdog (cada 5 s con la accesibilidad caída,
 *    60 s con todo bien). Con todo bien cuesta una consulta al AccessibilityManager.
 *  - `onProcessStart` al arrancar el proceso ya desbloqueado: termina un ciclo del ajuste que
 *    quedó a medias si el proceso murió en el medio (si no, el servicio quedaría APAGADO de
 *    verdad, que es peor que zombi).
 *
 * Qué deja anotado (solo local): cada paso en el registro de diagnóstico (etiqueta
 * `a11y-heal`) y, al terminar, el contador, la hora y el resultado en las preferencias MDM.
 *
 * ⚠️ SIN PROBAR EN UN EQUIPO REAL cuando se escribió. Prueba: `adb shell am crash
 * org.nivut.app` con la accesibilidad enlazada y ver en `adb shell dumpsys accessibility`
 * que figura en «Crashed services»; a los ~4 min tiene que volver sola.
 */
object AccessibilityZombieHealer {

    private const val TAG = "ZombieHealer"
    private const val DIAG = "a11y-heal"

    private const val KEY_REINSTALL_HISTORY = "a11y_heal_reinstall_history"
    private const val KEY_PENDING_REINSTALL_AT = "a11y_heal_pending_reinstall_at"
    private const val KEY_TOGGLE_RESTORE = "a11y_heal_toggle_restore"
    private const val KEY_HEAL_COUNT = "a11y_heal_count"
    private const val KEY_HEAL_LAST_AT = "a11y_heal_last_at"
    private const val KEY_HEAL_LAST_RESULT = "a11y_heal_last_result"

    /** Si una reinstalación pedida no terminó con el proceso muerto en este tiempo, se la da por fallida. */
    private const val REINSTALL_IN_FLIGHT_MS = 10 * 60_000L
    /** Cuánto se espera, con una reinstalación anotada, antes de declarar que no alcanzó. */
    private const val PENDING_VERDICT_MS = 10 * 60_000L
    private const val TOGGLE_OFF_MS = 2_000L
    private const val REENABLE_COOLDOWN_MS = 2_500L

    @Volatile private var zombieSinceElapsed: Long? = null
    @Volatile private var lastToggleElapsed: Long? = null
    @Volatile private var reinstallStartedElapsed = 0L
    @Volatile private var toggleRestoreScheduled = false
    @Volatile private var lastReEnableElapsed = 0L

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    @JvmOverloads
    fun tick(context: Context, serviceRunningHint: Boolean? = null) {
        Safe.guard("ZombieHealer.tick") { tickInternal(context.applicationContext, serviceRunningHint) }
    }

    fun onProcessStart(context: Context) {
        Safe.guard("ZombieHealer.onProcessStart") {
            val ctx = context.applicationContext
            // Un ciclo del ajuste que quedó a medias (el proceso murió en los 2 s): reponer YA.
            if (PrefsHelper.getMdmPrefs(ctx).contains(KEY_TOGGLE_RESTORE)) {
                restoreAfterToggle(ctx, "al arrancar el proceso")
            }
            if (PrefsHelper.getMdmPrefs(ctx).getLong(KEY_PENDING_REINSTALL_AT, 0L) != 0L) {
                DiagLog.i(DIAG, "The process started with a repair reinstall recorded; it will be verified on the next cycle")
            }
        }
    }

    private fun tickInternal(ctx: Context, serviceRunningHint: Boolean? = null) {
        val prefs = PrefsHelper.getMdmPrefs(ctx)
        if (!toggleRestoreScheduled && prefs.contains(KEY_TOGGLE_RESTORE)) {
            restoreAfterToggle(ctx, "cycle safety net")
        }

        if (serviceRunningHint == true && !toggleRestoreScheduled && !prefs.contains(KEY_TOGGLE_RESTORE)) {
            if (zombieSinceElapsed != null) {
                DiagLog.i(DIAG, "Accessibility is bound again (zombie ended)")
            }
            zombieSinceElapsed = null
            reportPendingReinstallOutcome(ctx, recovered = true)
            return
        }

        val now = SystemClock.elapsedRealtime()
        val zombie = AccessibilityEnforcer.isZombie(ctx)
        if (!zombie) {
            if (zombieSinceElapsed != null) {
                DiagLog.i(DIAG, "Accessibility is bound again (zombie ended)")
            }
            zombieSinceElapsed = null
            reportPendingReinstallOutcome(ctx, recovered = true)
            if (!AccessibilityEnforcer.isServiceRunning(ctx)) {
                reEnableIfPermitted(ctx)
            }
            return
        }

        val since = zombieSinceElapsed ?: now.also {
            zombieSinceElapsed = it
            DiagLog.w(DIAG, "ZOMBIE accessibility: enabled in Settings but Android does not bind it. Automatic repair in a few minutes if it does not recover by itself")
        }

        // Una reinstalación anotada que no la arregló: se avisa y se libera el lugar para el próximo intento.
        val pendingAt = prefs.getLong(KEY_PENDING_REINSTALL_AT, 0L)
        if (pendingAt != 0L && System.currentTimeMillis() - pendingAt > PENDING_VERDICT_MS) {
            reportPendingReinstallOutcome(ctx, recovered = false)
        }

        val decision = ZombieHealPolicy.decide(
            ZombieHealPolicy.Input(
                zombieSinceElapsed = since,
                nowElapsed = now,
                nowWall = System.currentTimeMillis(),
                reinstallAttemptsWall = ZombieHealPolicy.parseHistory(prefs.getString(KEY_REINSTALL_HISTORY, null)),
                canWriteSecureSettings = canWriteSecureSettings(ctx),
                lastToggleElapsed = lastToggleElapsed,
                blockedReason = blockedReason(ctx, now),
            )
        )
        when (decision.action) {
            ZombieHealPolicy.Action.NONE -> Unit
            ZombieHealPolicy.Action.TOGGLE_SETTING -> {
                lastToggleElapsed = now
                toggleSetting(ctx)
            }
            ZombieHealPolicy.Action.REINSTALL -> startReinstall(ctx, now)
        }
    }

    private fun blockedReason(ctx: Context, nowElapsed: Long): String? {
        if (reinstallStartedElapsed != 0L && nowElapsed - reinstallStartedElapsed < REINSTALL_IN_FLIGHT_MS) {
            return "reinstall in progress"
        }
        val prefs = PrefsHelper.getMdmPrefs(ctx)
        if (prefs.getBoolean("nivut_purged", false)) return "Nivut purged"
        if (prefs.getBoolean("mdm_install_in_progress", false)) return "an install is in progress"
        if (try { org.nivut.app.mdm.PolicyManager(ctx).isNivutSuspended() } catch (_: Throwable) { false }) {
            return "Nivut suspended"
        }
        if (try { UpdateFlowManager.isRunning(ctx) } catch (_: Throwable) { false }) {
            return "app update flow in progress"
        }
        return null
    }

    private fun canWriteSecureSettings(ctx: Context): Boolean = try {
        ctx.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    private fun ourComponent(ctx: Context): ComponentName =
        ComponentName(ctx, org.nivut.app.service.NivutAccessibilityService::class.java)

    // ── Reparación liviana: apagar y prender por ajuste seguro ─────────────────────────────────

    private fun toggleSetting(ctx: Context) {
        val cr = ctx.contentResolver
        val key = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        val comp = ourComponent(ctx)
        val original = Settings.Secure.getString(cr, key)
        val conNuestro = ZombieHealPolicy.withComponent(original, comp.packageName, comp.className)
        val sinNuestro = ZombieHealPolicy.withoutComponent(original, comp.packageName, comp.className)
        // Primero se guarda cómo tiene que quedar: si el proceso muere en los próximos 2 s,
        // `onProcessStart` lo repone. Sin esto el servicio quedaría APAGADO de verdad.
        PrefsHelper.getMdmPrefs(ctx).edit().putString(KEY_TOGGLE_RESTORE, conNuestro).commit()
        DiagLog.w(DIAG, "Repairing zombie: the service is turned off and on again through a secure setting")
        Settings.Secure.putString(cr, key, sinNuestro)
        toggleRestoreScheduled = true
        mainHandler.postDelayed({ restoreAfterToggle(ctx, "setting cycle") }, TOGGLE_OFF_MS)
    }

    private fun restoreAfterToggle(ctx: Context, origen: String) {
        Safe.guard("ZombieHealer.restoreAfterToggle") {
            toggleRestoreScheduled = false
            val prefs = PrefsHelper.getMdmPrefs(ctx)
            val valor = prefs.getString(KEY_TOGGLE_RESTORE, null) ?: return
            val cr = ctx.contentResolver
            Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, valor)
            Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            prefs.edit().remove(KEY_TOGGLE_RESTORE).apply()
            DiagLog.i(DIAG, "Service re-enabled after the setting cycle ($origen)")
            report(ctx, "ajuste: servicio apagado y prendido ($origen)", sumar = true)
        }
    }

    // ── Reparación fuerte: reinstalar el propio APK ─────────────────────────────────────────────

    private fun startReinstall(ctx: Context, nowElapsed: Long) {
        val dpm = ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as? android.app.admin.DevicePolicyManager
        if (dpm == null || !dpm.isDeviceOwnerApp(ctx.packageName)) {
            DiagLog.w(DIAG, "Zombie not repaired: Nivut is not Device Owner and cannot reinstall silently")
            reinstallStartedElapsed = nowElapsed // no reintentar en cada ciclo
            return
        }
        reinstallStartedElapsed = nowElapsed
        val prefs = PrefsHelper.getMdmPrefs(ctx)
        // El intento se anota ANTES: si el proceso muere a mitad, cuenta igual para los límites.
        prefs.edit()
            .putString(
                KEY_REINSTALL_HISTORY,
                ZombieHealPolicy.appendHistory(prefs.getString(KEY_REINSTALL_HISTORY, null), System.currentTimeMillis())
            )
            .putLong(KEY_PENDING_REINSTALL_AT, System.currentTimeMillis())
            .commit()
        DiagLog.w(DIAG, "Repairing zombie: the app's own APK is reinstalled so Android lifts the service quarantine")
        Thread({
            val error = try {
                reinstallOwnApk(ctx)
            } catch (t: Throwable) {
                t.message ?: t.javaClass.simpleName
            }
            if (error != null) {
                reinstallStartedElapsed = 0L
                try { PrefsHelper.getMdmPrefs(ctx).edit().remove(KEY_PENDING_REINSTALL_AT).apply() } catch (_: Throwable) { }
                DiagLog.e(DIAG, "Could not reinstall to repair accessibility: $error")
                report(ctx, "reinstall failed: $error", sumar = false)
            }
            // Sin error: Android reemplaza el paquete y mata este proceso. El resultado lo anota
            // el proceso nuevo en su primer ciclo (`reportPendingReinstallOutcome`).
        }, "NivutA11yHeal").start()
    }

    /**
     * Reinstala los APK ya instalados (sesión local de PackageInstaller como Device Owner): no
     * hay nada que verificar porque son exactamente los bytes que están corriendo. Devuelve
     * null si el commit salió.
     */
    private fun reinstallOwnApk(ctx: Context): String? {
        val ai = ctx.packageManager.getApplicationInfo(ctx.packageName, 0)
        val apks = ArrayList<File>()
        apks.add(File(ai.sourceDir))
        ai.splitSourceDirs?.forEach { apks.add(File(it)) }
        val ilegible = apks.firstOrNull { !it.canRead() || it.length() <= 0L }
        if (ilegible != null) return "cannot read ${ilegible.name}"

        var prepared = false
        var committed = false
        try {
            if (!InstallAccessWindow.prepareTemporaryInstallAccess(ctx)) {
                return "could not prepare the temporary install permissions"
            }
            prepared = true
            val installer = ctx.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            params.setAppPackageName(ctx.packageName)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
            val sessionId = installer.createSession(params)
            val session = installer.openSession(sessionId)
            try {
                apks.forEachIndexed { idx, apk ->
                    val nombre = if (idx == 0) "base.apk" else "split_$idx.apk"
                    session.openWrite(nombre, 0, apk.length()).use { out ->
                        FileInputStream(apk).use { input -> input.copyTo(out, 65536) }
                        session.fsync(out)
                    }
                }
                val intent = Intent(ctx, org.nivut.app.receiver.PackageInstallStatusReceiver::class.java)
                    .putExtra(org.nivut.app.receiver.PackageInstallStatusReceiver.EXTRA_LS_PACKAGE, ctx.packageName)
                    .putExtra(org.nivut.app.receiver.PackageInstallStatusReceiver.EXTRA_SILENT, true)
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT
                }
                val pendingIntent = PendingIntent.getBroadcast(ctx, sessionId, intent, flags)
                session.commit(pendingIntent.intentSender)
                committed = true
            } finally {
                if (!committed) {
                    try { session.abandon() } catch (_: Exception) { }
                }
                try { session.close() } catch (_: Exception) { }
            }
            return null
        } catch (e: Exception) {
            if (prepared && !committed) {
                try { org.nivut.app.mdm.PolicyManager(ctx).restoreInstallRestrictions() } catch (_: Exception) { }
            }
            return e.message ?: e.javaClass.simpleName
        }
    }

    private fun reportPendingReinstallOutcome(ctx: Context, recovered: Boolean) {
        val prefs = PrefsHelper.getMdmPrefs(ctx)
        val at = prefs.getLong(KEY_PENDING_REINSTALL_AT, 0L)
        if (at == 0L) return
        prefs.edit().remove(KEY_PENDING_REINSTALL_AT).apply()
        reinstallStartedElapsed = 0L
        val segundos = (System.currentTimeMillis() - at) / 1000
        if (recovered) {
            DiagLog.i(DIAG, "Accessibility repaired by itself after reinstalling the APK (${segundos} s)")
            report(ctx, "reinstall: repaired in ${segundos} s", sumar = true)
        } else {
            DiagLog.e(DIAG, "The reinstall from ${segundos / 60} min ago did not repair accessibility")
            report(ctx, "reinstall: NOT enough (${segundos / 60} min)", sumar = false)
        }
    }

    /**
     * Si la app cuenta con WRITE_SECURE_SETTINGS y la accesibilidad fue apagada (o nunca quedó
     * activada en Ajustes tras la instalación), la enciende automáticamente por código sin
     * molestar al usuario. Devuelve true si modificó ajustes seguros.
     */
    @JvmOverloads
    fun reEnableIfPermitted(context: Context, allowBeforePin: Boolean = false): Boolean {
        try {
            val ctx = context.applicationContext
            if (!canWriteSecureSettings(ctx)) return false
            val prefs = PrefsHelper.getMdmPrefs(ctx)
            // No interferir mientras el reparador de zombis apaga el servicio 2 s a propósito,
            // ni en un equipo ya purgado para desinstalar.
            if (toggleRestoreScheduled || prefs.contains(KEY_TOGGLE_RESTORE)) return false
            if (prefs.getBoolean("nivut_purged", false)) return false

            val policy = try { org.nivut.app.mdm.PolicyManager(ctx) } catch (_: Throwable) { return false }
            if (policy.isNivutSuspended() || !policy.isAccessibilityProtectionEnabled()) {
                return false
            }

            val isDeviceOwner = try {
                val dpm = ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as? android.app.admin.DevicePolicyManager
                dpm?.isDeviceOwnerApp(ctx.packageName) == true
            } catch (_: Throwable) {
                false
            }
            if (!allowBeforePin && !isDeviceOwner && !org.nivut.app.security.PinManager.isPinConfigured(ctx)) {
                return false
            }

            val now = SystemClock.elapsedRealtime()
            if (lastReEnableElapsed != 0L && now - lastReEnableElapsed < REENABLE_COOLDOWN_MS) {
                return false
            }

            val cr = ctx.contentResolver
            val key = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            val comp = ourComponent(ctx)
            val original = Settings.Secure.getString(cr, key)
            val masterEnabled = Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
            if (!ZombieHealPolicy.needsReEnable(original, masterEnabled, comp.packageName, comp.className)) {
                return false
            }

            lastReEnableElapsed = now
            val conNuestro = ZombieHealPolicy.withComponent(original, comp.packageName, comp.className)
            DiagLog.w(DIAG, "Accessibility turned off in Settings: turning it on automatically through a secure setting (WRITE_SECURE_SETTINGS)")
            if ((original ?: "") != conNuestro) {
                Settings.Secure.putString(cr, key, conNuestro)
            }
            if (masterEnabled != 1) {
                Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            }
            AccessibilityEnforcer.resetDebounce()
            report(ctx, "setting: turned on/back on automatically through a secure setting", sumar = true)
            return true
        } catch (t: Throwable) {
            Safe.report("ZombieHealer.reEnableIfPermitted", t)
            return false
        }
    }

    private fun report(ctx: Context, result: String, sumar: Boolean) {
        try {
            val prefs = PrefsHelper.getMdmPrefs(ctx)
            var count = prefs.getInt(KEY_HEAL_COUNT, 0)
            if (sumar) {
                count += 1
                prefs.edit().putInt(KEY_HEAL_COUNT, count).apply()
            }
            // Solo local: queda en las preferencias MDM y en el registro de diagnóstico.
            prefs.edit()
                .putLong(KEY_HEAL_LAST_AT, System.currentTimeMillis())
                .putString(KEY_HEAL_LAST_RESULT, result)
                .apply()
            org.nivut.app.diag.DiagLog.i(DIAG, "Accessibility self-repair #$count: $result")
        } catch (t: Throwable) {
            android.util.Log.w(TAG, "Could not report the result: ${t.message}")
        }
    }
}

package org.nivut.app.worker

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.nivut.app.mdm.PolicyManager
import org.nivut.app.service.WatchdogForegroundService
import org.nivut.app.util.PrefsHelper

class WatchdogWorker(context: Context, params: WorkerParameters) : Worker(context, params) {

    override fun doWork(): Result {
        // : quién arrancó este proceso, si fue el Worker (JobScheduler).
        org.nivut.app.diag.DiagLog.firstEntry("WatchdogWorker (JobScheduler)")
        if (!org.nivut.app.NivutApplication.isStorageUnlocked(applicationContext)) {
            return Result.retry()
        }
        org.nivut.app.NivutApplication.ensureUnlockedInit(applicationContext, "WatchdogWorker")
        val purged = try {
            PrefsHelper.getMdmPrefs(applicationContext).getBoolean("nivut_purged", false)
        } catch (_: Throwable) {
            false
        }
        if (purged) {
            org.nivut.app.util.ProcessHealth.cancelAll(applicationContext)
            return Result.success()
        }
        // Y la alarma de rescate: otro mecanismo distinto de WorkManager (ver util/ProcessHealth).
        org.nivut.app.util.ProcessHealth.scheduleRescueIfDue(applicationContext)

        // ARRANQUE PROTEGIDO — red de seguridad de último recurso.
        //
        // Va PRIMERO y a propósito. Este Worker es el único mecanismo del proyecto que
        // sobrevive a que el proceso muera: WorkManager lo vuelve a levantar cada 15
        // minutos aunque el servicio de primer plano esté caído. Antes NO llamaba al
        // arranque protegido, que es justamente lo que hacía falta: si el proxy global
        // a puerto muerto quedaba puesto y el Watchdog de primer plano no estaba vivo
        // para correr su `tick` de 20 s, el equipo se quedaba sin internet
        // indefinidamente — hasta que alguien abría la app y apagaba y prendía la VPN
        // a mano. Ese era, textual, el reporte del dueño. Ver util/BootGate.kt y.
        //
        // Con esto el peor caso posible pasa a ser 15 minutos sin internet, y se
        // arregla solo. `healStuckProxy` es barata: una lectura de Settings.Global
        // que en el caso normal no encuentra nada y sale.
        // Los dos van en try/catch SEPARADOS por el mismo motivo que explica el
        // comentario de abajo: si `tick` falla, la limpieza del proxy —que es la que
        // devuelve el internet— tiene que correr igual.
        try {
            org.nivut.app.util.BootGate.tick(applicationContext)
        } catch (e: Exception) {
            e.printStackTrace()
        }
        try {
            org.nivut.app.util.BootGate.healStuckProxy(applicationContext, "WatchdogWorker 15 min")

            // ── PERÍODO DE GRACIA: EL CIERRE LO GARANTIZA ESTE WORKER ──
            //
            // Va acá y no solo en el ciclo de 20 s del servicio de primer plano, porque
            // este Worker es **lo único del proyecto que sobrevive a que muera el
            // proceso**. Un equipo cuya gracia venza con Nivut caído tiene que
            // cerrarse igual: si no, queda abierto para siempre, que es literal el riesgo
            // que dejó anotado para la suspensión ("no hay expiración automática").
            //
            // Cuando no hay período activo son dos lecturas de preferencias: no mueve la
            // aguja del costo de este ciclo.
            try {
                org.nivut.app.mdm.GracePeriodManager.checkAndHarden(applicationContext)
            } catch (e: Exception) {
                e.printStackTrace()
            }
            try {
                org.nivut.app.mdm.TempInstallWindowManager.checkAndExpire(applicationContext)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // Instalación "en curso" que quedó colgada (reinicio en el medio de
        // una actualización: las alarmas de cierre no sobreviven). Va ANTES de re-aplicar,
        // así esa misma vuelta ya vuelve a poner el bloqueo de instalación. Ver
        // UpdateFlowManager.healStaleInstall.
        try {
            org.nivut.app.util.UpdateFlowManager.healStaleInstall(applicationContext, "WatchdogWorker")
        } catch (e: Exception) {
            e.printStackTrace()
        }
        try {
            org.nivut.app.util.PlayStoreSurgicalManager.healStaleSession(applicationContext)
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // Re-aplicar todas las restricciones MDM guardadas.
        // Envuelto en try/catch: antes, una excepción acá (p.ej. un fallo transitorio
        // de Binder con DevicePolicyManager) abortaba el resto de doWork sin
        // ejecutarse — es decir, ese ciclo también se saltaba la verificación de
        // que la VPN siga viva, justo la comprobación que existe para garantizar
        // "el filtro nunca se cae". Un Worker de auto-sanación redundante
        // no debe dejar que un fallo puntual en un chequeo cancele los demás.
        try {
            PolicyManager(applicationContext).reapplyAllRestrictions()
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // Verificar que el servicio de primer plano siga ejecutándose
        if (!WatchdogForegroundService.isRunning()) {
            try {
                val serviceIntent = Intent(applicationContext, WatchdogForegroundService::class.java)
                org.nivut.app.util.ManagedServiceStarter.start(applicationContext, serviceIntent)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        // Garantizar que NivutVpnService siga activo si cualquier política lo requiere
        try {
            org.nivut.app.receiver.BootReceiver.ensureVpnRunning(applicationContext)
        } catch (e: Exception) {
            e.printStackTrace()
        }

        return Result.success()
    }

}

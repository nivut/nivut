package org.nivut.app.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import org.nivut.app.mdm.PolicyManager
import org.nivut.app.service.WatchdogForegroundService
import org.nivut.app.ui.auth.LoginActivity
import org.nivut.app.util.Constants
import org.nivut.app.util.PrefsHelper

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        // : onReceive corre en el hilo principal; una excepción acá mataba el proceso.
        org.nivut.app.util.Safe.guard("BootReceiver.onReceive") {
            val action = intent.action
            if (action == null || action !in ALLOWED_ACTIONS) return

            // : quién arrancó este proceso, anotado una sola vez.
            org.nivut.app.diag.DiagLog.firstEntry("broadcast $action")
            // : rastro del arranque / actualización para el panel (anda también en
            // Arranque Directo: el registro vive en el almacenamiento protegido del dispositivo).
            org.nivut.app.diag.DiagLog.i("boot", "System broadcast: $action")

            if (!org.nivut.app.NivutApplication.isStorageUnlocked(context)) {
                android.util.Log.i("BootReceiver", "Almacenamiento bloqueado (Direct Boot) en $action. Esperando ACTION_BOOT_COMPLETED.")
                return
            }
            // : si el proceso nació con el equipo bloqueado, completar la
            // inicialización antes de arrancar servicios. Ver NivutApplication.ensureUnlockedInit.
            org.nivut.app.NivutApplication.ensureUnlockedInit(context, "BootReceiver $action")

            // Alarma de respaldo: si la ventana de arranque protegido venció sin que la VPN
            // o el Watchdog hayan podido confirmar el filtro, se libera el proxy huérfano.
            // healStuckProxy verifica isGateProxyPresent y que la ventana NO esté vigente
            // según reloj monotónico, por lo que un caller externo no puede liberar antes de tiempo.
            if (action == ACTION_BOOT_GATE_TIMEOUT) {
                if (!org.nivut.app.util.BootGate.isActive(context) &&
                    !org.nivut.app.util.BootGate.isGateProxyPresent(context)
                ) {
                    return
                }
                android.util.Log.w("BootReceiver", "Protected boot safety alarm fired. Checking for an orphan proxy.")
                org.nivut.app.util.BootGate.healStuckProxy(context, "alarma de seguridad")
                return
            }

            if (action != Intent.ACTION_BOOT_COMPLETED &&
                action != "android.intent.action.LOCKED_BOOT_COMPLETED" &&
                action != Intent.ACTION_MY_PACKAGE_REPLACED) return

            android.util.Log.i("BootReceiver", "Received system broadcast: $action")

            if (org.nivut.app.util.PrefsHelper.getMdmPrefs(context).getBoolean("nivut_purged", false)) {
                android.util.Log.i("BootReceiver", "Device emergency-purged. Ignoring boot.")
                return
            }

            try {
                org.nivut.app.provisioning.RomAutoEnroll.applyIfNeeded(context, "BootReceiver $action")
            } catch (e: Exception) {
                android.util.Log.w("BootReceiver", "RomAutoEnroll.applyIfNeeded: ${e.message}")
            }

            // 0. ARRANQUE PROTEGIDO — lo PRIMERO de todo al encender el equipo. En una
            // actualización en caliente (ACTION_MY_PACKAGE_REPLACED) el sistema ya está
            // arriba y Always-On VPN + ensureVpnRunning levantan el túnel en milisegundos;
            // poner y sacar el proxy global ahí solo sacude ConnectivityService sin necesidad.
            try {
                if (action == Intent.ACTION_MY_PACKAGE_REPLACED) {
                    org.nivut.app.util.BootGate.healStuckProxy(context, "actualizacion de paquete")
                } else {
                    org.nivut.app.util.BootGate.engage(context)
                }
            } catch (e: Exception) {
                android.util.Log.e("BootReceiver", "Error activating protected boot: ${e.message}")
            }

            // 0b. Reglas DNS
            try {
                org.nivut.app.NivutApplication.ensureDomainRulesLoaded(context)
            } catch (e: Exception) {
                android.util.Log.w("BootReceiver", "Could not load the DNS rules: ${e.message}")
            }

            // 1. Iniciar los servicios INMEDIATAMENTE (Watchdog, VPN, Watermark)
            // No postergamos esto detrás de la reconciliación pesada de políticas: el proceso
            // necesita que el Watchdog y la VPN arranquen de inmediato para no arriesgar
            // que el arranque protegido quede clavado ni que Android cierre el proceso por ANR.
            try {
                val serviceIntent = Intent(context, WatchdogForegroundService::class.java)
                org.nivut.app.util.ManagedServiceStarter.start(context, serviceIntent)
            } catch (e: Exception) {
                android.util.Log.e("BootReceiver", "Error iniciando Watchdog: ${e.message}")
            }

            ensureVpnRunning(context)

            try {
                val policyManager = PolicyManager(context)
                if (!policyManager.isNivutSuspended() &&
                    org.nivut.app.mdm.WatermarkConfig.isEnabled(context) && android.provider.Settings.canDrawOverlays(context)) {
                    val watermarkIntent = Intent(context, org.nivut.app.service.WatermarkService::class.java)
                    org.nivut.app.util.ManagedServiceStarter.start(context, watermarkIntent)
                }
            } catch (e: Exception) {
                android.util.Log.e("BootReceiver", "Error iniciando WatermarkService en boot: ${e.message}")
            }

            // 2. Re-aplicar restricciones MDM y sincronizar FUERA del broadcast.
            //
            // ⚠️ ESTO ERA `goAsync` Y ERA EL ANR. `goAsync` NO
            // alarga el plazo del broadcast: Android sigue exigiendo `finish` en 10 s
            // (primer plano) o 60 s (segundo plano) y después muestra «Nivut no responde →
            // Cerrar app». Adentro corría una pasada completa de reapplyAllRestrictions
            // (15–20 s a test device) que además esperaba a la que ya había lanzado
            // NivutApplication en el mismo arranque: dos pasadas enteras antes de soltar el
            // broadcast. Cuatro ANR en 8 días en un celular, y dos veces Nivut quedó muerto
            // 52 h y 4,5 h después de tocar «Cerrar app».
            //
            // Ahora el pedido no bloquea nada: ReconcileScheduler decide (una sola pasada por
            // arranque) y corre en su propio hilo. El proceso sigue vivo porque arriba ya se
            // arrancó el Watchdog (servicio en primer plano).
            //
            // REGLA DEL PROYECTO: goAsync solo para trabajo acotado (< 5 s) con finish en
            // un `finally`. Todo lo que pueda tardar más va a ReconcileScheduler, al Watchdog o
            // a WorkManager.
            org.nivut.app.util.ReconcileScheduler.request(
                context, "broadcast $action", startup = true, afterBoot = true
            )
        }
    }

    companion object {
        const val ACTION_BOOT_GATE_TIMEOUT = "org.nivut.app.action.BOOT_GATE_TIMEOUT"

        private val ALLOWED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.LOCKED_BOOT_COMPLETED",
            Intent.ACTION_MY_PACKAGE_REPLACED,
            ACTION_BOOT_GATE_TIMEOUT
        )

        /**
         * Determina si alguna política activa requiere que la VPN Kosher esté
         * corriendo. Extraído a una función compartida (antes esta condición
         * vivía duplicada/implícita) para que este chequeo y el que hace el
         * Watchdog para re-imponer DNS Privado periódicamente usen exactamente
         * el mismo criterio y no se desincronicen con el tiempo.
         */
        fun shouldVpnBeRunning(context: Context): Boolean {
            return try {
                if (org.nivut.app.provisioning.RomAutoEnroll.isOfflineRomMode()) {
                    return false
                }
                val prefs = try {
                    PrefsHelper.getMdmPrefs(context)
                } catch (e: Exception) {
                    null
                }

                // Con Nivut suspendido no corre ningún filtro de red: la VPN
                // de DNS es una restricción más y tiene que quedar apagada, si no
                // el Watchdog la volvería a levantar cada 20 segundos.
                if (prefs?.getBoolean("nivut_suspended", false) == true) return false

                if (prefs?.getBoolean("nivut_purged", false) == true) {
                    return false
                }

                val isVpnConfigBlocked = prefs?.getBoolean(android.os.UserManager.DISALLOW_CONFIG_VPN, false) ?: false
                val hasAdBlocking = prefs?.getBoolean("global_ad_blocking", false) ?: false
                val hasGifsBlocked = prefs?.getBoolean("block_gifs", false) ?: false
                val hasWebViewBlocked = try {
                    org.nivut.app.mdm.WebViewBlockManager.getBlockedPackages(context).isNotEmpty()
                } catch (e: Exception) {
                    false
                }
                val hasPerAppInternetBlocked = try {
                    org.nivut.app.mdm.PolicyManager(context)
                        .getPerAppInternetBlockedPackages()
                        .isNotEmpty()
                } catch (e: Exception) {
                    false
                }
                // Reglas DNS personalizadas (seccion DNS del dashboard): si hay
                // al menos una, la VPN tiene que estar corriendo para poder
                // aplicarla. Antes no se chequeaba esto y una regla podia
                // quedar guardada sin efecto real si ninguna otra politica
                // (webview/adblock/gifs) mantenia la VPN activa.
                val hasCustomDnsRules = try {
                    org.nivut.app.NivutApplication.domainRuleManager.getAllRules().isNotEmpty()
                } catch (e: Exception) {
                    false
                }
                val isWhitelistEnabled = try {
                    org.nivut.app.mdm.WhitelistManager(context).isEnabled()
                } catch (e: Exception) {
                    false
                }
                val hasWhitelistBlockedApps = try {
                    org.nivut.app.mdm.WhitelistManager(context)
                        .allDecisions()
                        .values
                        .any { it == org.nivut.app.mdm.WhitelistManager.STATE_BLOCK }
                } catch (e: Exception) {
                    false
                }
                val hasPlayStoreNoImages = try {
                    org.nivut.app.mdm.PolicyManager(context).isPlayStoreOpenNoImagesEffective()
                } catch (e: Exception) {
                    false
                }
                val hasSurgicalPlay = try {
                    org.nivut.app.util.PlayStoreSurgicalManager.isActive(context)
                } catch (_: Exception) {
                    false
                }

                // Perfiles 1/2: la VPN ES el corte de internet. Sin ella no hay perfil.
                val profileCutsInternet = try {
                    org.nivut.app.mdm.PolicyManager(context).getNetworkMode() !=
                        org.nivut.app.mdm.EnrollmentProfiles.NetworkMode.OPEN
                } catch (_: Exception) {
                    false
                }

                profileCutsInternet || isVpnConfigBlocked || hasAdBlocking || hasGifsBlocked || hasWebViewBlocked ||
                    hasPerAppInternetBlocked || hasCustomDnsRules ||
                    isWhitelistEnabled || hasWhitelistBlockedApps || hasPlayStoreNoImages || hasSurgicalPlay
            } catch (e: Exception) {
                android.util.Log.e("BootReceiver", "Fallo evaluando shouldVpnBeRunning: ${e.message}")
                false
            }
        }

        /**
         * @param force `true` ignora el espejo `isTunnelRunning` y manda arrancar igual.
         *   Es la red de seguridad para el caso en que el servicio esté vivo pero el túnel
         *   roto (por ejemplo `establish` devolvió null y nadie lo reintentó). El
         *   Watchdog lo fuerza cada pocos minutos; el resto de las llamadas no.
         */
        @JvmOverloads
        fun ensureVpnRunning(context: Context, force: Boolean = false) {
            try {
                // (batería). Sin esta guarda se hacía un
                // startForegroundService cada 20 s durante todo el día para un servicio
                // que ya estaba corriendo: puro IPC contra ActivityManagerService, más un
                // onStartCommand → startVpn que sale por su propio `if (running) return`.
                // Ver NivutVpnService.isTunnelRunning.
                if (!force && org.nivut.app.service.NivutVpnService.isTunnelRunning) {
                    return
                }
                if (shouldVpnBeRunning(context)) {
                    val vpnIntent = Intent(context, org.nivut.app.service.NivutVpnService::class.java)
                    org.nivut.app.util.ManagedServiceStarter.start(context, vpnIntent)
                    android.util.Log.i("BootReceiver", "Verificando NivutVpnService (shouldVpnBeRunning=true).")
                }
            } catch (e: Exception) {
                android.util.Log.e("BootReceiver", "Fallo al intentar iniciar NivutVpnService: ${e.message}")
            }
        }
    }
}

package org.nivut.app.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import org.nivut.app.mdm.AppController
import org.nivut.app.util.PrefsHelper
import org.nivut.app.util.UpdateFlowManager

class PackageReceiver : BroadcastReceiver() {

    companion object {
        /**
         * Paquete que la TIENDA ADMINISTRADA está instalando ahora.
         *
         * Quien instala por su cuenta (p. ej. los stubs de Android Auto) lo anota justo antes
         * del commit. Sin esto, con la instalación bloqueada, el bloque de "instalación no
         * autorizada" de acá abajo DESINSTALABA la app recién instalada.
         */
        const val KEY_STORE_INSTALL_PKG = "store_install_pkg"
        const val KEY_STORE_INSTALL_AT = "store_install_at"
        private const val KEY_STORE_INSTALL_PREFIX = "store_install_ts_"
        private const val STORE_INSTALL_WINDOW_MS = 15 * 60 * 1000L

        /** Registra un paquete que la Tienda o el instalador local está por instalar. */
        fun markStoreInstall(context: Context, packageName: String) {
            val now = System.currentTimeMillis()
            PrefsHelper.getMdmPrefs(context).edit()
                .putString(KEY_STORE_INSTALL_PKG, packageName)
                .putLong(KEY_STORE_INSTALL_AT, now)
                .putLong(KEY_STORE_INSTALL_PREFIX + packageName, now)
                .commit()
        }

        fun isStoreInstalling(context: Context, packageName: String): Boolean {
            val prefs = PrefsHelper.getMdmPrefs(context)
            val now = System.currentTimeMillis()
            val perPkgAt = prefs.getLong(KEY_STORE_INSTALL_PREFIX + packageName, 0L)
            if (perPkgAt > 0L && Math.abs(now - perPkgAt) < STORE_INSTALL_WINDOW_MS) {
                return true
            }
            val storePkg = prefs.getString(KEY_STORE_INSTALL_PKG, null)
            val storeAt = prefs.getLong(KEY_STORE_INSTALL_AT, 0L)
            return storePkg == packageName && Math.abs(now - storeAt) < STORE_INSTALL_WINDOW_MS
        }

        /** Antirrebote: en algunos equipos el mismo evento llega dos veces seguidas. */
        @Volatile private var lastEventKey: String = ""
        @Volatile private var lastEventAt: Long = 0L
    }

    override fun onReceive(context: Context, intent: Intent) {
        // : onReceive corre en el hilo principal; una excepción acá mataba el proceso.
        org.nivut.app.util.Safe.guard("PackageReceiver.onReceive") {
            if (!org.nivut.app.NivutApplication.isStorageUnlocked(context)) return
            val action = intent.action
            Log.i("PackageReceiver", "Package action received: $action")

            // Mismo evento repetido en menos de 2 s (receptor de Manifest + el registrado en
            // tiempo de ejecución, o un fabricante que duplica el broadcast): se atiende una
            // sola vez. Desinstalar dos veces, o sincronizar dos veces, no suma nada.
            if (action == Intent.ACTION_PACKAGE_ADDED || action == Intent.ACTION_PACKAGE_REMOVED ||
                action == Intent.ACTION_PACKAGE_REPLACED) {
                val key = "$action|${intent.data?.schemeSpecificPart}|${intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)}"
                val now = android.os.SystemClock.elapsedRealtime()
                synchronized(PackageReceiver::class.java) {
                    if (key == lastEventKey && now - lastEventAt < 2_000L) return
                    lastEventKey = key
                    lastEventAt = now
                }
                AppController.invalidateEligibleCache()
                org.nivut.app.service.NivutVpnService.invalidateInstalledAppsCache()
            }
        
            val prefs = PrefsHelper.getMdmPrefs(context)

            if (action == org.nivut.app.mdm.TempInstallWindowManager.ACTION_EXPIRED) {
                Log.i("PackageReceiver", "🔒 Temporary install window alarm reached. Closing...")
                try {
                    org.nivut.app.mdm.TempInstallWindowManager.checkAndExpire(context)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
                return
            }

            if (action == "INSTALL_SAFETY_TIMEOUT") {
                Log.w("PackageReceiver", "⏰ Install safety timeout reached. Restoring MDM restrictions...")
                try {
                    if (!UpdateFlowManager.isRunning(context)) {
                        val policyManager = org.nivut.app.mdm.PolicyManager(context)
                        policyManager.restoreInstallRestrictions()
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
                return
            }

            if (action == UpdateFlowManager.ACTION_TIMEOUT) {
                Log.w("PackageReceiver", "⏳ Update time limit reached. Closing the flow and re-blocking...")
                UpdateFlowManager.forceCleanup(context, UpdateFlowManager.RESULT_TIMEOUT)
                return
            }
            if (action == org.nivut.app.util.PlayStoreSurgicalManager.ACTION_TIMEOUT) {
                Log.w("PackageReceiver", "⏳ Surgical window time limit reached. Closing and re-blocking...")
                org.nivut.app.util.PlayStoreSurgicalManager.finish(context, success = false, reason = "timeout")
                return
            }

            // Mientras Nivut está suspendido no se re-suspende ni se desinstala
            // nada: el administrador levantó las restricciones a propósito.
            if (org.nivut.app.mdm.PolicyManager(context).isNivutSuspended()) {
                return
            }

            val packageName = intent.data?.schemeSpecificPart ?: return
            val isReplacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)

            if (action == Intent.ACTION_PACKAGE_REMOVED && !isReplacing) {
                org.nivut.app.mdm.AppUnhideGuard.clear(context, packageName)
            }

            val isIntentionalUnhide = action == Intent.ACTION_PACKAGE_ADDED &&
                org.nivut.app.mdm.AppUnhideGuard.isIntentionalUnhideBroadcast(
                    isReplacing = isReplacing,
                    recentlyUnhidden = org.nivut.app.mdm.AppUnhideGuard.isRecentlyUnhidden(context, packageName)
                )
            if (isIntentionalUnhide) {
                Log.i("PackageReceiver", "👁️ Package unhidden by Nivut ($packageName): skipping auto-uninstall and re-block.")
            }

            val updatingPkg = prefs.getString("updating_package", null)
            val openModeEffective = try {
                org.nivut.app.mdm.PolicyManager(context).isPlayStoreOpenNoImagesEffective()
            } catch (_: Exception) {
                false
            }
            if (action == Intent.ACTION_PACKAGE_REPLACED || action == Intent.ACTION_PACKAGE_ADDED) {
                if (updatingPkg != null && updatingPkg == packageName) {
                    // Señal del sistema de que la instalación terminó de verdad.
                    // Todo el cierre (overlay, HOME, restaurar restricciones, cancelar
                    // la alarma) vive en un solo lugar para que no haya dos caminos de
                    // salida que se pisen ni ninguno que se olvide del overlay.
                    Log.i("PackageReceiver", "✅ Update/install of $packageName completed. Closing the flow...")
                    UpdateFlowManager.finish(context, UpdateFlowManager.RESULT_UPDATED, null)
                }
                if (org.nivut.app.util.PlayStoreSurgicalManager.isTargetPackage(context, packageName)) {
                    org.nivut.app.util.PlayStoreSurgicalManager.onPackageCompleted(context, packageName)
                }
            }

            if (action == Intent.ACTION_PACKAGE_ADDED && !isReplacing && !isIntentionalUnhide) {
                val isInstallBlockedAdmin = prefs.getBoolean("install_apps_blocked_admin", false)
                val isInstallBlockedProg = prefs.getBoolean("install_blocked_programmatic", false)
                val isTempInstallActive = org.nivut.app.mdm.TempInstallWindowManager.isActive(context)
                val surgicalActive = org.nivut.app.util.PlayStoreSurgicalManager.mustKeepPlayStoreOpen(context)
                if (org.nivut.app.mdm.PlayStoreOpenModePolicy.shouldEnforcePackageAllowlist(
                        installAppsBlockedAdmin = isInstallBlockedAdmin,
                        installBlockedProgrammatic = isInstallBlockedProg,
                        openModeEffective = openModeEffective,
                        tempInstallActive = isTempInstallActive,
                        surgicalActive = surgicalActive
                    )
                ) {
                    val allowed = prefs.getStringSet("allowed_packages", null) ?: emptySet()
                    val appController = AppController(context)
                    val isSystemApp = try {
                        val ai = context.packageManager.getApplicationInfo(packageName, 0)
                        (ai.flags and (android.content.pm.ApplicationInfo.FLAG_SYSTEM or android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
                    } catch (_: Exception) {
                        false
                    }
                    val isWebViewOrTrichrome = packageName == "com.google.android.webview" ||
                        packageName == "com.android.webview" ||
                        packageName.startsWith("com.google.android.trichromelibrary")
                    val storeInstalling = isStoreInstalling(context, packageName)
                    val recentlyUpdated = UpdateFlowManager.wasRecentlyUpdated(context, packageName)
                    val wlDecision = try {
                        org.nivut.app.mdm.WhitelistManager(context).allDecisions()[packageName]
                    } catch (_: Exception) { null }
                    //: lo que la Tienda Play ofrece ahora no se desinstala. El
                    // flujo de instalación ya deja pasar a su paquete por `updating_package`; esto
                    // cubre el hueco entre que la sesión de instalación termina y el flujo cierra.
                    val offeredByStore = try {
                        org.nivut.app.mdm.PlayStoreManager.isAllowedByStore(context, packageName)
                    } catch (_: Exception) { false }

                    val surgicalTarget = org.nivut.app.util.PlayStoreSurgicalManager.isTargetPackage(context, packageName) ||
                        org.nivut.app.util.PlayStoreSurgicalManager.wasRecentlyCompleted(context, packageName)

                    val isAllowed = allowed.contains(packageName) ||
                        wlDecision == org.nivut.app.mdm.WhitelistManager.STATE_ALLOW ||
                        offeredByStore ||
                        packageName == context.packageName ||
                        packageName == updatingPkg ||
                        recentlyUpdated ||
                        surgicalTarget ||
                        storeInstalling ||
                        isSystemApp ||
                        isWebViewOrTrichrome ||
                        appController.isCritical(packageName) ||
                        appController.isPartialBlockOnly(packageName)
                    if (!isAllowed) {
                        val appLabel = try {
                            val ai = context.packageManager.getApplicationInfo(packageName, 0)
                            context.packageManager.getApplicationLabel(ai).toString().trim().ifEmpty { packageName }
                        } catch (_: Exception) {
                            packageName
                        }
                        Log.w("PackageReceiver", "🚫 Unauthorized install attempt: $packageName ($appLabel). Suspending, hiding and uninstalling...")
                        try {
                            org.nivut.app.diag.DiagLog.i("pkg", "Unauthorized install uninstalled: $packageName ($appLabel)")
                        } catch (_: Exception) { }
                        try {
                            appController.lockAndUninstallUnauthorized(packageName)
                        } catch (e: Exception) {
                            e.printStackTrace()
                        }
                        notifyUnauthorizedInstall(context, appLabel, packageName)
                        return
                    }
                }
            }

            //: la Tienda Play anota qué instaló (y suelta lo que se desinstaló). Una
            // actualización (isReplacing) no cuenta: es la misma app.
            if (!isReplacing) {
                try {
                    if (action == Intent.ACTION_PACKAGE_ADDED && !isIntentionalUnhide) {
                        org.nivut.app.mdm.PlayStoreManager.onPackageAdded(context, packageName)
                    } else if (action == Intent.ACTION_PACKAGE_REMOVED) {
                        org.nivut.app.mdm.PlayStoreManager.onPackageRemoved(context, packageName)
                    }
                } catch (e: Exception) {
                    Log.w("PackageReceiver", "Play store: could not record the change of $packageName: ${e.message}")
                }
            }
            //: Tienda reclama instalaciones nuevas, reconcilia tras updates silenciosos
            // y dispara stubs embebidos cuando se instala o actualiza Android Auto desde la Tienda.
            if (!isIntentionalUnhide && (action == Intent.ACTION_PACKAGE_ADDED || action == Intent.ACTION_PACKAGE_REPLACED)) {
                if (packageName == org.nivut.app.mdm.AndroidAutoStubs.PKG_ANDROID_AUTO &&
                    (isStoreInstalling(context, packageName) ||
                        UpdateFlowManager.wasRecentlyUpdated(context, packageName) ||
                        org.nivut.app.util.PlayStoreSurgicalManager.isTargetPackage(context, packageName) ||
                        org.nivut.app.util.PlayStoreSurgicalManager.wasRecentlyCompleted(context, packageName) ||
                        openModeEffective)
                ) {
                    try {
                        org.nivut.app.mdm.AndroidAutoStubInstaller.ensureInstalledForAndroidAuto(context)
                    } catch (e: Exception) {
                        Log.w("PackageReceiver", "AndroidAutoStubInstaller: ${e.message}")
                    }
                }
            }

            if (action == Intent.ACTION_PACKAGE_ADDED ||
                action == Intent.ACTION_PACKAGE_REMOVED ||
                action == Intent.ACTION_PACKAGE_REPLACED) {
            
                // ACTION_PACKAGE_REMOVED se dispara con EXTRA_REPLACING = true cuando se está actualizando la app.
                // Para evitar doble sincronización durante una actualización (quitar + añadir),
                // ignoramos el REMOVED si es parte de un reemplazo.
                if (action == Intent.ACTION_PACKAGE_REMOVED && isReplacing) {
                    return
                }

                prefs.edit().putLong("launcher_packages_version", System.currentTimeMillis()).apply()

                // ESTA ERA LA CAUSA DE "GOOGLE PLAY NO ESTABA AL FRENTE".
                // Destapar Play Store (lo hace el flujo de actualización para poder abrirla) es,
                // para Android, "instalarla": llega PACKAGE_ADDED de com.android.vending. Este
                // bloque la volvía a suspender y ocultar en el acto, Android la cerraba a los
                // 0,2 s y el flujo la reabría sin fin (logcat del a test device, 27/10: 81 cierres
                // "hiding pkg" en 2 minutos). Mientras dura una actualización por Google Play no
                // se toca: la vuelve a bloquear el cierre del flujo, como siempre.
                val playStoreDelFlujo = packageName == "com.android.vending" &&
                    (UpdateFlowManager.mustKeepPlayStoreOpen(context) ||
                        org.nivut.app.mdm.TempInstallWindowManager.isActive(context) ||
                        openModeEffective)
                if (playStoreDelFlujo) {
                    Log.i("PackageReceiver", "Google Play uncovered by update or temporary window: not re-blocking now")
                }

                // Re-suspender de forma inmediata el paquete si fue instalado o actualizado y debe estar suspendido
                if (!playStoreDelFlujo && !isIntentionalUnhide &&
                    (action == Intent.ACTION_PACKAGE_ADDED || action == Intent.ACTION_PACKAGE_REPLACED)
                ) {
                    try {
                        val appController = AppController(context)
                        val policyManager = org.nivut.app.mdm.PolicyManager(context)
                    
                        // 1. Si es Play Store y debe estar suspendida
                        if (packageName == "com.android.vending") {
                            val shouldSuspendPlayStore = prefs.getBoolean("suspend_com.android.vending", prefs.getBoolean("install_apps_blocked_admin", false))
                            if (shouldSuspendPlayStore) {
                                appController.suspendApp(packageName, true)
                            }
                        }
                    
                        // 2. Si es un navegador y los navegadores deben estar suspendidos
                        if (policyManager.areBrowsersSuspended() && isPackageBrowser(context, packageName)) {
                            appController.suspendApp(packageName, true)
                        }
                    
                        // 3. Si es Android System WebView y debe estar suspendido
                        val isWebView = packageName == "com.google.android.webview" || packageName == "com.android.webview"
                        if (isWebView && policyManager.isSystemWebViewSuspended()) {
                            appController.suspendApp(packageName, true)
                        }
                    
                        // 4. Si la app estaba suspendida individualmente por el administrador o es popular no kosher
                        val isPopularBlocked = policyManager.isBlockPopularRestrictedEnabled() &&
                            org.nivut.app.mdm.PopularRestrictedApps.isPopularRestricted(packageName)
                        val isDefaultBlocked = !prefs.contains("suspend_$packageName") &&
                            AppController.DEFAULT_BLOCKED_PACKAGES.contains(packageName)
                        val isIndividuallySuspended = prefs.getBoolean("suspend_$packageName", false)
                        if (isIndividuallySuspended || isPopularBlocked || isDefaultBlocked) {
                            appController.suspendApp(packageName, true)
                            if (policyManager.isHideSuspendedApps()) {
                                appController.hideApp(packageName, true)
                            }
                        }

                        // 5. Si la app estaba oculta explícitamente por el administrador
                        if (prefs.getBoolean("hide_$packageName", false)) {
                            appController.hideApp(packageName, true)
                        }

                        // 6. Auto-bloqueo de WebView en Waze fijado por cualquier perfil
                        //    (aplica también cuando la app se instala después de activar el perfil).
                        if (prefs.getBoolean(org.nivut.app.mdm.PolicyManager.KEY_PROFILE_AUTO_BLOCK_WEBVIEW, false) &&
                            packageName in org.nivut.app.mdm.WebViewBlockManager.DEFAULT_PROFILE_BLOCKED_PACKAGES &&
                            !prefs.getBoolean(org.nivut.app.mdm.PolicyManager.KEY_WEBVIEW_MANUAL_UNBLOCK_PREFIX + packageName, false)
                        ) {
                            org.nivut.app.mdm.WebViewBlockManager.setBlocked(context, packageName, true)
                            org.nivut.app.mdm.PlayStoreManager.releaseWebViewOwnership(context, setOf(packageName))
                        }
                    } catch (e: Exception) {
                        Log.e("PackageReceiver", "Error re-suspending package after update: $packageName", e)
                    }
                }

                // Sincronizar bloqueo de red (datos móviles + VPN) tanto tras instalación/actualización
                // como tras des-ocultar una app que ya tenía restricciones de red guardadas.
                if (action == Intent.ACTION_PACKAGE_ADDED || action == Intent.ACTION_PACKAGE_REPLACED) {
                    try {
                        val policyManager = org.nivut.app.mdm.PolicyManager(context)
                        if (policyManager.isPerAppInternetBlocked(packageName)) {
                            policyManager.syncMeteredDataDisabledPackages()
                            BootReceiver.ensureVpnRunning(context)
                        }
                        if (org.nivut.app.mdm.WebViewBlockManager.isBlocked(context, packageName)) {
                            BootReceiver.ensureVpnRunning(context)
                        }
                    } catch (e: Exception) {
                        Log.w("PackageReceiver", "Error syncing network block for $packageName: ${e.message}")
                    }
                }
            }
        }
    }

    private fun notifyUnauthorizedInstall(context: Context, appLabel: String, packageName: String) {
        try {
            val title = context.getString(org.nivut.app.R.string.notif_unauth_title)
            val body = context.getString(org.nivut.app.R.string.notif_unauth_body, appLabel)
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                try {
                    android.widget.Toast.makeText(context.applicationContext, body, android.widget.Toast.LENGTH_LONG).show()
                } catch (_: Exception) { }
            }
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager ?: return
            val channelId = "nivut_install_block"
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                val channel = android.app.NotificationChannel(
                    channelId,
                    title,
                    android.app.NotificationManager.IMPORTANCE_HIGH
                )
                nm.createNotificationChannel(channel)
            }
            val notif = androidx.core.app.NotificationCompat.Builder(context, channelId)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(androidx.core.app.NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .build()
            nm.notify(("unauth_$packageName").hashCode(), notif)
        } catch (e: Exception) {
            Log.w("PackageReceiver", "Could not show the unauthorized app notice: ${e.message}")
        }
    }

    private fun isPackageBrowser(context: Context, packageName: String): Boolean {
        if (packageName in org.nivut.app.mdm.PolicyManager.KNOWN_BROWSER_PACKAGES) {
            return true
        }
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://www.google.com"))
        val list = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, android.content.pm.PackageManager.ResolveInfoFlags.of(android.content.pm.PackageManager.MATCH_ALL.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, android.content.pm.PackageManager.MATCH_ALL)
        }
        return list.any { it.activityInfo.packageName == packageName }
    }

}

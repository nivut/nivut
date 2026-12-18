package org.nivut.app.mdm

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.UserManager
import android.net.VpnService
import android.os.Bundle
import org.nivut.app.receiver.NivutAdminReceiver
import org.nivut.app.util.PrefsHelper

class PolicyManager(private val context: Context) {

    private val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
    private val adminComponent = ComponentName(context, NivutAdminReceiver::class.java)

    companion object {
        /** Lock that prevents concurrent runs of reapplyAllRestrictions (boot, app init, watchdog). */
        private val reapplyLock = Any()
        private val initialProvisionLock = Any()
        private val suspendLock = Any()

        private const val KEY_INITIAL_AUTO_PROVISION = "initial_auto_provision_v1"
        private const val KEY_VPN_TEMP_UNLOCK_UNTIL = "vpn_config_temp_unlock_until"
        private const val KEY_VPN_TEMP_UNLOCK_UNTIL_ELAPSED = "vpn_config_temp_unlock_until_elapsed"
        private const val KEY_VPN_TEMP_UNLOCK_BOOT_COUNT = "vpn_config_temp_unlock_boot_count"
        private const val KEY_VPN_TEMP_UNLOCK_WAS_BLOCKED = "vpn_config_temp_unlock_was_blocked"
        private const val KEY_ADB_TEMP_UNLOCK_UNTIL_ELAPSED = "adb_debug_temp_unlock_until_elapsed"
        private const val KEY_ADB_TEMP_UNLOCK_BOOT_COUNT = "adb_debug_temp_unlock_boot_count"
        private const val KEY_ADB_TEMP_UNLOCK_WAS_BLOCKED = "adb_debug_temp_unlock_was_blocked"
        private const val KEY_POPULAR_NON_KOSHER_PENDING_APPLY = "popular_restricted_pending_apply"
        internal const val VPN_TEMP_UNLOCK_WINDOW_MS = 60_000L
        internal const val ADB_TEMP_UNLOCK_WINDOW_MS = 300_000L
        const val KEY_PROFILE_AUTO_BLOCK_WEBVIEW = "profile_auto_block_webview"
        const val KEY_WEBVIEW_MANUAL_UNBLOCK_PREFIX = "webview_manual_unblock_"
        const val KEY_PLAY_STORE_A11Y_BLOCKED = "play_store_accessibility_blocked"
        const val KEY_PLAY_STORE_OPEN_NO_IMAGES = PlayStoreOpenModePolicy.PREF_KEY

        /**
         * Profile/secondary-user creation restrictions tied to `DISALLOW_USER_SWITCH`. They block
         * evasion through a secondary user, work profile, App Clone / Dual Messenger (API 34+) and
         * Private Space (API 35+).
         */
        val PROFILE_CREATION_RESTRICTIONS: List<String>
            get() = profileCreationRestrictions(Build.VERSION.SDK_INT)

        internal fun profileCreationRestrictions(sdkInt: Int = Build.VERSION.SDK_INT): List<String> = buildList {
            add(UserManager.DISALLOW_ADD_USER)
            add(UserManager.DISALLOW_ADD_MANAGED_PROFILE)
            if (sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                add("no_add_clone_profile")
            }
            if (sdkInt >= 35) { // Build.VERSION_CODES.VANILLA_ICE_CREAM
                add("no_add_private_profile")
            }
        }

        private val ROM_EXTRA_RESTRICTIONS: List<String>
            get() = buildList {
                // Kept in the cleanup list (suspension/purge) for devices that ran earlier versions.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    add(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    addAll(org.nivut.app.provisioning.RomAutoEnroll.ANDROID_13_WIFI_RESTRICTIONS)
                }
            }

        /**
         * Constant-time comparison of hex HMAC signatures, failing closed on empty or blank strings
         * (prevents a bypass if the HMAC computation returned empty).
         */
        internal fun signaturesMatchConstantTime(expectedHex: String, providedHex: String): Boolean {
            if (expectedHex.isBlank() || providedHex.isBlank()) return false
            val expectedBytes = expectedHex.trim().lowercase(java.util.Locale.ROOT).toByteArray(Charsets.UTF_8)
            val providedBytes = providedHex.trim().lowercase(java.util.Locale.ROOT).toByteArray(Charsets.UTF_8)
            return java.security.MessageDigest.isEqual(expectedBytes, providedBytes)
        }

        /**
         * Evaluates whether the temporary VPN configuration window is still valid using a monotonic
         * clock (`elapsedRealtime` + `BOOT_COUNT`), with safe backward-compatible reads for
         * preferences left by earlier versions when the clock was set back.
         */
        internal fun isTempVpnUnlockActive(
            untilElapsed: Long,
            savedBootCount: Int,
            nowElapsed: Long,
            currentBootCount: Int,
            legacyUntilWall: Long,
            nowWall: Long,
            maxWindowMs: Long = VPN_TEMP_UNLOCK_WINDOW_MS
        ): Boolean {
            if (untilElapsed > 0L) {
                if (savedBootCount != -1 && currentBootCount != -1 && savedBootCount != currentBootCount) {
                    return false
                }
                val remaining = untilElapsed - nowElapsed
                return remaining > 0L && remaining <= maxWindowMs
            }
            if (legacyUntilWall > 0L) {
                val remainingWall = legacyUntilWall - nowWall
                return remainingWall > 0L && remainingWall <= maxWindowMs
            }
            return false
        }

        /**
         * Extracts the `package -> webViewMode` map from a preset `dataObj`, accepting both the
         * `JSONObject` format (local `.nivut` backups) and a `JSONArray` of `"pkg=mode"` (old-format
         * presets, where keys cannot contain dots).
         */
        internal fun parseAppWebViewModesFromPreset(dataObj: org.json.JSONObject): Map<String, String> {
            val obj = dataObj.optJSONObject("appWebViewModes")
            if (obj != null) {
                val out = LinkedHashMap<String, String>()
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val pkg = keys.next()
                    val mode = EmbeddedBrowserDetector.normalizeAppModeOrNull(obj.optString(pkg, "")) ?: continue
                    if (pkg.isNotBlank() && mode != EmbeddedBrowserDetector.APP_MODE_INHERIT) {
                        out[pkg] = mode
                    }
                }
                return out
            }
            val arr = dataObj.optJSONArray("appWebViewModes") ?: return emptyMap()
            val entries = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.optString(i, "")
                if (item.isNotBlank()) entries.add(item)
            }
            return EmbeddedBrowserDetector.parseAppWebViewModeEntries(entries)
        }

        internal val KNOWN_BROWSER_PACKAGES = listOf(
            "com.android.chrome",
            "com.chrome.beta",
            "org.mozilla.firefox",
            "org.mozilla.focus",
            "com.opera.browser",
            "com.opera.mini.native",
            "com.microsoft.emmx",              // Edge
            "com.sec.android.app.sbrowser",    // Samsung Internet
            "com.brave.browser",
            "com.duckduckgo.mobile.android",
            "com.android.browser",             // Navegador AOSP antiguo
            "com.UCMobile.intl",
            "com.kiwibrowser.browser",
            "com.google.android.googlequicksearchbox" // App de Google / Asistente / Lens (Punto 1)
        )

        /** Once-per-process guard for autoGrantDeclaredPermissions. */
        @Volatile private var permissionsAutoGranted = false

        /**
         * When the kosher launcher was last set as the home screen with a SINGLE persistent entry
         * (`System.currentTimeMillis`). See `reafirmarHomeSiHaceFalta`. Not administrator
         * configuration: technical state, cleared every time Nivut adds or removes the entry on its own
         * (turning the launcher on or off, suspending), so the next re-apply consolidates it again.
         */
        const val KEY_HOME_PPA_TS = "nivut_home_ppa_ts_v1"

        /** How often the home entry is re-consolidated anyway, even if "Home" already opens ours. */
        private const val HOME_PPA_VIGENCIA_MS = 24L * 60 * 60 * 1000

        private const val GOOGLE_PLAY_SERVICES_PACKAGE = "com.google.android.gms"
        private const val FRP_CONFIG_CHANGED_ACTION = "com.google.android.gms.auth.FRP_CONFIG_CHANGED"

        private val LEGACY_FRP_ACCOUNT_KEYS = listOf(
            "factoryResetProtectionAccounts",
            "factoryResetProtectionAdmin",
            "factoryResetProtectionAdmins"
        )

    }

    private fun currentBootCount(): Int = try {
        android.provider.Settings.Global.getInt(
            context.contentResolver,
            android.provider.Settings.Global.BOOT_COUNT,
            -1
        )
    } catch (_: Exception) {
        -1
    }

    private fun applySelfUserControlProtection(enable: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            if (!dpm.isDeviceOwnerApp(context.packageName)) return
            val desired = if (enable) listOf(context.packageName) else emptyList()
            val current = try {
                dpm.getUserControlDisabledPackages(adminComponent)
            } catch (_: Exception) {
                null
            }
            if (current == null || current.toSet() != desired.toSet()) {
                dpm.setUserControlDisabledPackages(adminComponent, desired)
            }
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "applySelfUserControlProtection($enable): ${e.message}")
        }
    }

    private fun setRestriction(restriction: String, enable: Boolean): Boolean {
        // With Nivut suspended, enabling a restriction stores the INTENT but does not apply it to the
        // system: the device must stay free until resumed. reapplyAllRestrictions applies it then,
        // reading this same preference. Disabling is always applied: removing something can never
        // break the "no restrictions" promise.
        if (enable && isNivutSuspended()) {
            saveState(restriction, true)
            android.util.Log.i("PolicyManager", "Nivut suspended: $restriction saved but not applied")
            return true
        }
        if (enable &&
            (restriction == UserManager.DISALLOW_INSTALL_APPS ||
                restriction == UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    restriction == UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY)) &&
            TempInstallWindowManager.isActive(context)
        ) {
            saveState(restriction, true)
            android.util.Log.i("PolicyManager", "Temporary window active: $restriction saved until it closes")
            return true
        }
        return try {
            if (enable) {
                dpm.addUserRestriction(adminComponent, restriction)
            } else {
                dpm.clearUserRestriction(adminComponent, restriction)
            }
            saveState(restriction, enable)
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    private fun saveState(restriction: String, enabled: Boolean) {
        val prefs = PrefsHelper.getMdmPrefs(context)
        prefs.edit().putBoolean(restriction, enabled).apply()
    }

    /**
     * Same as `setRestriction`, but first reads the real state and does not write if it already
     * matches (battery saving). The preference is always saved, as in `setRestriction`. If the
     * read fails, it writes as before.
     */
    private fun setRestriccionSiDifiere(restriction: String, enable: Boolean): Boolean {
        val puestaPorNosotros = try {
            dpm.getUserRestrictions(adminComponent).getBoolean(restriction, false)
        } catch (e: Exception) {
            null
        }
        val hayQueEscribir = if (enable) {
            val efectiva = try {
                (context.getSystemService(Context.USER_SERVICE) as UserManager).hasUserRestriction(restriction)
            } catch (e: Exception) {
                null
            }
            PolicyReconciler.hayQueAplicar(true, puestaPorNosotros, efectiva)
        } else {
            PolicyReconciler.hayQueQuitar(puestaPorNosotros)
        }
        if (hayQueEscribir) return setRestriction(restriction, enable)
        saveState(restriction, enable)
        return true
    }

    /**
     * What the system has set NOW, read once per re-apply: the restrictions this Device Owner set
     * and the ones that really apply to the user. Either may be `null` if the read failed; in that
     * case `PolicyReconciler` always answers "must apply".
     */
    private class RestriccionesReales(
        private val delAdmin: Bundle?,
        private val efectivas: Bundle?
    ) {
        fun puestaPorNosotros(r: String): Boolean? = delAdmin?.getBoolean(r, false)
        fun efectiva(r: String): Boolean? = efectivas?.getBoolean(r, false)
        fun yaPuesta(r: String): Boolean =
            !PolicyReconciler.hayQueAplicar(true, puestaPorNosotros(r), efectiva(r))
    }

    private fun leerRestriccionesReales(): RestriccionesReales {
        val delAdmin = try {
            dpm.getUserRestrictions(adminComponent)
        } catch (e: Exception) {
            null
        }
        val efectivas = try {
            (context.getSystemService(Context.USER_SERVICE) as UserManager).userRestrictions
        } catch (e: Exception) {
            null
        }
        return RestriccionesReales(delAdmin, efectivas)
    }

    /**
     * With suspension active, enabling a policy stores the INTENT in the preferences but does not
     * touch the system: the device must stay free until resumed, and then reapplyAllRestrictions
     * applies it reading this same preference.
     *
     * Disabling is never deferred: removing something cannot break the "no restrictions" promise.
     *
     * @return true if the change was deferred (the caller must stop here).
     */
    private fun deferIfSuspended(prefKey: String, enable: Boolean): Boolean {
        if (!enable || !isNivutSuspended()) return false
        PrefsHelper.getMdmPrefs(context).edit().putBoolean(prefKey, true).apply()
        android.util.Log.i("PolicyManager", "Nivut suspended: '$prefKey' saved but not applied")
        return true
    }

    // ─────────────────────────────────────────────
    // SYSTEM POLICIES
    // ─────────────────────────────────────────────

    fun setFactoryResetBlocked(block: Boolean): Boolean {
        if (deferIfSuspended(UserManager.DISALLOW_FACTORY_RESET, block)) return true
        val ok = setRestriction(UserManager.DISALLOW_FACTORY_RESET, block)
        // DISALLOW_FACTORY_RESET alone removes the Settings option: there is no public guarantee that
        // it also blocks the recovery menu outside Samsung. On Samsung with the Knox SDK integrated and
        // licensed, KnoxHardening also tries the real recovery block; if the SDK is not integrated or
        // the device is not Samsung, this call does nothing (it neither fails nor affects the rest).
        KnoxHardening.setFactoryResetBlocked(context, block)
        return ok
    }

    fun setInstallAppsBlocked(block: Boolean): Boolean {
        val prefs = PrefsHelper.getMdmPrefs(context)
        val previousState = prefs.getBoolean("install_apps_blocked_admin", false)
        prefs.edit().putBoolean("install_apps_blocked_admin", block).apply()
        if (refreshInstallRestriction()) {
            return true
        }

        // Do not show a state Android did not accept. Restore the previous intent and try to
        // re-impose it before reporting the failure.
        prefs.edit().putBoolean("install_apps_blocked_admin", previousState).apply()
        refreshInstallRestriction()
        return false
    }

    fun isInstallAppsBlocked(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("install_apps_blocked_admin", false)
    }

    fun refreshInstallRestriction(): Boolean {
        val prefs = PrefsHelper.getMdmPrefs(context)
        if (prefs.getBoolean("nivut_suspended", false)) {
            android.util.Log.i("PolicyManager", "Nivut suspended: skipping refreshInstallRestriction")
            return true
        }
        if (prefs.getBoolean("mdm_install_in_progress", false)) {
            android.util.Log.i("PolicyManager", "MDM install in progress: skipping refreshInstallRestriction")
            return true
        }
        if (TempInstallWindowManager.isActive(context)) {
            android.util.Log.i("PolicyManager", "Temporary install window active: skipping refreshInstallRestriction")
            return true
        }
        if (org.nivut.app.util.PlayStoreSurgicalManager.mustKeepPlayStoreOpen(context)) {
            android.util.Log.i("PolicyManager", "Surgical Google Play session active: skipping refreshInstallRestriction")
            return true
        }

        val isBlocked = prefs.getBoolean("install_apps_blocked_admin", false)
        val allowed = prefs.getStringSet("allowed_packages", null) ?: emptySet()
        val hasAllowedApps = allowed.any { it != context.packageName && it != "org.nivut.app" }

        val openModeEffective = isPlayStoreOpenNoImagesEffective()
        val appController = AppController(context)
        // `setRestriccionSiDifiere` instead of `setRestriction`. This runs at the end of every
        // re-apply (every 15 min): setting or clearing a restriction that is already right rewrote the
        // system policy file anyway. See PolicyReconciler.
        if (PlayStoreOpenModePolicy.shouldEnforceProgrammaticInstall(isBlocked, openModeEffective, hasAllowedApps)) {
            // Programmatic block: allows installs at system level, but PackageReceiver filters by code
            if (!setRestriccionSiDifiere(UserManager.DISALLOW_INSTALL_APPS, false)) return false
            prefs.edit().putBoolean("install_blocked_programmatic", true).apply()
            if (openModeEffective) {
                ensurePlayStoreVisibleForOpenMode()
            } else {
                try {
                    // Respect the explicit Play Store preference (if suspend_com.android.vending is false, do not suspend)
                    val isPlayStoreSuspended = prefs.getBoolean("suspend_com.android.vending", true)
                    appController.suspendApp("com.android.vending", isPlayStoreSuspended)
                } catch (e: Exception) {
                    android.util.Log.w("PolicyManager", "Could not update Play Store state", e)
                }
            }
        } else if (isBlocked) {
            // Bloqueo nativo estricto: bloquea a nivel de OS
            if (!setRestriccionSiDifiere(UserManager.DISALLOW_INSTALL_APPS, true)) return false
            prefs.edit().putBoolean("install_blocked_programmatic", false).apply()
            try {
                // Respect the explicit Play Store preference (if suspend_com.android.vending is false, do not suspend)
                val isPlayStoreSuspended = prefs.getBoolean("suspend_com.android.vending", true)
                appController.suspendApp("com.android.vending", isPlayStoreSuspended)
            } catch (e: Exception) {
                android.util.Log.w("PolicyManager", "Could not update Play Store state", e)
            }
        } else {
            // Sin bloqueo
            if (!setRestriccionSiDifiere(UserManager.DISALLOW_INSTALL_APPS, false)) return false
            prefs.edit().putBoolean("install_blocked_programmatic", false).apply()
            try {
                val isPlayStoreSuspended = prefs.getBoolean("suspend_com.android.vending", false)
                appController.suspendApp("com.android.vending", isPlayStoreSuspended)
            } catch (e: Exception) {
                android.util.Log.w("PolicyManager", "Could not update Play Store state", e)
            }
        }
        return true
    }

    fun isPlayStoreSuspended(): Boolean {
        val prefs = PrefsHelper.getMdmPrefs(context)
        return prefs.getBoolean("suspend_com.android.vending", prefs.getBoolean("install_apps_blocked_admin", false))
    }

    /**
     * Switch 1 of "Play Store block": blocks/suspends the Google Play app (`com.android.vending`),
     * also reflected in the Apps section.
     */
    fun isPlayStoreAppBlocked(): Boolean {
        val prefs = PrefsHelper.getMdmPrefs(context)
        return isPlayStoreSuspended() || prefs.getBoolean("hide_${AppController.PKG_PLAY_STORE}", false)
    }

    fun setPlayStoreAppBlocked(block: Boolean): Boolean {
        val prefs = PrefsHelper.getMdmPrefs(context)
        val appController = AppController(context)
        return if (block) {
            val suspendedOk = appController.suspendApp(AppController.PKG_PLAY_STORE, true)
            if (suspendedOk) {
                true
            } else {
                prefs.edit().putBoolean("suspend_${AppController.PKG_PLAY_STORE}", true).commit()
                isPlayStoreAppBlocked()
            }
        } else {
            prefs.edit()
                .putBoolean("hide_${AppController.PKG_PLAY_STORE}", false)
                .putBoolean("suspend_${AppController.PKG_PLAY_STORE}", false)
                .commit()
            val unhid = appController.hideApp(AppController.PKG_PLAY_STORE, false)
            val unsuspended = appController.suspendApp(AppController.PKG_PLAY_STORE, false)
            unhid || unsuspended || !isPlayStoreAppBlocked()
        }
    }

    /**
     * Switch 2 of "Play Store block": accessibility bounce when opening Play Store (prevents
     * opening it from links or other apps without depending on `install_apps_blocked_admin`).
     */
    fun isPlayStoreAccessibilityBlocked(): Boolean {
        val prefs = PrefsHelper.getMdmPrefs(context)
        if (prefs.contains(KEY_PLAY_STORE_A11Y_BLOCKED)) {
            return prefs.getBoolean(KEY_PLAY_STORE_A11Y_BLOCKED, false)
        }
        return isInstallAppsBlocked() || isPlayStoreAppBlocked()
    }

    fun setPlayStoreAccessibilityBlocked(block: Boolean): Boolean {
        if (deferIfSuspended(KEY_PLAY_STORE_A11Y_BLOCKED, block)) return true
        PrefsHelper.getMdmPrefs(context).edit()
            .putBoolean(KEY_PLAY_STORE_A11Y_BLOCKED, block)
            .commit()
        return true
    }

    /**
     * Optional "Play Store open without images (authorized apps only)" mode. Off by default
     * (`false`): only enabled when the administrator turns the switch on explicitly (and it applies
     * while this device's store is open, i.e. `kosher`, `work` or `lite`, and it is not an offline ROM).
     */
    fun isPlayStoreOpenNoImagesEnabled(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean(KEY_PLAY_STORE_OPEN_NO_IMAGES, false)
    }

    fun isPlayStoreOpenNoImagesEffective(): Boolean {
        return PlayStoreOpenModePolicy.isEffectivelyActive(
            switchEnabled = isPlayStoreOpenNoImagesEnabled(),
            storeMode = PlayStoreManager.mode(context),
            isRomOffline = org.nivut.app.provisioning.RomAutoEnroll.isOfflineRomMode()
        )
    }

    /**
     * Unhides and unsuspends `com.android.vending` in the system when the open-without-images mode
     * is active, WITHOUT overwriting `hide_com.android.vending` or `suspend_com.android.vending`,
     * so the previous policy is restored if the mode is turned off.
     */
    fun ensurePlayStoreVisibleForOpenMode() {
        if (!isPlayStoreOpenNoImagesEffective() || isNivutSuspended()) return
        try {
            val yaOculta = try {
                dpm.isApplicationHidden(adminComponent, AppController.PKG_PLAY_STORE)
            } catch (_: Exception) {
                false
            }
            if (yaOculta) {
                AppUnhideGuard.unhideSafely(context, dpm, adminComponent, AppController.PKG_PLAY_STORE)
            }
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "ensurePlayStoreVisibleForOpenMode(unhide): ${e.message}")
        }
        try {
            val yaSuspendida = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    dpm.isPackageSuspended(adminComponent, AppController.PKG_PLAY_STORE)
                } catch (_: Exception) {
                    true
                }
            } else {
                true
            }
            if (yaSuspendida) {
                dpm.setPackagesSuspended(adminComponent, arrayOf(AppController.PKG_PLAY_STORE), false)
            }
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "ensurePlayStoreVisibleForOpenMode(unsuspend): ${e.message}")
        }
    }

    fun syncPlayStoreOpenModeState() {
        if (isNivutSuspended()) return
        refreshInstallRestriction()
        if (isPlayStoreOpenNoImagesEffective()) {
            ensurePlayStoreVisibleForOpenMode()
            org.nivut.app.receiver.BootReceiver.ensureVpnRunning(context)
        } else if (!org.nivut.app.util.UpdateFlowManager.mustKeepPlayStoreOpen(context) &&
            !TempInstallWindowManager.isActive(context) &&
            !org.nivut.app.util.PlayStoreSurgicalManager.mustKeepPlayStoreOpen(context)
        ) {
            restoreInstallRestrictions()
            org.nivut.app.service.NivutAccessibilityService.onPlayStoreOpenModeDisabled()
        }
        if (isKioskLockTaskEnabled()) {
            applyKioskLockTask(true)
        }
    }

    fun setPlayStoreOpenNoImages(enabled: Boolean): Boolean {
        if (deferIfSuspended(KEY_PLAY_STORE_OPEN_NO_IMAGES, enabled)) return true
        PrefsHelper.getMdmPrefs(context).edit()
            .putBoolean(KEY_PLAY_STORE_OPEN_NO_IMAGES, enabled)
            .commit()
        syncPlayStoreOpenModeState()
        return true
    }

    fun restoreInstallRestrictions() {
        val prefs = PrefsHelper.getMdmPrefs(context)
        // With a GOOGLE PLAY update in progress this must not run: it would clear the install flag,
        // block app installs again and re-hide/re-suspend Play Store mid-download. Whoever calls it at
        // that moment is another install (the device store, the OTA) that finished; the flow's close
        // restores the restrictions and calls here once the flow is already marked closed.
        if (org.nivut.app.util.UpdateFlowManager.mustKeepPlayStoreOpen(context) ||
            org.nivut.app.util.PlayStoreSurgicalManager.mustKeepPlayStoreOpen(context)
        ) {
            android.util.Log.i("PolicyManager", "restoreInstallRestrictions: Google Play flow or surgical window in progress; its close restores it")
            return
        }
        if (TempInstallWindowManager.isActive(context)) {
            prefs.edit().putBoolean("mdm_install_in_progress", false).apply()
            android.util.Log.i("PolicyManager", "restoreInstallRestrictions: temporary window active; restrictions are restored on expiry")
            return
        }
        prefs.edit().putBoolean("mdm_install_in_progress", false).apply()
        if (prefs.getBoolean("nivut_suspended", false)) {
            android.util.Log.i("PolicyManager", "Nivut suspended: install blocks are not re-imposed")
            return
        }
        
        // Restore the unknown-sources restriction if it was previously on
        if (isRestrictionEnabled(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES)) {
            try {
                dpm.addUserRestriction(adminComponent, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES)
                android.util.Log.i("PolicyManager", "Restored DISALLOW_INSTALL_UNKNOWN_SOURCES restriction")
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        
        // Restore the app restriction (native or programmatic)
        refreshInstallRestriction()

        // Restore Play Store hidden and suspended state according to its preferences
        if (isPlayStoreOpenNoImagesEffective()) {
            ensurePlayStoreVisibleForOpenMode()
        } else {
            try {
                val shouldHidePlayStore = prefs.getBoolean("hide_com.android.vending", false)
                val shouldSuspendPlayStore = prefs.getBoolean("suspend_com.android.vending", prefs.getBoolean("install_apps_blocked_admin", false))
                
                if (shouldHidePlayStore) {
                    AppUnhideGuard.clear(context, "com.android.vending")
                    dpm.setApplicationHidden(adminComponent, "com.android.vending", true)
                } else {
                    AppUnhideGuard.unhideSafely(context, dpm, adminComponent, "com.android.vending")
                }
                if (!shouldHidePlayStore) {
                    dpm.setPackagesSuspended(adminComponent, arrayOf("com.android.vending"), shouldSuspendPlayStore)
                }
            } catch (e: Exception) {
                android.util.Log.w("PolicyManager", "Could not restore Play Store hide/suspend state: ${e.message}")
            }
        }
    }

    /**
     * Lifts Play Store and the install restrictions at system level without altering the
     * administrator's saved preferences, so when the window ends everything returns exactly to its
     * previous configuration.
     */
    fun applyTempInstallWindowOpen() {
        try {
            dpm.clearUserRestriction(adminComponent, UserManager.DISALLOW_INSTALL_APPS)
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "Could not lift DISALLOW_INSTALL_APPS: ${e.message}")
        }
        try {
            dpm.clearUserRestriction(adminComponent, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES)
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "Could not lift DISALLOW_INSTALL_UNKNOWN_SOURCES: ${e.message}")
        }
        try {
            AppUnhideGuard.unhideSafely(context, dpm, adminComponent, AppController.PKG_PLAY_STORE)
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "Could not unhide Play Store: ${e.message}")
        }
        try {
            dpm.setPackagesSuspended(adminComponent, arrayOf(AppController.PKG_PLAY_STORE), false)
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "Could not unsuspend Play Store: ${e.message}")
        }
        if (isKioskLockTaskEnabled()) {
            applyKioskLockTask(true)
        }
    }

    fun applyTempInstallWindowClosed() {
        restoreInstallRestrictions()
        if (isKioskLockTaskEnabled()) {
            applyKioskLockTask(true)
        }
    }

    fun setHideSuspendedApps(block: Boolean) {
        if (deferIfSuspended("hide_suspended_apps", block)) return
        val prefs = PrefsHelper.getMdmPrefs(context)
        prefs.edit().putBoolean("hide_suspended_apps", block).apply()
        val appController = AppController(context)
        val installedApps = appController.getUserApps(loadIcon = false)
        for (app in installedApps) {
            if (app.isSuspended) {
                appController.hideApp(app.packageName, block)
            }
        }
    }

    fun isHideSuspendedApps(): Boolean {
        val prefs = PrefsHelper.getMdmPrefs(context)
        return prefs.getBoolean("hide_suspended_apps", false)
    }

    fun setUninstallAppsBlocked(block: Boolean) =
        setRestriction(UserManager.DISALLOW_UNINSTALL_APPS, block)

    fun setDebuggingFeaturesBlocked(block: Boolean): Boolean {
        PrefsHelper.getMdmPrefs(context).edit()
            .remove(KEY_ADB_TEMP_UNLOCK_UNTIL_ELAPSED)
            .remove(KEY_ADB_TEMP_UNLOCK_BOOT_COUNT)
            .remove(KEY_ADB_TEMP_UNLOCK_WAS_BLOCKED)
            .apply()
        return setRestriction(UserManager.DISALLOW_DEBUGGING_FEATURES, block)
    }

    fun isUserSwitchBlocked(): Boolean =
        isRestrictionEnabled(UserManager.DISALLOW_USER_SWITCH)

    fun setUserSwitchBlocked(block: Boolean): Boolean {
        val ok = setRestriction(UserManager.DISALLOW_USER_SWITCH, block)
        if (!(block && isNivutSuspended())) {
            PROFILE_CREATION_RESTRICTIONS.forEach { restriction ->
                try {
                    if (block) {
                        dpm.addUserRestriction(adminComponent, restriction)
                    } else {
                        dpm.clearUserRestriction(adminComponent, restriction)
                    }
                } catch (_: Exception) {}
            }
        }
        return ok
    }

    fun setModifyAccountsBlocked(block: Boolean) =
        setRestriction(UserManager.DISALLOW_MODIFY_ACCOUNTS, block)

    fun setSafeBootBlocked(block: Boolean) =
        setRestriction(UserManager.DISALLOW_SAFE_BOOT, block)

    fun setUnknownSourcesBlocked(block: Boolean) =
        setRestriction(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES, block)

    fun setWifiConfigBlocked(block: Boolean): Boolean {
        val r1 = setRestriction(UserManager.DISALLOW_CONFIG_WIFI, block)
        val r2 = setRestriction(UserManager.DISALLOW_NETWORK_RESET, block)
        // Note on the former "if (SDK >= P)" guard: it added no compatibility, it removed it.
        // UserManager.DISALLOW_CONFIG_MOBILE_NETWORKS is a compile-time String constant, so the compiler
        // replaces it with its literal ("no_config_mobile_networks") and the bytecode is identical to
        // passing the string by hand: the constant was never "missing" on Android 7/8. And if the system
        // rejected the key, setRestriction already catches the exception and returns false. With the
        // guard, on Android 7/8 the restriction was not attempted yet true was returned: the UI reported
        // a block that did not exist. It is now always attempted and the real result reported.
        val r3 = setRestriction(UserManager.DISALLOW_CONFIG_MOBILE_NETWORKS, block)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            for (extraWifi in org.nivut.app.provisioning.RomAutoEnroll.ANDROID_13_WIFI_RESTRICTIONS) {
                if (!block && isRestrictionEnabled(extraWifi)) {
                    setRestriction(extraWifi, false)
                } else if (block && org.nivut.app.provisioning.RomAutoEnroll.isOfflineRomMode()) {
                    setRestriction(extraWifi, true)
                }
            }
        }
        return r1 && r2 && r3
    }

    // ─────────────────────────────────────────────
    // HARDWARE Y PANTALLA
    // ─────────────────────────────────────────────

    fun setCameraDisabled(disabled: Boolean): Boolean {
        if (deferIfSuspended("camera_disabled", disabled)) return true
        return try {
            dpm.setCameraDisabled(adminComponent, disabled)
            PrefsHelper.getMdmPrefs(context).edit().putBoolean("camera_disabled", disabled).apply()
            true
        } catch (e: SecurityException) {
            e.printStackTrace()
            false
        }
    }

    fun isCameraDisabled(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("camera_disabled", false)
    }

    fun setScreenCaptureBlocked(block: Boolean): Boolean {
        if (deferIfSuspended("screen_capture_blocked", block)) return true
        return try {
            dpm.setScreenCaptureDisabled(adminComponent, block)
            PrefsHelper.getMdmPrefs(context).edit().putBoolean("screen_capture_blocked", block).apply()
            true
        } catch (e: SecurityException) {
            e.printStackTrace()
            false
        }
    }

    fun isScreenCaptureBlocked(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("screen_capture_blocked", false)
    }

    fun setStatusBarDisabled(disabled: Boolean): Boolean {
        if (deferIfSuspended("statusbar_disabled", disabled)) return true
        return try {
            dpm.setStatusBarDisabled(adminComponent, disabled)
            PrefsHelper.getMdmPrefs(context).edit().putBoolean("statusbar_disabled", disabled).apply()
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun isStatusBarDisabled(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("statusbar_disabled", false)
    }

    /**
     * Persistent notifications of managed services (`WatchdogForegroundService`,
     * `NivutVpnService`, `WatermarkService`). Off by default (`false`).
     */
    fun isPersistentNotificationsEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(
            PersistentNotificationPolicy.KEY_PREF_PERSISTENT_NOTIFICATIONS,
            false
        )

    fun setPersistentNotificationsEnabled(enable: Boolean): Boolean {
        if (deferIfSuspended(PersistentNotificationPolicy.KEY_PREF_PERSISTENT_NOTIFICATIONS, enable)) return true
        PrefsHelper.getMdmPrefs(context).edit()
            .putBoolean(PersistentNotificationPolicy.KEY_PREF_PERSISTENT_NOTIFICATIONS, enable)
            .apply()
        org.nivut.app.util.ManagedServiceStarter.syncRunningServices()
        return true
    }

    /**
     * @param enabled  Turns the kosher launcher on or off.
     * @param openImmediately  If true (default), on enable it opens NivutLauncherActivity right away
     *                         and on disable it returns to the native launcher. Pass false when called
     *                         from applyAllPolicies / Watchdog so the user is not interrupted.
     */
    // ─────────────────────────────────────────────
    // REAL OPERATING-SYSTEM KIOSK (Lock Task)
    //
    // WHAT PROBLEM IT SOLVES. `NivutLauncherActivity` is a regular Compose Activity registered as the
    // preferred launcher with `addPersistentPreferredActivity`. That makes it THE home screen, but
    // it does **not prevent leaving it**: anything that launches another Activity (a notification, a
    // deep link, an intent from another app, the recents button on some devices) takes the user out
    // of the kosher launcher with the app open. The launcher's allowed-apps list is an interface
    // decision that nobody enforces.
    //
    // With Lock Task, **the operating system** enforces it: only the packages on the allow list can
    // be opened, and the attempt to open any other is rejected by Android, not by Nivut.
    //
    // WHY `LOCK_TASK_FEATURE_NONE` IS NOT USED. `NONE` also blocks the power menu and the lock
    // screen. A device that cannot be left AND cannot be turned off AND has no lock screen is easy
    // to create and very hard to undo. The chosen set leaves:
    //   - HOME: the home button returns to the kosher launcher (what we want);
    //   - GLOBAL_ACTIONS: the device can be powered off and restarted;
    //   - KEYGUARD: there is still a lock screen;
    //   - NOTIFICATIONS: notifications are visible (otherwise not even a missed call shows).
    // and leaves out OVERVIEW (recents), which is the escape route that matters. For a total kiosk,
    // switch this constant to `LOCK_TASK_FEATURE_NONE`, but test it on a spare device first.
    //
    // WARNING TO READ BEFORE TURNING IT ON. In Lock Task only the packages on the list open. **If the
    // phone dialer is not in the launcher's allowed apps, the emergency code `*#*#78742#*#*` cannot
    // be dialed**, and that is the device's recovery route. Nivut always adds itself; the dialer is
    // the administrator's decision. That is why the switch is OFF by default.
    // ─────────────────────────────────────────────

    // ─────────────────────────────────────────────
    // KEYPAD PHONE MODE
    //
    // Nokia-style home screen driven with the d-pad and numbers, with its own icons per FUNCTION
    // (Calls, Contacts, Messages...) instead of each app's original icon. See
    // ui/launcher/NokiaKeypadScreen.kt and NokiaIconSet.kt.
    //
    // There are TWO separate switches on purpose:
    //   - `nokia_keypad_mode` changes the launcher screen. Harmless: can be turned on and off safely.
    //   - `nokia_touch_enabled` turns off touch INSIDE the launcher. This one has an edge: on a
    //     device without physical keys it leaves the home screen manageable only through the
    //     admin screen (or the 3 s emergency gesture in the top-right corner). That is why it is ON
    //     by default: turning touch off is an explicit decision.
    // ─────────────────────────────────────────────

    fun isNokiaKeypadMode(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean("nokia_keypad_mode", false)

    fun setNokiaKeypadMode(enable: Boolean): Boolean {
        if (deferIfSuspended("nokia_keypad_mode", enable)) return true
        PrefsHelper.getMdmPrefs(context).edit().putBoolean("nokia_keypad_mode", enable).apply()
        if (enable) {
            // Keypad mode requires the kosher launcher to be active
            if (!isNivutLauncherEnabled()) {
                setNivutLauncherEnabled(true, openImmediately = true)
            } else {
                try {
                    val i = Intent(context, org.nivut.app.ui.launcher.NivutLauncherActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                        putExtra("REFRESH_NOKIA", true)
                    }
                    context.startActivity(i)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        } else {
            if (isNivutLauncherEnabled()) {
                try {
                    val i = Intent(context, org.nivut.app.ui.launcher.NivutLauncherActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                        putExtra("REFRESH_NOKIA", true)
                    }
                    context.startActivity(i)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }
        return true
    }

    fun isNokiaTouchEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean("nokia_touch_enabled", true)

    fun setNokiaTouchEnabled(enable: Boolean): Boolean {
        if (deferIfSuspended("nokia_touch_enabled", enable)) return true
        PrefsHelper.getMdmPrefs(context).edit().putBoolean("nokia_touch_enabled", enable).apply()
        if (isNivutLauncherEnabled()) {
            try {
                val i = Intent(context, org.nivut.app.ui.launcher.NivutLauncherActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra("REFRESH_NOKIA", true)
                }
                context.startActivity(i)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        return true
    }

    fun isKioskLockTaskEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean("kiosk_lock_task_enabled", false)

    /**
     * Packages that may run in Lock Task: the kosher launcher's allowed ones, plus Nivut. Nivut
     * is always included, without exception: it is the one entering Lock Task, the one that must be
     * able to release it, and the one showing the recovery screen.
     */
    private fun lockTaskAllowedPackages(): Array<String> {
        val allowed = PrefsHelper.getMdmPrefs(context)
            .getStringSet("allowed_packages", null) ?: emptySet()
        val dialerPkgs = try {
            val dialIntent = Intent(Intent.ACTION_DIAL)
            context.packageManager.queryIntentActivities(
                dialIntent,
                PackageManager.MATCH_SYSTEM_ONLY
            ).mapNotNull { it.activityInfo?.packageName }.toSet()
        } catch (_: Exception) {
            emptySet()
        }
        val extraEssential = setOf(
            context.packageName,
            "com.android.dialer",
            "com.google.android.dialer",
            "com.samsung.android.dialer",
            "com.samsung.android.incallui",
            "com.android.incallui",
            "com.android.server.telecom",
            "com.android.phone"
        )
        // While a GOOGLE PLAY update lasts, Play Store joins the list. Otherwise, with the kiosk on,
        // Android would not let it come to the front and the flow would keep reopening it until giving
        // up. UpdateFlowManager rewrites the list at start and end (refreshKioskForUpdate).
        val porActualizacion = try {
            if (org.nivut.app.util.UpdateFlowManager.mustKeepPlayStoreOpen(context) ||
                org.nivut.app.util.PlayStoreSurgicalManager.mustKeepPlayStoreOpen(context) ||
                isPlayStoreOpenNoImagesEffective()
            ) setOf("com.android.vending")
            else emptySet()
        } catch (_: Exception) {
            emptySet()
        }
        // The apps the Play store offers and installed. Without this, with the kiosk on, an app newly
        // installed from the store could not be opened.
        val deLaTienda = try {
            PlayStoreManager.kioskPackages(context)
        } catch (_: Exception) {
            emptySet()
        }
        val porVentanaTemporal = try {
            if (TempInstallWindowManager.isActive(context)) {
                setOf(
                    "com.android.vending",
                    "com.google.android.packageinstaller",
                    "com.android.packageinstaller"
                )
            } else {
                emptySet()
            }
        } catch (_: Exception) {
            emptySet()
        }
        return (allowed + dialerPkgs + extraEssential + porActualizacion + deLaTienda + porVentanaTemporal).toTypedArray()
    }

    fun setKioskLockTaskEnabled(enable: Boolean): Boolean {
        if (deferIfSuspended("kiosk_lock_task_enabled", enable)) return true
        return try {
            PrefsHelper.getMdmPrefs(context).edit()
                .putBoolean("kiosk_lock_task_enabled", enable).apply()
            applyKioskLockTask(enable)
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    /**
     * Applies the Lock Task state to the system. Called when the switch is turned on, when
     * re-applying restrictions after a reboot, and every time the launcher's allowed-apps list
     * changes (otherwise a newly allowed app could not be opened).
     */
    fun applyKioskLockTask(enable: Boolean) {
        // The real state is read and only what differs is written. This runs on EVERY re-apply (every
        // 15 min), with the kiosk on or off, and on Android 13 `setLockTaskPackages` saves
        // `device_policies.xml` and notifies the ActivityManager every time, even if the list is the
        // same. The order of the two writes (list first, features after) does not change. If a read
        // fails, it writes as before.
        try {
            val paquetes = if (enable) lockTaskAllowedPackages() else arrayOf()
            // `getLockTaskPackages` is public only since Android 8 (API 26). On 7.x it is not read:
            // `null` = "unknown" = written as before.
            val actuales = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    dpm.getLockTaskPackages(adminComponent).toList()
                } catch (e: Exception) {
                    null
                }
            } else {
                null
            }
            if (enable) {
                if (!PolicyReconciler.mismoConjunto(actuales, paquetes.toList())) {
                    dpm.setLockTaskPackages(adminComponent, paquetes)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    setLockTaskFeaturesSiDifiere(
                        DevicePolicyManager.LOCK_TASK_FEATURE_HOME or
                            DevicePolicyManager.LOCK_TASK_FEATURE_GLOBAL_ACTIONS or
                            DevicePolicyManager.LOCK_TASK_FEATURE_KEYGUARD or
                            DevicePolicyManager.LOCK_TASK_FEATURE_NOTIFICATIONS
                    )
                }
            } else {
                // Empty the list FIRST: with an empty list, any task still pinned releases itself. The other
                // way round (return the features and then empty) leaves a window in which the device stays
                // pinned with no list.
                if (!PolicyReconciler.mismoConjunto(actuales, emptyList())) {
                    dpm.setLockTaskPackages(adminComponent, paquetes)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    setLockTaskFeaturesSiDifiere(
                        DevicePolicyManager.LOCK_TASK_FEATURE_HOME or
                            DevicePolicyManager.LOCK_TASK_FEATURE_GLOBAL_ACTIONS or
                            DevicePolicyManager.LOCK_TASK_FEATURE_KEYGUARD or
                            DevicePolicyManager.LOCK_TASK_FEATURE_NOTIFICATIONS or
                            DevicePolicyManager.LOCK_TASK_FEATURE_OVERVIEW or
                            DevicePolicyManager.LOCK_TASK_FEATURE_SYSTEM_INFO
                    )
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.P)
    private fun setLockTaskFeaturesSiDifiere(deseadas: Int) {
        val actuales = try {
            dpm.getLockTaskFeatures(adminComponent)
        } catch (e: Exception) {
            null
        }
        if (actuales != deseadas) {
            dpm.setLockTaskFeatures(adminComponent, deseadas)
        }
    }

    private fun kosherLauncherComponent(): ComponentName =
        ComponentName(context, "org.nivut.app.ui.launcher.NivutLauncherActivity")

    internal fun setNivutLauncherComponentEnabled(enabled: Boolean): Boolean {
        return try {
            val pm = context.packageManager
            val component = kosherLauncherComponent()
            val currentState = pm.getComponentEnabledSetting(component)
            if (!PolicyReconciler.hayQueCambiarComponenteLauncher(
                    deseadoHabilitado = enabled,
                    estadoActual = currentState,
                    stateDefault = PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                    stateEnabled = PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    stateDisabled = PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                )
            ) {
                return false
            }
            val targetState = if (enabled) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            pm.setComponentEnabledSetting(component, targetState, PackageManager.DONT_KILL_APP)
            true
        } catch (e: Exception) {
            android.util.Log.w(
                "PolicyManager",
                "Could not change NivutLauncherActivity state (enabled=$enabled): ${e.message}"
            )
            false
        }
    }

    fun syncNivutLauncherComponentState() {
        val prefs = PrefsHelper.getMdmPrefs(context)
        val shouldBeEnabled = !prefs.getBoolean("nivut_purged", false) &&
            !isNivutSuspended() &&
            isNivutLauncherEnabled()
        val changed = setNivutLauncherComponentEnabled(shouldBeEnabled)
        if (changed && shouldBeEnabled) {
            prefs.edit().remove(KEY_HOME_PPA_TS).apply()
        }
    }

    fun disableNivutLauncherIfInactive() {
        val prefs = PrefsHelper.getMdmPrefs(context)
        val shouldBeEnabled = !prefs.getBoolean("nivut_purged", false) &&
            !isNivutSuspended() &&
            isNivutLauncherEnabled()
        if (!shouldBeEnabled) {
            try {
                dpm.clearPackagePersistentPreferredActivities(adminComponent, context.packageName)
            } catch (_: Exception) {}
            setNivutLauncherComponentEnabled(false)
        }
    }

    fun setNivutLauncherEnabled(enabled: Boolean, openImmediately: Boolean = true): Boolean {
        if (deferIfSuspended("nivut_launcher_enabled", enabled)) return true
        val prefs = PrefsHelper.getMdmPrefs(context)
        val wasEnabled = prefs.getBoolean("nivut_launcher_enabled", false)
        return try {
            prefs.edit().putBoolean("nivut_launcher_enabled", enabled).apply()
            
            val filter = android.content.IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addCategory(Intent.CATEGORY_DEFAULT)
            }
            val component = kosherLauncherComponent()
            
            if (enabled) {
                // Habilitar componente ANTES de fijar HOME preferido (manifest enabled="false").
                val componentJustEnabled = setNivutLauncherComponentEnabled(true)
                if (componentJustEnabled) {
                    prefs.edit().remove(KEY_HOME_PPA_TS).apply()
                }
                // Registrar launcher como preferido persistente (Device Owner)
                if (openImmediately) {
                    // Explicit request (admin screen, app, profile): always reaffirmed, as before.
                    dpm.addPersistentPreferredActivity(adminComponent, filter, component)
                    // On Android <= 13 this could add a duplicate: the next re-apply consolidates (removes all
                    // own entries and leaves one).
                    prefs.edit().remove(KEY_HOME_PPA_TS).apply()
                } else {
                    // Re-apply (15-min Watchdog, boot): only if needed. On Android <= 13 each call ADDED a
                    // duplicate entry the system never removes. See reafirmarHomeSiHaceFalta.
                    reafirmarHomeSiHaceFalta(filter, component)
                }

                // Apply wallpaper and dark MP3-style lock screen
                applyLauncherMp3Wallpaper()

                // Start the watermark service
                if (android.provider.Settings.canDrawOverlays(context)) {
                    try {
                        val intent = Intent(context, org.nivut.app.service.WatermarkService::class.java)
                        org.nivut.app.util.ManagedServiceStarter.start(context, intent)
                    } catch (e: Exception) {
                        android.util.Log.w("PolicyManager", "Could not start WatermarkService in the background: ${e.message}")
                    }
                }

                // Only open the screen right away when it comes from the UI, not from the Watchdog
                if (openImmediately) {
                    val launchIntent = Intent(context, org.nivut.app.ui.launcher.NivutLauncherActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                    }
                    context.startActivity(launchIntent)
                }
            } else {
                // Limpiar launcher preferido y deshabilitar componente
                try {
                    dpm.clearPackagePersistentPreferredActivities(adminComponent, context.packageName)
                } catch (e: Exception) {
                    android.util.Log.w("PolicyManager", "Could not clear preferred HOME: ${e.message}")
                }
                setNivutLauncherComponentEnabled(false)
                prefs.edit()
                    .remove("nivut_wallpaper_applied")
                    .remove(KEY_HOME_PPA_TS)
                    .apply()

                // Stop the watermark service
                try {
                    val intent = Intent(context, org.nivut.app.service.WatermarkService::class.java)
                    context.stopService(intent)
                } catch (_: Exception) {}

                // Only redirect to the native launcher when it comes from the UI and was active before
                if (openImmediately && wasEnabled) {
                    val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                        addCategory(Intent.CATEGORY_HOME)
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                    val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        context.packageManager.resolveActivity(
                            homeIntent,
                            PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        context.packageManager.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
                    }
                    val targetPkg = resolved?.activityInfo?.packageName
                    if (targetPkg != null && targetPkg != context.packageName) {
                        context.startActivity(homeIntent)
                    }
                }
            }
            true
        } catch (e: Exception) {
            if (enabled && !wasEnabled) {
                try {
                    prefs.edit().putBoolean("nivut_launcher_enabled", false).apply()
                } catch (_: Exception) {}
                setNivutLauncherComponentEnabled(false)
            }
            e.printStackTrace()
            false
        }
    }

    /**
     * Sets the kosher launcher as the home screen ONLY if needed, and without duplicates.
     *
     * THE DUPLICATE THAT ACCUMULATED FOREVER (Android <= 13). `reapplyAllRestrictions` called
     * `addPersistentPreferredActivity` on every Watchdog round (every 15 min) and on every boot. On
     * Android 13 and earlier the system does NOT deduplicate that list: `IntentResolver.addFilter`
     * does `mFilters.add(f)` on an `ArraySet`, and neither `PersistentPreferredActivity` nor
     * `IntentFilter` override `equals`, so each call adds a NEW entry (verified in AOSP 11 and 13).
     * They are stored in `/data/system/users/0/package-restrictions.xml` and re-read at boot: about
     * 96 per day, with no ceiling. That file is rewritten whole on each app state change, and each
     * time Home is pressed the system walks the list. On Android 14+ the policy engine already
     * deduplicates, but it still rewrote its own file on every call.
     *
     * Now it CONSOLIDATES (removes all own entries, which also removes duplicates accumulated by
     * earlier versions, and sets ONE) in these cases:
     *  1. The first time with this version, and each time Nivut adds or removes the entry on its own
     *     (turning the launcher on or off, suspending).
     *  2. If "Home" stopped opening our launcher. It is the same self-repair as before, now looking at
     *     the result instead of writing blindly.
     *  3. Once a day anyway (`HOME_PPA_VIGENCIA_MS`). There is no public way to read persistent
     *     entries: if one were lost outside Nivut while "Home" kept opening ours through a regular
     *     user preference, point 2 would not see it. This limits that gap to one day, and on
     *     Android <= 13 nothing accumulates (it removes before setting).
     * Result: from ~96 writes per day to 2, with no duplicates.
     *
     * It is the only persistent entry Nivut sets (verified with grep): removing "all own" touches
     * nothing else.
     */
    private fun reafirmarHomeSiHaceFalta(filter: android.content.IntentFilter, component: ComponentName) {
        val prefs = PrefsHelper.getMdmPrefs(context)
        val ahora = System.currentTimeMillis()
        val consolidada = PolicyReconciler.consolidacionVigente(
            prefs.getLong(KEY_HOME_PPA_TS, 0L), ahora, HOME_PPA_VIGENCIA_MS
        )
        if (PolicyReconciler.homeAlDia(consolidada, consolidada && homeResuelveA(component))) return
        try {
            dpm.clearPackagePersistentPreferredActivities(adminComponent, context.packageName)
        } catch (e: Exception) {
            e.printStackTrace()
        }
        dpm.addPersistentPreferredActivity(adminComponent, filter, component)
        prefs.edit().putLong(KEY_HOME_PPA_TS, ahora).apply()
        android.util.Log.i("PolicyManager", "Launcher kosher fijado como inicio (una sola entrada).")
    }

    /** Does "Home" open this component today? On any error, `false` (i.e. it is reaffirmed). */
    private fun homeResuelveA(component: ComponentName): Boolean = try {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.resolveActivity(
                home,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)
        }
        val ai = info?.activityInfo
        ai != null && ai.packageName == component.packageName && ai.name == component.className
    } catch (e: Exception) {
        false
    }

    private fun applyLauncherMp3Wallpaper() {
        var bitmap: android.graphics.Bitmap? = null
        try {
            val prefs = PrefsHelper.getMdmPrefs(context)
            if (prefs.getBoolean("nivut_wallpaper_applied", false)) return

            val wallpaperManager = android.app.WallpaperManager.getInstance(context)
            val bmp = android.graphics.Bitmap.createBitmap(1080, 1920, android.graphics.Bitmap.Config.ARGB_8888)
            bitmap = bmp
            val canvas = android.graphics.Canvas(bmp)
            val paint = android.graphics.Paint()
            
            // Degradado elegante: Gris azulado oscuro a Negro pizarra
            val shader = android.graphics.LinearGradient(
                0f, 0f, 0f, 1920f,
                android.graphics.Color.parseColor("#151821"),
                android.graphics.Color.parseColor("#090A0F"),
                android.graphics.Shader.TileMode.CLAMP
            )
            paint.shader = shader
            canvas.drawRect(0f, 0f, 1080f, 1920f, paint)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                wallpaperManager.setBitmap(bmp, null, true, android.app.WallpaperManager.FLAG_SYSTEM or android.app.WallpaperManager.FLAG_LOCK)
            } else {
                wallpaperManager.setBitmap(bmp)
            }
            prefs.edit().putBoolean("nivut_wallpaper_applied", true).apply()
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "Error applying MP3-style wallpaper", e)
        } finally {
            try { bitmap?.recycle() } catch (_: Exception) {}
        }
    }


    fun isNivutLauncherEnabled(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("nivut_launcher_enabled", false)
    }


    fun setKeyguardDisabled(disabled: Boolean): Boolean {
        if (deferIfSuspended("keyguard_disabled", disabled)) return true
        return try {
            dpm.setKeyguardDisabled(adminComponent, disabled)
            PrefsHelper.getMdmPrefs(context).edit().putBoolean("keyguard_disabled", disabled).apply()
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun isKeyguardDisabled(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("keyguard_disabled", false)
    }

    fun setAdjustVolumeBlocked(block: Boolean) =
        setRestriction(UserManager.DISALLOW_ADJUST_VOLUME, block)

    fun setAppsControlBlocked(block: Boolean) =
        setRestriction(UserManager.DISALLOW_APPS_CONTROL, block)

    // ─────────────────────────────────────────────
    // CONECTIVIDAD
    // ─────────────────────────────────────────────

    fun setBluetoothBlocked(block: Boolean) =
        setRestriction(UserManager.DISALLOW_BLUETOOTH, block)

    fun setBluetoothSharingBlocked(block: Boolean) =
        setRestriction(UserManager.DISALLOW_BLUETOOTH_SHARING, block)

    fun setExternalMediaBlocked(block: Boolean) =
        setRestriction(UserManager.DISALLOW_MOUNT_PHYSICAL_MEDIA, block)

    fun setTetheringBlocked(block: Boolean) =
        setRestriction(UserManager.DISALLOW_CONFIG_TETHERING, block)

    /**
     * BLOCK LANGUAGE CHANGE
     *
     * A direct answer to the owner's finding: **"if the user changes the language to an odd one
     * everything is evaded, because the screen reads differently"**. It applies to ALL of layer 3
     * that compares text: WhatsApp tabs, the Accessibility menu in Settings, the Settings
     * anti-evasion. Changing the language to one not in the lists silences them at once.
     *
     * `DISALLOW_CONFIG_LOCALE` is a real Android restriction (API 21+) that a Device Owner can
     * impose: the user cannot change the system language. It is one line and closes the door wide,
     * so it is by far the cheapest defense in the list.
     *
     * Two caveats:
     *
     *  - **It does not cover Android 13+ PER-APP language** (Settings → Apps → X → Language). Against
     *    that, what helps is not depending on text: WhatsApp Status/Channels blocks go by ACTIVITY
     *    name, and the Accessibility menu detection uses the resolved component and a title asked
     *    from the Settings app's own resources. The Settings anti-evasion still depends on text.
     *  - **It has a real usability cost:** if the device is delivered in the wrong language, the end
     *    user can no longer fix it. That is why it is a switch and not forced.
     */
    fun setLocaleChangeBlocked(block: Boolean) =
        setRestriction(UserManager.DISALLOW_CONFIG_LOCALE, block)

    fun isLocaleChangeBlocked(): Boolean =
        isRestrictionEnabled(UserManager.DISALLOW_CONFIG_LOCALE)

    // ─────────────────────────────────────────────
    // DECLARATIVE REGISTRY RESTRICTIONS
    //
    // See `mdm/PolicySpec.kt` for the reasoning. These three functions are ALL that is needed on
    // the PolicyManager side for any new restriction added to that list: there is no setter per
    // restriction.
    // ─────────────────────────────────────────────

    /**
     * Restrictions that Nivut believes it applied but the system does NOT have set.
     *
     * WHY THIS EXISTS: `isRestrictionEnabled` reads `SharedPreferences`: it returns **what Nivut
     * wanted to apply**, not what the device has. The equivalent that checks `dpm.getUserRestrictions(admin)`
     * returns **what the system really has set**.
     *
     * The difference matters because `addUserRestriction` can have no effect without failing: a
     * manufacturer that ignores it, a Binder that failed at the wrong moment, a restriction this
     * Android version does not know (it accepts and silently drops it), or Knox overriding the
     * policy. In all those cases the UI used to show the switch on over an unprotected device.
     *
     * Lesson: **compare and correct instead of ordering**.
     *
     * It only REPORTS, it does not correct: correcting is the job of `reapplyAllRestrictions`,
     * which already runs at boot and every 15 minutes. What was missing was **seeing it**.
     */
    fun divergentRestrictions(): List<String> {
        return try {
            val reales = dpm.getUserRestrictions(adminComponent)
            val candidatas = PolicySpec.EXTRA_RESTRICTIONS
                .filter { it.supportedHere }
                .map { it.restriction } + listOf(
                UserManager.DISALLOW_FACTORY_RESET,
                UserManager.DISALLOW_INSTALL_APPS,
                UserManager.DISALLOW_UNINSTALL_APPS,
                UserManager.DISALLOW_DEBUGGING_FEATURES,
                UserManager.DISALLOW_USER_SWITCH,
                UserManager.DISALLOW_SAFE_BOOT,
                UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES,
                UserManager.DISALLOW_CONFIG_WIFI,
                UserManager.DISALLOW_CONFIG_VPN,
                UserManager.DISALLOW_BLUETOOTH,
                UserManager.DISALLOW_CONFIG_TETHERING,
                UserManager.DISALLOW_CONFIG_LOCALE,
                UserManager.DISALLOW_APPS_CONTROL,
                UserManager.DISALLOW_MODIFY_ACCOUNTS
            ) + PROFILE_CREATION_RESTRICTIONS
            val tempInstallActive = TempInstallWindowManager.isActive(context)
            val openModeOrProgrammatic = isPlayStoreOpenNoImagesEffective() ||
                PrefsHelper.getMdmPrefs(context).getBoolean("install_blocked_programmatic", false) ||
                org.nivut.app.util.PlayStoreSurgicalManager.mustKeepPlayStoreOpen(context)
            val userSwitchBlocked = isUserSwitchBlocked()
            candidatas.distinct().filter { r ->
                if (tempInstallActive &&
                    (r == UserManager.DISALLOW_INSTALL_APPS || r == UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES)
                ) {
                    return@filter false
                }
                if (r == UserManager.DISALLOW_INSTALL_APPS && openModeOrProgrammatic) {
                    return@filter false
                }
                if (r == UserManager.DISALLOW_DEBUGGING_FEATURES && isTemporaryDebuggingUnlockActive()) {
                    return@filter false
                }
                val pedida = if (r in PROFILE_CREATION_RESTRICTIONS) userSwitchBlocked else isRestrictionEnabled(r)
                // Only the dangerous case matters: we asked for it and it is NOT set. The reverse (set without
                // being asked) may be policy from another source and is not a security hole.
                pedida && !reales.getBoolean(r, false)
            }
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }
    }

    /** Applies or removes a registry restriction. Respects suspension like the rest. */
    fun setExtraRestriction(spec: ExtraRestriction, block: Boolean): Boolean =
        setRestriction(spec.restriction, block)

    fun isExtraRestrictionEnabled(spec: ExtraRestriction): Boolean =
        isRestrictionEnabled(spec.restriction)

    /**
     * State of all registry restrictions, ready to report.
     *
     * Returns two fields per restriction: whether it is requested, and whether this device supports
     * it. The second matters because Android **accepts and silently drops** a restriction its
     * version does not know, which made the UI show the switch on where the rule did not apply.
     */
    fun extraRestrictionsStatus(): Map<String, Any> {
        val out = mutableMapOf<String, Any>()
        for (spec in PolicySpec.EXTRA_RESTRICTIONS) {
            out[spec.reportField] = isExtraRestrictionEnabled(spec)
            out["${spec.reportField}Supported"] = spec.supportedHere
        }
        return out
    }

    fun disablePrivateDns() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                // Read before writing. The Watchdog calls this every 60 s while the private-DNS restriction is
                // not set, and each call was a transaction with the DevicePolicyManager (which also logs the
                // event in statistics) and another with the Settings provider, to write the same "off". The
                // read comes from Settings' local cache (invalidated when the value changes), so normally it
                // costs no system call. `private_dns_mode` is app-readable (@Readable in AOSP). If the read
                // fails, it writes as before.
                val actual = try {
                    android.provider.Settings.Global.getString(context.contentResolver, "private_dns_mode")
                } catch (e: Exception) {
                    null
                }
                if (PolicyReconciler.dnsPrivadoYaApagado(actual)) return
                dpm.setGlobalSetting(adminComponent, "private_dns_mode", "off")
                android.util.Log.i("PolicyManager", "DNS Privado desactivado a nivel global (PRIVATE_DNS_MODE=off)")
            }
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "Could not turn off Private DNS: ${e.message}")
        }
    }

    fun setVpnConfigBlocked(block: Boolean): Boolean {
        if (deferIfSuspended(UserManager.DISALLOW_CONFIG_VPN, block)) return true
        return try {
            if (block) {
                // Force Nivut as the always-on VPN, with lockdown OFF on purpose. DO NOT change it to true
                // without rewriting NivutVpnService first; see below.
                //
                // History: lockdown=true was tried and reverted the SAME DAY after confirming on a real device
                // that it broke ALL general internet permanently, not only during VPN drops but all the time
                // while lockdown was active, even with the VPN service healthy.
                //
                // Technical reason: NivutVpnService is a split tunnel that ONLY adds routes for DNS (see the
                // addRoute calls in NivutVpnService.startVpn: the virtual DNS 10.0.0.1/fd00::1 and a handful
                // of well-known public resolvers). It never adds a general route (0.0.0.0/0), and
                // runFilterLoop drops any packet that is not UDP/port 53. With lockdown=true, Android requires
                // ALL app traffic to go through the VPN interface, but this VPN does not know what to do with
                // non-DNS traffic (browsing, WhatsApp, images...), so that traffic has no possible destination
                // and is lost.
                //
                // To make lockdown=true safe, NivutVpnService would have to be rewritten as a full tunnel that
                // forwards ALL TCP/UDP traffic (not only DNS); adding just the 0.0.0.0/0 route without real
                // forwarding behind it breaks everything again. It is a major architecture change with a real
                // battery/CPU cost, not something to enable without that work done and tested on a real device.
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        applyAlwaysOnVpnForCurrentMode()
                        disablePrivateDns()
                        android.util.Log.i("PolicyManager", "Always-on VPN activa sobre ${context.packageName}")
                    }
                } catch (e: Exception) {
                    android.util.Log.w("PolicyManager", "Could not configure Always-on VPN: ${e.message}")
                }
                PrefsHelper.getMdmPrefs(context).edit()
                    .remove(KEY_VPN_TEMP_UNLOCK_UNTIL)
                    .remove(KEY_VPN_TEMP_UNLOCK_UNTIL_ELAPSED)
                    .remove(KEY_VPN_TEMP_UNLOCK_BOOT_COUNT)
                    .remove(KEY_VPN_TEMP_UNLOCK_WAS_BLOCKED)
                    .apply()
                setRestriction(UserManager.DISALLOW_CONFIG_VPN, true)
                org.nivut.app.receiver.BootReceiver.ensureVpnRunning(context)
            } else {
                PrefsHelper.getMdmPrefs(context).edit()
                    .remove(KEY_VPN_TEMP_UNLOCK_UNTIL)
                    .remove(KEY_VPN_TEMP_UNLOCK_UNTIL_ELAPSED)
                    .remove(KEY_VPN_TEMP_UNLOCK_BOOT_COUNT)
                    .remove(KEY_VPN_TEMP_UNLOCK_WAS_BLOCKED)
                    .apply()
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        dpm.setAlwaysOnVpnPackage(adminComponent, null, false)
                        android.util.Log.i("PolicyManager", "Always-on VPN desactivada.")
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
                setRestriction(UserManager.DISALLOW_CONFIG_VPN, false)
            }
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    enum class VpnConfigureOutcome {
        STARTED_DIRECTLY,
        CONSENT_LAUNCHED,
        FAILED
    }

    private fun startNivutVpnService() {
        val startIntent = Intent(context, org.nivut.app.service.NivutVpnService::class.java)
        org.nivut.app.util.ManagedServiceStarter.start(context, startIntent)
    }

    private fun isVpnConfigCurrentlyRestricted(): Boolean {
        if (isRestrictionEnabled(UserManager.DISALLOW_CONFIG_VPN)) return true
        val byAdmin = try {
            dpm.getUserRestrictions(adminComponent).getBoolean(UserManager.DISALLOW_CONFIG_VPN, false)
        } catch (_: Exception) {
            false
        }
        if (byAdmin) return true
        return try {
            (context.getSystemService(Context.USER_SERVICE) as UserManager)
                .hasUserRestriction(UserManager.DISALLOW_CONFIG_VPN)
        } catch (_: Exception) {
            false
        }
    }

    private fun isTemporaryVpnUnlockActive(): Boolean {
        val prefs = PrefsHelper.getMdmPrefs(context)
        return isTempVpnUnlockActive(
            untilElapsed = prefs.getLong(KEY_VPN_TEMP_UNLOCK_UNTIL_ELAPSED, 0L),
            savedBootCount = prefs.getInt(KEY_VPN_TEMP_UNLOCK_BOOT_COUNT, -1),
            nowElapsed = android.os.SystemClock.elapsedRealtime(),
            currentBootCount = currentBootCount(),
            legacyUntilWall = prefs.getLong(KEY_VPN_TEMP_UNLOCK_UNTIL, 0L),
            nowWall = System.currentTimeMillis()
        )
    }

    /** Tells whether the temporary window to grant permissions through wireless ADB is still active. */
    fun isTemporaryDebuggingUnlockActive(): Boolean {
        val prefs = PrefsHelper.getMdmPrefs(context)
        return isTempVpnUnlockActive(
            untilElapsed = prefs.getLong(KEY_ADB_TEMP_UNLOCK_UNTIL_ELAPSED, 0L),
            savedBootCount = prefs.getInt(KEY_ADB_TEMP_UNLOCK_BOOT_COUNT, -1),
            nowElapsed = android.os.SystemClock.elapsedRealtime(),
            currentBootCount = currentBootCount(),
            legacyUntilWall = 0L,
            nowWall = 0L,
            maxWindowMs = ADB_TEMP_UNLOCK_WINDOW_MS
        )
    }

    /**
     * Temporarily lifts `DISALLOW_DEBUGGING_FEATURES` for 5 minutes (aligned with the timeout of
     * `AdbPairingNotificationService`) so devices enrolled by QR can grant privileged permissions
     * (`WRITE_SECURE_SETTINGS`, `ACTIVATE_VPN`) through wireless ADB without a PC.
     * `reapplyAllRestrictions` restores the block automatically when the time ends or on reboot.
     */
    fun beginTemporaryDebuggingUnlock(): Boolean {
        if (!dpm.isDeviceOwnerApp(context.packageName)) return false
        val prefs = PrefsHelper.getMdmPrefs(context)
        val wasBlocked = prefs.getBoolean(KEY_ADB_TEMP_UNLOCK_WAS_BLOCKED, false) ||
            isRestrictionEnabled(UserManager.DISALLOW_DEBUGGING_FEATURES) ||
            try {
                dpm.getUserRestrictions(adminComponent).getBoolean(UserManager.DISALLOW_DEBUGGING_FEATURES, false)
            } catch (_: Exception) {
                false
            }
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        prefs.edit()
            .putLong(KEY_ADB_TEMP_UNLOCK_UNTIL_ELAPSED, nowElapsed + ADB_TEMP_UNLOCK_WINDOW_MS)
            .putInt(KEY_ADB_TEMP_UNLOCK_BOOT_COUNT, currentBootCount())
            .putBoolean(KEY_ADB_TEMP_UNLOCK_WAS_BLOCKED, wasBlocked)
            .apply()
        return try {
            dpm.clearUserRestriction(adminComponent, UserManager.DISALLOW_DEBUGGING_FEATURES)
            true
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "Could not temporarily open DISALLOW_DEBUGGING_FEATURES: ${e.message}")
            false
        }
    }

    /** Restores `DISALLOW_DEBUGGING_FEATURES` if it was active before the wireless ADB window. */
    fun finishTemporaryDebuggingUnlock() {
        val prefs = PrefsHelper.getMdmPrefs(context)
        val shouldBlock = prefs.getBoolean(KEY_ADB_TEMP_UNLOCK_WAS_BLOCKED, false) ||
            isRestrictionEnabled(UserManager.DISALLOW_DEBUGGING_FEATURES)
        prefs.edit()
            .remove(KEY_ADB_TEMP_UNLOCK_UNTIL_ELAPSED)
            .remove(KEY_ADB_TEMP_UNLOCK_BOOT_COUNT)
            .remove(KEY_ADB_TEMP_UNLOCK_WAS_BLOCKED)
            .apply()
        if (shouldBlock && dpm.isDeviceOwnerApp(context.packageName)) {
            setRestriction(UserManager.DISALLOW_DEBUGGING_FEATURES, true)
        }
    }

    /** Re-applies the block when returning to the Dashboard if a temporary window was left pending with no active service. */
    fun restoreTemporaryDebuggingUnlockIfPending() {
        val prefs = PrefsHelper.getMdmPrefs(context)
        val hasPending = prefs.contains(KEY_ADB_TEMP_UNLOCK_UNTIL_ELAPSED) ||
            prefs.getBoolean(KEY_ADB_TEMP_UNLOCK_WAS_BLOCKED, false)
        if (hasPending) {
            finishTemporaryDebuggingUnlock()
        }
    }

    private fun tryPrepareVpnSilentlyAsDeviceOwner() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                dpm.isDeviceOwnerApp(context.packageName)
            ) {
                applyAlwaysOnVpnForCurrentMode()
                disablePrivateDns()
            }
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "Could not pre-authorize silent VPN: ${e.message}")
        }
    }

    /**
     * Configures and starts Nivut's VPN from the app even if `DISALLOW_CONFIG_VPN` is already active:
     *  1. If blocked, temporarily opens the restriction without deleting the saved preference.
     *  2. Tries to authorize silently through the Device Owner (`setAlwaysOnVpnPackage`).
     *  3. If the system still requires confirmation (`VpnService.prepare != null`), opens the dialog
     *     with a safety timeout and restores `DISALLOW_CONFIG_VPN` on return (`finishTemporaryVpnUnlock`
     *     or `restoreTemporaryVpnUnlockIfPending`).
     */
    fun configureAndStartVpn(
        activity: android.app.Activity?,
        requestCode: Int,
        lockAfterOnSuccess: Boolean = false
    ): VpnConfigureOutcome {
        val prefs = PrefsHelper.getMdmPrefs(context)
        val wasBlocked = isVpnConfigCurrentlyRestricted()
        val isDo = try { dpm.isDeviceOwnerApp(context.packageName) } catch (_: Exception) { false }
        return try {
            if (wasBlocked && isDo) {
                val nowElapsed = android.os.SystemClock.elapsedRealtime()
                prefs.edit()
                    .remove(KEY_VPN_TEMP_UNLOCK_UNTIL)
                    .putLong(KEY_VPN_TEMP_UNLOCK_UNTIL_ELAPSED, nowElapsed + VPN_TEMP_UNLOCK_WINDOW_MS)
                    .putInt(KEY_VPN_TEMP_UNLOCK_BOOT_COUNT, currentBootCount())
                    .putBoolean(KEY_VPN_TEMP_UNLOCK_WAS_BLOCKED, true)
                    .commit()
                try {
                    dpm.clearUserRestriction(adminComponent, UserManager.DISALLOW_CONFIG_VPN)
                } catch (e: Exception) {
                    android.util.Log.w("PolicyManager", "Could not temporarily open DISALLOW_CONFIG_VPN: ${e.message}")
                }
            }

            if (isDo) {
                tryPrepareVpnSilentlyAsDeviceOwner()
            }

            val prepareIntent = VpnService.prepare(context)
            if (prepareIntent == null) {
                startNivutVpnService()
                finishTemporaryVpnUnlock(
                    granted = true,
                    lockAfterOnSuccess = wasBlocked || lockAfterOnSuccess
                )
                VpnConfigureOutcome.STARTED_DIRECTLY
            } else if (activity != null) {
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                    { restoreTemporaryVpnUnlockIfPending() },
                    VPN_TEMP_UNLOCK_WINDOW_MS
                )
                org.nivut.app.ui.dashboard.DashboardActivity.isLaunchingInternalFlow = true
                activity.startActivityForResult(prepareIntent, requestCode)
                VpnConfigureOutcome.CONSENT_LAUNCHED
            } else {
                restoreTemporaryVpnUnlockIfPending()
                VpnConfigureOutcome.FAILED
            }
        } catch (e: Exception) {
            org.nivut.app.ui.dashboard.DashboardActivity.isLaunchingInternalFlow = false
            restoreTemporaryVpnUnlockIfPending()
            e.printStackTrace()
            VpnConfigureOutcome.FAILED
        }
    }

    fun finishTemporaryVpnUnlock(granted: Boolean, lockAfterOnSuccess: Boolean = true) {
        val prefs = PrefsHelper.getMdmPrefs(context)
        val wasBlocked = prefs.getBoolean(KEY_VPN_TEMP_UNLOCK_WAS_BLOCKED, false) ||
            isRestrictionEnabled(UserManager.DISALLOW_CONFIG_VPN)
        prefs.edit()
            .remove(KEY_VPN_TEMP_UNLOCK_UNTIL)
            .remove(KEY_VPN_TEMP_UNLOCK_UNTIL_ELAPSED)
            .remove(KEY_VPN_TEMP_UNLOCK_BOOT_COUNT)
            .remove(KEY_VPN_TEMP_UNLOCK_WAS_BLOCKED)
            .commit()

        if (granted) {
            try {
                startNivutVpnService()
            } catch (e: Exception) {
                android.util.Log.w("PolicyManager", "Error iniciando NivutVpnService: ${e.message}")
            }
            if (wasBlocked || lockAfterOnSuccess) {
                setVpnConfigBlocked(true)
            }
        } else if (wasBlocked && !isNivutSuspended()) {
            setRestriction(UserManager.DISALLOW_CONFIG_VPN, true)
            tryPrepareVpnSilentlyAsDeviceOwner()
        }
    }

    fun restoreTemporaryVpnUnlockIfPending() {
        val prefs = PrefsHelper.getMdmPrefs(context)
        val hasPending = prefs.contains(KEY_VPN_TEMP_UNLOCK_UNTIL_ELAPSED) ||
            prefs.contains(KEY_VPN_TEMP_UNLOCK_UNTIL) ||
            prefs.getBoolean(KEY_VPN_TEMP_UNLOCK_WAS_BLOCKED, false)
        if (!hasPending) return
        val shouldBlock = prefs.getBoolean(KEY_VPN_TEMP_UNLOCK_WAS_BLOCKED, false) ||
            isRestrictionEnabled(UserManager.DISALLOW_CONFIG_VPN)
        prefs.edit()
            .remove(KEY_VPN_TEMP_UNLOCK_UNTIL)
            .remove(KEY_VPN_TEMP_UNLOCK_UNTIL_ELAPSED)
            .remove(KEY_VPN_TEMP_UNLOCK_BOOT_COUNT)
            .remove(KEY_VPN_TEMP_UNLOCK_WAS_BLOCKED)
            .commit()
        if (shouldBlock && !isNivutSuspended()) {
            setRestriction(UserManager.DISALLOW_CONFIG_VPN, true)
            tryPrepareVpnSilentlyAsDeviceOwner()
        }
    }

    fun setAdBlockingEnabled(enabled: Boolean): Boolean {
        return try {
            PrefsHelper.getMdmPrefs(context).edit().putBoolean("global_ad_blocking", enabled).apply()
            
            if (enabled) {
                disablePrivateDns()

                // Start the VPN so it filters ad DNS queries
                try {
                    if (VpnService.prepare(context) != null) {
                        tryPrepareVpnSilentlyAsDeviceOwner()
                    }
                    val prepareIntent = VpnService.prepare(context)
                    if (prepareIntent == null) {
                        startNivutVpnService()
                        
                        // If "Block VPN settings" is already active, make sure Always-On is forced
                        if (isRestrictionEnabled(UserManager.DISALLOW_CONFIG_VPN)) {
                            setVpnConfigBlocked(true)
                        }
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            } else {
                // If no active policy needs the VPN, turn it off completely to save battery
                if (!org.nivut.app.receiver.BootReceiver.shouldVpnBeRunning(context)) {
                    try {
                        context.stopService(Intent(context, org.nivut.app.service.NivutVpnService::class.java))
                    } catch (_: Exception) {}
                }
            }
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun isAdBlockingEnabled(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("global_ad_blocking", false)
    }

    fun setGifsBlocked(enabled: Boolean): Boolean {
        return try {
            PrefsHelper.getMdmPrefs(context).edit().putBoolean("block_gifs", enabled).apply()
            
            if (enabled) {
                // Start the VPN to filter Tenor/GIFs
                try {
                    if (VpnService.prepare(context) != null) {
                        tryPrepareVpnSilentlyAsDeviceOwner()
                    }
                    val prepareIntent = VpnService.prepare(context)
                    if (prepareIntent == null) {
                        startNivutVpnService()
                        
                        // If "Block VPN settings" is already active, make sure Always-On is forced
                        if (isRestrictionEnabled(UserManager.DISALLOW_CONFIG_VPN)) {
                            setVpnConfigBlocked(true)
                        }
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            } else {
                // If no active policy needs the VPN, turn it off completely to save battery
                if (!org.nivut.app.receiver.BootReceiver.shouldVpnBeRunning(context)) {
                    try {
                        context.stopService(Intent(context, org.nivut.app.service.NivutVpnService::class.java))
                    } catch (_: Exception) {}
                }
            }
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun isGifsBlocked(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("block_gifs", false)
    }

    fun setInternetBlocked(block: Boolean): Boolean {
        if (deferIfSuspended("internet_blocked", block)) return true
        return try {
            if (block) {
                // Set a nonexistent local proxy (127.0.0.1:9999) to force every network connection to fail (WiFi and data)
                val proxyInfo = android.net.ProxyInfo.buildDirectProxy("127.0.0.1", 9999)
                dpm.setRecommendedGlobalProxy(adminComponent, proxyInfo)
            } else if (!org.nivut.app.util.BootGate.isActive(context)) {
                dpm.setRecommendedGlobalProxy(adminComponent, null)
            }
            PrefsHelper.getMdmPrefs(context).edit().putBoolean("internet_blocked", block).apply()
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun isInternetBlocked(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("internet_blocked", false)
    }

    /**
     * Same as [setInternetBlocked] but WITHOUT writing the `internet_blocked` preference.
     *
     * Used by Protected Boot (`util/BootGate.kt`), which closes the network for a few seconds while
     * the filtering VPN finishes starting. The difference matters: the preference represents the
     * administrator's INTENT ("this device must have no internet"), and `reapplyAllRestrictions`
     * uses it to rebuild state. If protected boot wrote it, a device whose preventive block never
     * got cleared would stay marked "no internet on purpose" forever.
     *
     * For the same reason, BootGate does not call this if `isInternetBlocked` is already true:
     * there is nothing to add, and nothing to touch on release.
     */
    fun setNetworkGateBlocked(block: Boolean): Boolean {
        return try {
            if (block) {
                val proxyInfo = android.net.ProxyInfo.buildDirectProxy("127.0.0.1", 9999)
                dpm.setRecommendedGlobalProxy(adminComponent, proxyInfo)
            } else {
                dpm.setRecommendedGlobalProxy(adminComponent, null)
            }
            true
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "setNetworkGateBlocked($block) failed: ${e.message}")
            false
        }
    }

    fun setWhatsAppBlockStatus(enabled: Boolean) {
        PrefsHelper.getMdmPrefs(context).edit().putBoolean("whatsapp_block_status", enabled).apply()
    }

    fun isWhatsAppBlockStatusEnabled(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("whatsapp_block_status", false)
    }

    fun setWhatsAppBlockChannels(enabled: Boolean) {
        PrefsHelper.getMdmPrefs(context).edit().putBoolean("whatsapp_block_channels", enabled).apply()
    }

    fun isWhatsAppBlockChannelsEnabled(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("whatsapp_block_channels", false)
    }

    /**
     * Bloqueo de medios de WhatsApp por red (DNS): corta `mmg.whatsapp.net`. A diferencia de
     * Estados/Canales (accesibilidad), cambia las reglas DNS, así que recarga el trie del filtro
     * para que el cambio tome efecto al instante (modo whitelist y blacklist).
     */
    fun setWhatsAppBlockMedia(enabled: Boolean): Boolean {
        WhatsAppMediaPolicy.setEnabled(context, enabled)
        return try {
            WhitelistManager(context).reload()
            true
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "setWhatsAppBlockMedia: reload failed: ${e.message}")
            true
        }
    }

    fun isWhatsAppBlockMediaEnabled(): Boolean = WhatsAppMediaPolicy.isEnabled(context)

    // ─────────────────────────────────────────────
    // GOOGLE ACCOUNT SETTINGS (history and activity)
    //
    // See the header comment of `mdm/GoogleAccountWebPolicy.kt` for the full reasoning, the exact
    // path the owner found and the real limits.
    //
    // ON BY DEFAULT, and that is a decision, not an oversight. The other content switches come off
    // because each costs convenience and the administrator chooses how much to pay. This one is
    // different for two reasons:
    //
    //   1. What it opens is not a device feature anyone may want: it is the user's own video and
    //      search history, served inside Settings. On a kosher device it has no legitimate use.
    //   2. A device that updates and is not reconfigured would be left with the hole open. Switches
    //      that are off by default only protect whoever remembers to turn them on.
    //
    // The cost of having it on is low and bounded: the administrator cannot open "Manage your Google
    // account" FROM THE DEVICE ITSELF. From a PC it still works.
    // ─────────────────────────────────────────────

    /** On by default. See the block above for the reason. */
    fun isGoogleAccountWebBlocked(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean("block_google_account_web", true)

    fun setGoogleAccountWebBlocked(enabled: Boolean): Boolean {
        if (deferIfSuspended("block_google_account_web", enabled)) return true
        PrefsHelper.getMdmPrefs(context).edit()
            .putBoolean("block_google_account_web", enabled)
            .apply()
        if (enabled) {
            // The half that really closes it is DNS, and without a tunnel there is no filter.
            try {
                org.nivut.app.receiver.BootReceiver.ensureVpnRunning(context)
            } catch (e: Exception) {
                android.util.Log.w("PolicyManager", "ensureVpnRunning failed: ${e.message}")
            }
        }
        return true
    }

    /**
     * Block of the contact photo and illustration picker (Google Illustrations, Google Photos and
     * profile avatars). On by default: what it opens (an open catalog of illustrations and photos)
     * has no justification on a kosher device.
     */
    fun isContactPhotoPickerBlocked(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean("block_contact_photo_picker", true)

    fun setContactPhotoPickerBlocked(enabled: Boolean): Boolean {
        if (deferIfSuspended("block_contact_photo_picker", enabled)) return true
        PrefsHelper.getMdmPrefs(context).edit()
            .putBoolean("block_contact_photo_picker", enabled)
            .apply()
        return true
    }

    /**
     * Gemini block in Google Messages (layer 3). Always on by default. Closes the Gemini
     * conversational bot over RCS without affecting real chats.
     */
    fun isGeminiMessagesBlocked(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean("block_gemini_messages", true)

    fun setGeminiMessagesBlocked(enabled: Boolean): Boolean {
        if (deferIfSuspended("block_gemini_messages", enabled)) return true
        PrefsHelper.getMdmPrefs(context).edit()
            .putBoolean("block_gemini_messages", enabled)
            .apply()
        return true
    }

    /**
     * Google account block mode: "normal" (default) or "strict".
     *
     * READ BEFORE CHANGING THE DEFAULT. The first version of this switch bounced the whole "Manage
     * your Google account" screen, and the owner reported hours later that **they could no longer
     * enter any account setting**. The reason is explained in `GoogleAccountWebPolicy`: the Play
     * services module is a SINGLE Activity for the whole account, so bouncing by class is all or
     * nothing.
     *
     * In "normal" the cut is made by layer 2, which does distinguish: history comes from
     * `myactivity.google.com` and account management from `myaccount.google.com`. "strict" adds the
     * screen bounce and the `myaccount` block.
     *
     * **Default "normal": it closes what was reported and leaves the device manageable.**
     */
    fun getGoogleAccountBlockMode(): String =
        PrefsHelper.getMdmPrefs(context).getString(
            GoogleAccountWebPolicy.KEY_MODE, GoogleAccountWebPolicy.MODE_NORMAL
        ) ?: GoogleAccountWebPolicy.MODE_NORMAL

    fun isGoogleAccountBlockStrict(): Boolean =
        GoogleAccountWebPolicy.isStrict(getGoogleAccountBlockMode())

    fun setGoogleAccountBlockStrict(strict: Boolean): Boolean {
        val mode = if (strict) GoogleAccountWebPolicy.MODE_STRICT else GoogleAccountWebPolicy.MODE_NORMAL
        if (isNivutSuspended()) {
            PrefsHelper.getMdmPrefs(context).edit().putString(GoogleAccountWebPolicy.KEY_MODE, mode).apply()
            android.util.Log.i("PolicyManager", "Nivut suspended: Google account mode saved but not applied")
            return true
        }
        PrefsHelper.getMdmPrefs(context).edit().putString(GoogleAccountWebPolicy.KEY_MODE, mode).apply()
        if (strict) {
            try {
                org.nivut.app.receiver.BootReceiver.ensureVpnRunning(context)
            } catch (e: Exception) {
                android.util.Log.w("PolicyManager", "ensureVpnRunning failed: ${e.message}")
            }
        }
        return true
    }

    // ─────────────────────────────────────────────
    // CAPTIVE PORTAL (see mdm/CaptivePortalPolicy.kt)
    //
    // FIRST, BECAUSE IT CHANGES WHAT CAN BE EXPECTED: the "Sign in to the network" window calls
    // `bindProcessToNetwork` and bypasses the VPN BY ANDROID'S DESIGN. Layer 2 does not see a
    // single query from that window, so no domain list can protect it. This is layer 3 and nothing else.
    // ─────────────────────────────────────────────

    /** On by default: it costs nothing when there is no captive portal. */
    fun isCaptivePortalGuardEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(CaptivePortalPolicy.KEY_ENABLED, true)

    fun setCaptivePortalGuard(enabled: Boolean): Boolean {
        if (deferIfSuspended(CaptivePortalPolicy.KEY_ENABLED, enabled)) return true
        PrefsHelper.getMdmPrefs(context).edit()
            .putBoolean(CaptivePortalPolicy.KEY_ENABLED, enabled).apply()
        return true
    }

    // ─────────────────────────────────────────────────────────────────────────
    // WHITELIST MODE: see mdm/WhitelistManager.kt
    // ─────────────────────────────────────────────────────────────────────────
    //
    // These methods are a thin facade over WhitelistManager so the rest of the project (presets,
    // the device screen) keeps talking to PolicyManager like with any other policy, without knowing
    // a new object. The logic lives in WhitelistManager; only the suspension rule is added here,
    // which cuts across all policies.

    fun whitelist(): WhitelistManager = WhitelistManager(context)

    fun isWhitelistModeEnabled(): Boolean = whitelist().isEnabled()

    fun isWhitelistSimulation(): Boolean = whitelist().isSimulation()

    fun isWhitelistSharedCdnAllowed(): Boolean = whitelist().isSharedCdnAllowed()

    /**
     * Turning the mode on while Nivut is suspended stores the intent without applying it, like any
     * other policy: during suspension the device must really be free. Turning it off is always
     * applied: removing a filter can never break the "no restrictions" promise.
     */
    fun setWhitelistModeEnabled(enabled: Boolean): Boolean {
        if (deferIfSuspended(WhitelistManager.KEY_ENABLED, enabled)) return true
        whitelist().setEnabled(enabled)
        if (enabled) {
            try {
                org.nivut.app.receiver.BootReceiver.ensureVpnRunning(context)
            } catch (e: Exception) {
                android.util.Log.w("PolicyManager", "ensureVpnRunning failed after turning on whitelist: ${e.message}")
            }
        }
        return true
    }

    fun setWhitelistSimulation(simulation: Boolean): Boolean {
        whitelist().setSimulation(simulation)
        return true
    }

    fun setWhitelistSharedCdnAllowed(allowed: Boolean): Boolean {
        whitelist().setSharedCdnAllowed(allowed)
        return true
    }

    /**
     * Image covering INSIDE the portal window. On by default.
     *
     * Kept apart from the guard on purpose: the failure mode of this particular word (covering too
     * much) leaves the user unable to sign in to the network, which can happen in another country,
     * without mobile data and with nobody around. With its own switch the administrator turns off
     * only this in one command, and the rest of the guard (close on validate, inactivity cap,
     * counters) keeps working. Turning off the whole guard used to be the only way out, and it
     * leaves the window completely free.
     */
    fun isCaptivePortalCoverImagesEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(CaptivePortalPolicy.KEY_COVER_IMAGES, true)

    fun setCaptivePortalCoverImages(enabled: Boolean): Boolean {
        if (deferIfSuspended(CaptivePortalPolicy.KEY_COVER_IMAGES, enabled)) return true
        PrefsHelper.getMdmPrefs(context).edit()
            .putBoolean(CaptivePortalPolicy.KEY_COVER_IMAGES, enabled).apply()
        return true
    }

    // ── EMBEDDED BROWSER DETECTOR ──
    //
    // Two separate switches, and the separation is the protection: turning the detector on is NOT
    // enough for it to start blocking. See EmbeddedBrowserDetector.

    fun setEmbeddedBrowserFinder(enabled: Boolean): Boolean {
        if (deferIfSuspended(EmbeddedBrowserDetector.KEY_ENABLED, enabled)) return true
        PrefsHelper.getMdmPrefs(context).edit()
            .putBoolean(EmbeddedBrowserDetector.KEY_ENABLED, enabled).apply()
        return true
    }

    /**
     * Turning off the simulation is what makes the detector really BLOCK.
     *
     * Do not turn it off until the audit has been reviewed for a few days: it is a structural
     * detector over an open universe of apps, and a false positive breaks an app without anyone
     * knowing why.
     */
    fun setEmbeddedBrowserSimulation(enabled: Boolean): Boolean {
        if (deferIfSuspended(EmbeddedBrowserDetector.KEY_SIMULATION, enabled)) return true
        PrefsHelper.getMdmPrefs(context).edit()
            .putBoolean(EmbeddedBrowserDetector.KEY_SIMULATION, enabled).apply()
        return true
    }

    fun isEmbeddedBrowserFinderEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(EmbeddedBrowserDetector.KEY_ENABLED, false)

    fun isEmbeddedBrowserSimulation(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(EmbeddedBrowserDetector.KEY_SIMULATION, true)

    fun getEmbeddedBrowserMode(): String =
        EmbeddedBrowserDetector.normalizeGlobalMode(
            PrefsHelper.getMdmPrefs(context).getString(
                EmbeddedBrowserDetector.KEY_MODE,
                EmbeddedBrowserDetector.MODE_STANDARD
            )
        )

    fun setEmbeddedBrowserMode(mode: String): Boolean {
        val normalized = EmbeddedBrowserDetector.normalizeGlobalModeOrNull(mode) ?: return false
        PrefsHelper.getMdmPrefs(context).edit()
            .putString(EmbeddedBrowserDetector.KEY_MODE, normalized).apply()
        if (isNivutSuspended()) {
            android.util.Log.i("PolicyManager", "Nivut suspended: WebView/IAB mode saved but not applied")
        }
        return true
    }

    fun getAppWebViewMode(packageName: String): String =
        WebViewBlockManager.getAppMode(context, packageName)

    fun setAppWebViewMode(packageName: String, mode: String): Boolean {
        val normalized = EmbeddedBrowserDetector.normalizeAppModeOrNull(mode) ?: return false
        val ok = WebViewBlockManager.setAppMode(context, packageName, normalized)
        if (ok && normalized == EmbeddedBrowserDetector.APP_MODE_ALLOW) {
            // If the admin explicitly marks "Allow WebViews" on this app, the legacy hard block is also
            // lifted if active (respecting the manual mark of Waze).
            val prefs = PrefsHelper.getMdmPrefs(context)
            if (packageName in WebViewBlockManager.DEFAULT_PROFILE_BLOCKED_PACKAGES) {
                prefs.edit().putBoolean(KEY_WEBVIEW_MANUAL_UNBLOCK_PREFIX + packageName, true).apply()
            }
            if (WebViewBlockManager.isBlocked(context, packageName)) {
                WebViewBlockManager.setBlocked(context, packageName, false)
            }
            PlayStoreManager.releaseWebViewOwnership(context, setOf(packageName))
            WhitelistManager.releaseNowebOwnership(context, setOf(packageName))
        }
        return ok
    }

    fun setSettingsEvasionEnabled(enabled: Boolean): Boolean {
        if (deferIfSuspended("settings_evasion_enabled", enabled)) return true
        PrefsHelper.getMdmPrefs(context).edit().putBoolean("settings_evasion_enabled", enabled).apply()
        return true
    }

    fun isSettingsEvasionEnabled(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("settings_evasion_enabled", false)
    }

    /** How many times the portal window was opened. Visibility, not blocking. */
    fun getCaptivePortalOpens(): Int =
        PrefsHelper.getMdmPrefs(context).getInt("captive_portal_opens", 0)

    /**
     * How many times the guard CLOSED the window on its own, and why the last time.
     *
     * It is the number to look at when someone reports "the wifi disconnects": if it rises, the
     * guard is cutting real logins.
     */
    fun getCaptivePortalForcedCloses(): Int =
        PrefsHelper.getMdmPrefs(context).getInt("captive_portal_forced_closes", 0)

    fun getCaptivePortalLastCloseReason(): String =
        PrefsHelper.getMdmPrefs(context).getString("captive_portal_last_close_reason", "") ?: ""

    /** Total time it was open, in milliseconds. */
    fun getCaptivePortalTotalMs(): Long =
        PrefsHelper.getMdmPrefs(context).getLong("captive_portal_total_ms", 0L)

    fun getCaptivePortalLastOpenAt(): Long =
        PrefsHelper.getMdmPrefs(context).getLong("captive_portal_last_open_at", 0L)

    /**
     * Classes the service saw in photo-picker packages and did not classify. It is the data used to
     * calibrate the bounce on a device where it does not fire.
     */
    fun getPhotoPickerSeenClasses(): String =
        PrefsHelper.getMdmPrefs(context).getString("photo_picker_seen", "") ?: ""

    /**
     * Play services window classes that the Accessibility service saw and could NOT classify. It is
     * the data used to calibrate the bounce on a device where it does not fire, instead of guessing.
     */
    /**
     * The unified layer 3 log: what it closed, when and why.
     *
     * Before it, "this app keeps closing" could not be answered from the admin screen: each of the
     * accessibility service's bounces wrote to `logcat` in its own format and some published their
     * own diagnostic, always limited to their function. See `mdm/Layer3Audit.kt`.
     */
    fun getLayer3Audit(): String = Layer3Audit.crudo(context)

    fun clearLayer3Audit() = Layer3Audit.limpiarTodo(context)

    fun getGoogleAccountWebSeenClasses(): String =
        PrefsHelper.getMdmPrefs(context).getString("google_account_web_seen", "") ?: ""

    // ─────────────────────────────────────────────
    // PER-APP INTERNET BLOCK
    // ─────────────────────────────────────────────

    fun setPerAppInternetBlocked(packageName: String, blocked: Boolean): Boolean {
        if (blocked && !PerAppInternetBlockPolicy.isSupported(packageName)) {
            android.util.Log.w(
                "PolicyManager",
                "setPerAppInternetBlocked ignored: unsupported package ($packageName)"
            )
            return false
        }
        val prefs = PrefsHelper.getMdmPrefs(context)
        val rawSet = prefs.getStringSet("per_app_internet_blocked", emptySet()) ?: emptySet()
        val currentSet = PerAppInternetBlockPolicy.filterSupported(rawSet).toMutableSet()
        if (blocked) {
            currentSet.add(packageName)
        } else {
            currentSet.remove(packageName)
        }
        prefs.edit().putStringSet("per_app_internet_blocked", currentSet).apply()

        org.nivut.app.service.NivutVpnService.invalidatePerAppInternetCache()
        syncMeteredDataDisabledPackages()

        if (blocked) {
            try {
                org.nivut.app.receiver.BootReceiver.ensureVpnRunning(context)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        return true
    }

    fun isPerAppInternetBlocked(packageName: String): Boolean {
        return PerAppInternetBlockPolicy.isSupported(packageName) &&
            getPerAppInternetBlockedPackages().contains(packageName)
    }

    fun getPerAppInternetBlockedPackages(): Set<String> {
        val prefs = PrefsHelper.getMdmPrefs(context)
        val rawSet = prefs.getStringSet("per_app_internet_blocked", emptySet()) ?: emptySet()
        return PerAppInternetBlockPolicy.filterSupported(rawSet)
    }

    /**
     * Reinforces the per-app internet block on Android 9+ (API 28+) by cutting metered mobile data
     * at system level (`NetworkPolicyManager` through the DPM). Compares against the real state
     * before writing and only includes supported installed packages.
     */
    fun syncMeteredDataDisabledPackages() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        if (isNivutSuspended()) return
        try {
            val desiredInstalled = getPerAppInternetBlockedPackages().filterTo(LinkedHashSet()) { pkg ->
                try {
                    context.packageManager.getApplicationInfo(pkg, 0)
                    true
                } catch (_: Exception) {
                    false
                }
            }
            val current = try {
                dpm.getMeteredDataDisabledPackages(adminComponent).toSet()
            } catch (_: Exception) {
                null
            }
            if (current == null || current != desiredInstalled) {
                val rejected = dpm.setMeteredDataDisabledPackages(
                    adminComponent,
                    desiredInstalled.toList()
                )
                if (rejected.isNotEmpty()) {
                    android.util.Log.w(
                        "PolicyManager",
                        "setMeteredDataDisabledPackages rejected packages: $rejected"
                    )
                }
            }
        } catch (e: Exception) {
            android.util.Log.w(
                "PolicyManager",
                "Could not sync blocked metered data: ${e.message}"
            )
        }
    }

    // ─────────────────────────────────────────────
    // SISTEMA DE PERFILES GUARDADOS (PRESETS) Y RESPALDOS HMAC
    // ─────────────────────────────────────────────

    /**
     * @param includeDeviceState  If `true`, the profile also carries the device STATE: suspended
     *   apps, hidden apps and custom DNS rules. Off by default: the usual `.nivut` file keeps coming
     *   out exactly as before; device state (app lists) is included only when explicitly requested.
     */
    fun exportPolicyPresetJson(
        presetName: String = org.nivut.app.util.AppText.get(org.nivut.app.R.string.preset_default_name),
        includeDeviceState: Boolean = false
    ): String {
        val dataObj = org.json.JSONObject()

        val restrictionsObj = org.json.JSONObject()
        val allRestrictions = listOf(
            UserManager.DISALLOW_FACTORY_RESET,
            UserManager.DISALLOW_INSTALL_APPS,
            UserManager.DISALLOW_UNINSTALL_APPS,
            UserManager.DISALLOW_DEBUGGING_FEATURES,
            UserManager.DISALLOW_USER_SWITCH,
            UserManager.DISALLOW_MODIFY_ACCOUNTS,
            UserManager.DISALLOW_SAFE_BOOT,
            UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES,
            UserManager.DISALLOW_CONFIG_WIFI,
            UserManager.DISALLOW_NETWORK_RESET,
            UserManager.DISALLOW_CONFIG_VPN,
            UserManager.DISALLOW_ADJUST_VOLUME,
            UserManager.DISALLOW_APPS_CONTROL,
            UserManager.DISALLOW_BLUETOOTH_SHARING,
            UserManager.DISALLOW_MOUNT_PHYSICAL_MEDIA,
            UserManager.DISALLOW_CONFIG_TETHERING,
            // These were missing from the profile although the app handles them. A profile that does not
            // include them neither turns them off NOR on when applied: the device is left half configured
            // and it looks like "the preset did not work".
            UserManager.DISALLOW_BLUETOOTH,
            UserManager.DISALLOW_CONFIG_LOCALE,
            UserManager.DISALLOW_CONFIG_MOBILE_NETWORKS,
            UserManager.DISALLOW_CONFIG_DATE_TIME
        )
        for (r in allRestrictions) {
            // DISALLOW_INSTALL_APPS is exported from the switch, which is the source of truth (see
            // importPolicyPresetJson): in "programmatic" mode the `no_install_apps` preference stays false
            // even if installation is blocked, and the exported profile UNBLOCKED installation on the
            // destination device.
            restrictionsObj.put(
                r,
                if (r == UserManager.DISALLOW_INSTALL_APPS) isInstallAppsBlocked() else isRestrictionEnabled(r)
            )
        }
        // The declarative registry ones are added with their real UserManager key, like the rest: the
        // import walks the object's keys, so no special case is needed on the other side. See
        // mdm/PolicySpec.kt.
        for (spec in PolicySpec.EXTRA_RESTRICTIONS) {
            restrictionsObj.put(spec.restriction, isExtraRestrictionEnabled(spec))
        }
        dataObj.put("restrictions", restrictionsObj)
        dataObj.put("cameraDisabled", isCameraDisabled())
        dataObj.put("screenCaptureBlocked", isScreenCaptureBlocked())
        dataObj.put("statusBarDisabled", isStatusBarDisabled())
        dataObj.put("keyguardDisabled", isKeyguardDisabled())
        dataObj.put("internetBlocked", isInternetBlocked())
        dataObj.put("adBlockingEnabled", isAdBlockingEnabled())
        dataObj.put("gifsBlocked", isGifsBlocked())
        dataObj.put("whatsappBlockStatus", isWhatsAppBlockStatusEnabled())
        dataObj.put("whatsappBlockChannels", isWhatsAppBlockChannelsEnabled())
        // Same key name here and in the importer below. A key the app does not know is silently
        // accepted and does nothing (the `no_apps_control` bug).
        dataObj.put("googleAccountWebBlocked", isGoogleAccountWebBlocked())
        dataObj.put("contactPhotoPickerBlocked", isContactPhotoPickerBlocked())
        dataObj.put("geminiMessagesBlocked", isGeminiMessagesBlocked())
        dataObj.put("captivePortalGuard", isCaptivePortalGuardEnabled())
        // This key used to travel in the profile and nobody read it: neither this exporter wrote it nor
        // `importPolicyPresetJson` read it, so a profile saying "cover captive-portal images: no" applied
        // successfully and the covering stayed. Exactly the shape of the `no_apps_control` and
        // `DISALLOW_CONFIG_DATE_TIME` bugs: a key the other side does not know is accepted silently and
        // does nothing. `tools/check_profile_sync.py` compares the three lists so it cannot recur.
        dataObj.put("captivePortalCoverImages", isCaptivePortalCoverImagesEnabled())
        // The three whitelist ones were not there either. The third time the profile lagged behind new
        // protections: the symmetry check exists so it is the last.
        dataObj.put("whitelistEnabled", isWhitelistModeEnabled())
        dataObj.put("whitelistSimulation", isWhitelistSimulation())
        dataObj.put("whitelistSharedCdn", isWhitelistSharedCdnAllowed())
        // The mode goes as a boolean so it is handled as one more switch.
        dataObj.put("googleAccountBlockStrict", isGoogleAccountBlockStrict())
        dataObj.put("nivutLauncherEnabled", isNivutLauncherEnabled())
        // Switches that exist in the app but that the profile did not save. Without this, "export the
        // profile of a well-configured device and apply it to another" left out exactly the newest
        // protections.
        dataObj.put("hideSuspendedApps", isHideSuspendedApps())
        dataObj.put("settingsEvasionEnabled", isSettingsEvasionEnabled())
        dataObj.put("browsersSuspended", areBrowsersSuspended())
        dataObj.put("systemWebViewSuspended", isSystemWebViewSuspended())
        dataObj.put("accessibilityProtection", isAccessibilityProtectionEnabled())
        dataObj.put("accBounceSettings", isAccBounceSettingsEnabled())
        dataObj.put("accNag", isAccNagEnabled())
        dataObj.put("accSuspendAll", isAccSuspendAllEnabled())
        dataObj.put("bootGateEnabled", isBootGateEnabled())
        dataObj.put("bootGateWaitAccessibility", isBootGateWaitAccessibilityEnabled())
        dataObj.put("persistentNotificationsEnabled", isPersistentNotificationsEnabled())
        dataObj.put("kioskLockTask", isKioskLockTaskEnabled())
        dataObj.put("nokiaKeypadMode", isNokiaKeypadMode())
        dataObj.put("nokiaTouchEnabled", isNokiaTouchEnabled())
        dataObj.put("playStoreAppBlocked", isPlayStoreAppBlocked())
        dataObj.put("playStoreAccessibilityBlocked", isPlayStoreAccessibilityBlocked())
        dataObj.put("playStoreOpenNoImages", isPlayStoreOpenNoImagesEnabled())
        dataObj.put("blockPopularRestricted", isBlockPopularRestrictedEnabled())
        dataObj.put("iabFinderEnabled", isEmbeddedBrowserFinderEnabled())
        dataObj.put("iabFinderSimulation", isEmbeddedBrowserSimulation())
        dataObj.put("iabFinderMode", getEmbeddedBrowserMode())
        // Play store mode (closed/kosher/work/lite). Text, not boolean: there are four modes. Extra
        // packages and the catalog do NOT travel in the profile (the catalog lives in local preferences;
        // extras are per device).
        dataObj.put("playStoreMode", PlayStoreManager.mode(context))

        val perAppNetArr = org.json.JSONArray()
        getPerAppInternetBlockedPackages().forEach { perAppNetArr.put(it) }
        dataObj.put("perAppInternetBlocked", perAppNetArr)

        if (includeDeviceState) {
            addDeviceStateToPreset(dataObj)
        }

        val rootObj = org.json.JSONObject()
        rootObj.put("presetName", presetName)
        rootObj.put("createdAt", System.currentTimeMillis())
        rootObj.put("version", 1)
        rootObj.put("data", dataObj)
        
        val dataString = canonicalizeJson(dataObj)
        val signature = computeHmacSha256(dataString)
        rootObj.put("signature", signature)

        return rootObj.toString(2)
    }

    /**
     * Adds the device STATE to the profile: which apps were left suspended, which hidden, and which
     * DNS rules the administrator set by hand.
     *
     * The profile used to not save suspended/hidden apps, DNS rules, WebView blocks, per-app image
     * modes or the launcher whitelist, which left the device half configured when applying a
     * profile. The first three, which are configured at every enrollment, are closed here.
     *
     * PREFERENCES are read, not the real system state, on purpose: the preference is the
     * administrator's INTENT and is what must be reproduced on the destination device. The real
     * state can differ for reasons specific to THAT device (an app not installed, a manufacturer
     * that ignored the call) and copying them would copy the source device's accidents.
     */
    private fun addDeviceStateToPreset(dataObj: org.json.JSONObject) {
        try {
            val prefs = PrefsHelper.getMdmPrefs(context)
            val suspended = org.json.JSONArray()
            val hidden = org.json.JSONArray()
            for ((key, value) in prefs.all) {
                if (value !is Boolean || !value) continue
                when {
                    key.startsWith("suspend_") -> suspended.put(key.removePrefix("suspend_"))
                    key.startsWith("hide_") -> hidden.put(key.removePrefix("hide_"))
                }
            }
            dataObj.put("suspendedPackages", suspended)
            dataObj.put("hiddenPackages", hidden)

            val dnsRules = org.json.JSONObject()
            for ((domain, type) in org.nivut.app.NivutApplication.domainRuleManager.getAllRules()) {
                dnsRules.put(domain, type.name)
            }
            dataObj.put("dnsRules", dnsRules)

            val appModes = WebViewBlockManager.getAllAppModes(context)
            if (appModes.isNotEmpty()) {
                val wvModesObj = org.json.JSONObject()
                for ((pkg, mode) in appModes) {
                    wvModesObj.put(pkg, mode)
                }
                dataObj.put("appWebViewModes", wvModesObj)
            }
        } catch (e: Exception) {
            // Missing device state cannot invalidate the policy profile: it is extra information, not the
            // main content.
            android.util.Log.e("PolicyManager", "Could not add device state to the profile: ${e.message}", e)
        }
    }

    @JvmOverloads
    fun importPolicyPresetJson(
        jsonString: String,
        applyDefaultWebViewBlocks: Boolean = true
    ): Boolean {
        try {
            val rootObj = org.json.JSONObject(jsonString)
            val dataObj = rootObj.getJSONObject("data")
            val signature = rootObj.optString("signature", "")

            // Anti-evasion HMAC verification with backward-compatible fallbacks.
            //
            // WHY THERE IS A THIRD FALLBACK ("lost empty array").
            //
            // Realtime Database DOES NOT STORE empty arrays: they are equivalent to null, so the key
            // disappears from the node. The old admin tool built the profile with `perAppInternetBlocked: []`
            // when the device had no per-app blocked apps (the normal case), SIGNED that object, and only
            // then stored it. When read back to apply, the key was gone: the object reaching the phone was
            // NOT the one that was signed, the signature could never match, and the profile was rejected as
            // "tampered file". The fallback rebuilds the key RTDB ate and verifies against that. It exists
            // for profiles that were already saved.
            val canonicalData = canonicalizeJson(dataObj)
            val computedSignature = computeHmacSha256(canonicalData)
            if (!signaturesMatchConstantTime(computedSignature, signature)) {
                // Fallback 1: formato heredado (toString sin canonicalizar).
                val legacyComputed = computeHmacSha256(dataObj.toString())
                // Fallback 2: the empty array that Realtime Database discards when saving.
                val restoredComputed = if (!dataObj.has("perAppInternetBlocked")) {
                    val restored = org.json.JSONObject(dataObj.toString())
                    restored.put("perAppInternetBlocked", org.json.JSONArray())
                    computeHmacSha256(canonicalizeJson(restored))
                } else {
                    ""
                }
                if (!signaturesMatchConstantTime(legacyComputed, signature) &&
                    !signaturesMatchConstantTime(restoredComputed, signature)
                ) {
                    android.util.Log.e("PolicyManager", "INVALID HMAC SIGNATURE: the backup file was tampered with or is corrupt.")
                    throw SecurityException(org.nivut.app.util.AppText.get(org.nivut.app.R.string.backup_signature_invalid))
                }
            }

            // Aplicar restricciones DPM
            val restrictionsObj = dataObj.getJSONObject("restrictions")
            val keys = restrictionsObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val enabled = restrictionsObj.getBoolean(key)
                // normalizeRestrictionKey: the old tool wrote "no_apps_control", which is NOT the Android
                // constant (it is "no_control_apps"). That block was simply never applied when importing.
                val restriccion = normalizeRestrictionKey(key)
                if (restriccion == UserManager.DISALLOW_INSTALL_APPS) {
                    // "Block install" had TWO sources of truth: `install_apps_blocked_admin` (the switch and the
                    // command) and the `no_install_apps` preference (what setRestriction writes). A profile (Level
                    // 1/2, QR enrollment, a preset) wrote only the second one, and the next reapplyAllRestrictions
                    // (within 15 min) went through refreshInstallRestriction, which reads only the first, and
                    // REMOVED the block. The profile now goes through the same path as the switch.
                    setInstallAppsBlocked(enabled)
                } else if (restriccion == UserManager.DISALLOW_CONFIG_VPN) {
                    // Asegura Always-On VPN + DNS Privado off ANTES de bloquear ajustes VPN.
                    setVpnConfigBlocked(enabled)
                } else if (restriccion == UserManager.DISALLOW_USER_SWITCH) {
                    setUserSwitchBlocked(enabled)
                } else {
                    setRestriction(restriccion, enabled)
                }
            }

            setCameraDisabled(dataObj.optBoolean("cameraDisabled", false))
            setScreenCaptureBlocked(dataObj.optBoolean("screenCaptureBlocked", false))
            setStatusBarDisabled(dataObj.optBoolean("statusBarDisabled", false))
            setKeyguardDisabled(dataObj.optBoolean("keyguardDisabled", false))
            setInternetBlocked(dataObj.optBoolean("internetBlocked", false))
            setAdBlockingEnabled(dataObj.optBoolean("adBlockingEnabled", false))
            setGifsBlocked(dataObj.optBoolean("gifsBlocked", false))
            setWhatsAppBlockStatus(dataObj.optBoolean("whatsappBlockStatus", false))
            setWhatsAppBlockChannels(dataObj.optBoolean("whatsappBlockChannels", false))
            // By default, the CURRENT value: it is on by default, so a profile saved before this key existed
            // must not turn it off.
            setGoogleAccountWebBlocked(
                dataObj.optBoolean("googleAccountWebBlocked", isGoogleAccountWebBlocked())
            )
            setContactPhotoPickerBlocked(
                dataObj.optBoolean("contactPhotoPickerBlocked", isContactPhotoPickerBlocked())
            )
            setGeminiMessagesBlocked(
                dataObj.optBoolean("geminiMessagesBlocked", isGeminiMessagesBlocked())
            )
            setCaptivePortalGuard(
                dataObj.optBoolean("captivePortalGuard", isCaptivePortalGuardEnabled())
            )
            // It was missing, and the old tool already sent it signed (see the exporter's comment). A
            // profile carried it and it did absolutely nothing.
            setCaptivePortalCoverImages(
                dataObj.optBoolean("captivePortalCoverImages", isCaptivePortalCoverImagesEnabled())
            )
            setGoogleAccountBlockStrict(
                dataObj.optBoolean("googleAccountBlockStrict", isGoogleAccountBlockStrict())
            )
            setNivutLauncherEnabled(dataObj.optBoolean("nivutLauncherEnabled", false))

            // New profile switches. The default value is THE CURRENT ONE, not `false`, on purpose: an old
            // profile (saved before these keys existed) must not turn OFF protections the device already
            // has, in particular protected boot and accessibility protection, which are on by default. A
            // profile only changes what it says.
            setHideSuspendedApps(dataObj.optBoolean("hideSuspendedApps", isHideSuspendedApps()))
            setSettingsEvasionEnabled(dataObj.optBoolean("settingsEvasionEnabled", isSettingsEvasionEnabled()))
            if (dataObj.has("blockPopularRestricted")) {
                val targetPopular = dataObj.optBoolean("blockPopularRestricted", isBlockPopularRestrictedEnabled())
                if (targetPopular != isBlockPopularRestrictedEnabled()) {
                    setBlockPopularRestricted(targetPopular)
                }
            }
            setBrowsersSuspended(dataObj.optBoolean("browsersSuspended", areBrowsersSuspended()))
            setSystemWebViewSuspended(dataObj.optBoolean("systemWebViewSuspended", isSystemWebViewSuspended()))
            setAccessibilityProtection(dataObj.optBoolean("accessibilityProtection", isAccessibilityProtectionEnabled()))
            setAccBounceSettings(dataObj.optBoolean("accBounceSettings", isAccBounceSettingsEnabled()))
            setAccNag(dataObj.optBoolean("accNag", isAccNagEnabled()))
            setAccSuspendAll(dataObj.optBoolean("accSuspendAll", isAccSuspendAllEnabled()))
            setBootGateEnabled(dataObj.optBoolean("bootGateEnabled", isBootGateEnabled()))
            setBootGateWaitAccessibility(dataObj.optBoolean("bootGateWaitAccessibility", isBootGateWaitAccessibilityEnabled()))
            setPersistentNotificationsEnabled(
                dataObj.optBoolean("persistentNotificationsEnabled", isPersistentNotificationsEnabled())
            )
            setKioskLockTaskEnabled(dataObj.optBoolean("kioskLockTask", isKioskLockTaskEnabled()))
            setNokiaKeypadMode(dataObj.optBoolean("nokiaKeypadMode", isNokiaKeypadMode()))
            setNokiaTouchEnabled(dataObj.optBoolean("nokiaTouchEnabled", isNokiaTouchEnabled()))
            val hasPlayStoreApp = dataObj.has("playStoreAppBlocked")
            val playStoreAppTarget = dataObj.optBoolean("playStoreAppBlocked", isPlayStoreAppBlocked())
            if (hasPlayStoreApp) {
                setPlayStoreAppBlocked(playStoreAppTarget)
            }
            setPlayStoreAccessibilityBlocked(
                dataObj.optBoolean("playStoreAccessibilityBlocked", isPlayStoreAccessibilityBlocked())
            )
            setEmbeddedBrowserFinder(
                dataObj.optBoolean("iabFinderEnabled", isEmbeddedBrowserFinderEnabled())
            )
            setEmbeddedBrowserSimulation(
                dataObj.optBoolean("iabFinderSimulation", isEmbeddedBrowserSimulation())
            )
            val importedIabMode = dataObj.optString("iabFinderMode", "")
            if (importedIabMode.isNotEmpty()) {
                setEmbeddedBrowserMode(importedIabMode)
            }

            // Play store. Key ABSENT or with an unrecognized value = not touched (a profile saved before the
            // store neither opens nor closes it). It goes BEFORE the whitelist below: the mode changes what
            // the store contributes to DNS, and `setWhitelistModeEnabled` reloads the filter with the new
            // mode already applied.
            PlayStoreManager.applyProfileMode(context, dataObj.optString("playStoreMode", ""))
            setPlayStoreOpenNoImages(
                dataObj.optBoolean("playStoreOpenNoImages", isPlayStoreOpenNoImagesEnabled())
            )

            // Whitelist. As with the rest: the default value is the CURRENT one, so an old profile does not
            // move a device from "simulation" to "really block" or the other way round without saying so.
            setWhitelistModeEnabled(dataObj.optBoolean("whitelistEnabled", isWhitelistModeEnabled()))
            setWhitelistSimulation(dataObj.optBoolean("whitelistSimulation", isWhitelistSimulation()))
            setWhitelistSharedCdnAllowed(
                dataObj.optBoolean("whitelistSharedCdn", isWhitelistSharedCdnAllowed())
            )

            // Profiles 1/2: internet split. Key absent or unknown = not touched.
            EnrollmentProfiles.NetworkMode.fromKey(dataObj.optString("networkMode", ""))?.let { mode ->
                // Rebuilds the tunnel (routes, exclusions, lockdown). The VPN restart waits a while
                // (RESTART_SETTLE_MS), so the rest of the import arrives first.
                setNetworkPlan(mode, dataObj.optBoolean("googleAccountInternet", false), restartVpn = true)
            }

            val perAppNetArr = dataObj.optJSONArray("perAppInternetBlocked")
            if (perAppNetArr != null) {
                val prefs = PrefsHelper.getMdmPrefs(context)
                val set = mutableSetOf<String>()
                for (i in 0 until perAppNetArr.length()) {
                    val pkg = perAppNetArr.optString(i, "").trim()
                    if (PerAppInternetBlockPolicy.isSupported(pkg)) {
                        set.add(pkg)
                    }
                }
                prefs.edit().putStringSet("per_app_internet_blocked", set).apply()
                org.nivut.app.service.NivutVpnService.invalidatePerAppInternetCache()
                syncMeteredDataDisabledPackages()
            }

            // Apply the default Waze blocks first and THEN the preset's explicit state, so
            // `appWebViewModes` (e.g. `com.waze=allow`) is not overwritten.
            if (applyDefaultWebViewBlocks) {
                applyDefaultProfileWebViewBlocks(clearManualUnblocks = true)
            }

            applyDeviceStateFromPreset(dataObj)

            org.nivut.app.receiver.BootReceiver.ensureVpnRunning(context)
            return true
        } catch (e: Exception) {
            e.printStackTrace()
            return false
        }
    }

    /**
     * Translates misspelled restriction keys in old profiles to the real `UserManager` constant. A
     * key Android does not know is accepted without error and does absolutely nothing: it fails
     * silently, the worst possible for a security restriction. Mapping instead of ignoring keeps
     * already saved profiles working.
     */
    private fun normalizeRestrictionKey(key: String): String = when (key) {
        // The old tool wrote "no_apps_control"; the real constant is DISALLOW_APPS_CONTROL ==
        // "no_control_apps".
        "no_apps_control" -> UserManager.DISALLOW_APPS_CONTROL
        else -> key
    }

    /**
     * Automatically blocks Waze's WebView when any profile is activated (custom or operating
     * master). Persisted in `WebViewBlockManager` per package, so it protects both if already
     * installed and if installed later.
     */
    private fun applyDefaultProfileWebViewBlocks(clearManualUnblocks: Boolean) {
        try {
            val prefs = PrefsHelper.getMdmPrefs(context)
            val edit = prefs.edit().putBoolean(KEY_PROFILE_AUTO_BLOCK_WEBVIEW, true)
            if (clearManualUnblocks) {
                for (pkg in WebViewBlockManager.DEFAULT_PROFILE_BLOCKED_PACKAGES) {
                    edit.remove(KEY_WEBVIEW_MANUAL_UNBLOCK_PREFIX + pkg)
                    if (WebViewBlockManager.getAppMode(context, pkg) == EmbeddedBrowserDetector.APP_MODE_ALLOW) {
                        WebViewBlockManager.setAppMode(context, pkg, EmbeddedBrowserDetector.APP_MODE_INHERIT)
                    }
                }
            }
            edit.apply()

            val packagesToEnsure = if (clearManualUnblocks) {
                WebViewBlockManager.DEFAULT_PROFILE_BLOCKED_PACKAGES
            } else {
                WebViewBlockManager.DEFAULT_PROFILE_BLOCKED_PACKAGES.filterNot { pkg ->
                    prefs.getBoolean(KEY_WEBVIEW_MANUAL_UNBLOCK_PREFIX + pkg, false)
                }.toSet()
            }
            for (pkg in packagesToEnsure) {
                if (!WebViewBlockManager.isBlocked(context, pkg)) {
                    WebViewBlockManager.setBlocked(context, pkg, true)
                }
            }
            PlayStoreManager.releaseWebViewOwnership(context, packagesToEnsure)
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "applyDefaultProfileWebViewBlocks: ${e.message}")
        }
    }

    /**
     * Applies the device state the profile carries: suspended apps, hidden apps and DNS rules. Each
     * block is applied **only if the key is present**; an absent key is not touched, the rule that
     * already governs the rest of the importer.
     *
     * **IT IS ADDITIVE ON PURPOSE: it suspends and hides what the profile names, and NEVER
     * unsuspends or unhides anything.** It is not a simplification, it is fail-closed.
     *
     * The alternative (leave the device exactly like the source one, i.e. also release what the
     * profile does not name) looks tidier and is dangerous: a profile made on a device where the
     * browser was never installed does not name the browser, and applying it on another device would
     * UNBLOCK it. A configuration profile may close too much without harming anyone; opening too much
     * leaves a device unfiltered and nobody notices. To release apps there is the apps screen, where
     * what is being released is seen one by one.
     */
    private fun applyDeviceStateFromPreset(dataObj: org.json.JSONObject) {
        try {
            val appController = AppController(context)

            dataObj.optJSONArray("suspendedPackages")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val pkg = arr.optString(i, "")
                    if (pkg.isNotEmpty()) appController.suspendApp(pkg, true)
                }
            }
            dataObj.optJSONArray("hiddenPackages")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val pkg = arr.optString(i, "")
                    if (pkg.isNotEmpty()) appController.hideApp(pkg, true)
                }
            }
            dataObj.optJSONObject("dnsRules")?.let { rules ->
                val ruleManager = org.nivut.app.NivutApplication.domainRuleManager
                val keys = rules.keys()
                while (keys.hasNext()) {
                    val domain = keys.next()
                    // An unknown rule type is SKIPPED instead of falling to a default. Choosing one would be guessing
                    // between "allow" and "block", and both guesses are wrong: one opens something the administrator
                    // wanted closed, the other breaks something that worked.
                    val type = try {
                        org.nivut.app.dns.RuleType.valueOf(rules.getString(domain))
                    } catch (e: Exception) {
                        android.util.Log.w("PolicyManager", "DNS rule with unknown type in the profile: $domain")
                        null
                    }
                    if (type != null) ruleManager.setRule(domain, type)
                }
            }
            for ((pkg, mode) in parseAppWebViewModesFromPreset(dataObj)) {
                setAppWebViewMode(pkg, mode)
            }
        } catch (e: Exception) {
            android.util.Log.e("PolicyManager", "Could not apply the profile's device state: ${e.message}", e)
        }
    }

    // ─────────────────────────────────────────────
    // ENROLLMENT MASTER PROFILES: see mdm/EnrollmentProfiles.kt
    // ─────────────────────────────────────────────

    /**
     * Applies one of the enrollment profiles that ship inside the APK.
     *
     * **Why it goes through `importPolicyPresetJson` instead of applying directly.** Applying a
     * profile is ~50 calls with their own rules (the default value is the current one, old keys are
     * translated, device state is additive, the VPN must be turned on again at the end). That is
     * already written and tested in one place. A second path "because this profile comes from inside"
     * would diverge from the first the next time someone touches one of the two. The HMAC signature of
     * a profile that never left the device protects nothing, but computing it costs microseconds and
     * is the price of having ONE path.
     *
     * @return `false` if the id does not exist or the profile could not be applied.
     */
    /**
     * @param graceDurationMs only for the grace profile (`PROFILE_GRACE`): how long the period lasts
     *   before the device locks itself. Ignored for the others.
     * @param graceTarget which profile is applied when the grace ends.
     */
    /**
     * @param incluirPostAlta `false` during QR provisioning: omits the restrictions that prevent
     *   finishing enrollment (adding the Google account and setting the language). They are applied
     *   later by `finishEnrollment`.
     */
    @JvmOverloads
    fun applyMasterProfile(
        profileId: String?,
        graceDurationMs: Long = 0L,
        graceTarget: String = EnrollmentProfiles.PROFILE_NO_INTERNET,
        incluirPostAlta: Boolean = true
    ): Boolean {
        val profile = EnrollmentProfiles.byId(profileId) ?: run {
            android.util.Log.w("PolicyManager", "Perfil desconocido: $profileId")
            return false
        }
        val canonicalId = profile.id
        val data = EnrollmentProfiles.buildData(
            canonicalId, incluirPostAlta, isOfflineInstallPinRequired()
        ) ?: return false
        // Applying ANY other profile cancels a grace period in progress, BEFORE applying: otherwise a live
        // timer would remain and later apply the closing profile.
        if (canonicalId != EnrollmentProfiles.PROFILE_GRACE && GracePeriodManager.isActive(context)) {
            GracePeriodManager.cancel(context, "replaced by profile '$canonicalId'")
        }
        return try {
            val rootObj = org.json.JSONObject()
            rootObj.put("presetName", EnrollmentProfiles.presetNameFor(canonicalId))
            rootObj.put("createdAt", System.currentTimeMillis())
            rootObj.put("version", 1)
            rootObj.put("data", data)
            rootObj.put("signature", computeHmacSha256(canonicalizeJson(data)))
            val applied = importPolicyPresetJson(rootObj.toString(), applyDefaultWebViewBlocks = true)
            if (applied) {
                PrefsHelper.getMdmPrefs(context).edit()
                    .putString("master_profile_id", canonicalId)
                    .putLong("master_profile_at", System.currentTimeMillis())
                    .putBoolean(
                        "enrollment_pending",
                        !incluirPostAlta && EnrollmentProfiles.pendientesDeAlta(canonicalId).isNotEmpty()
                    )
                    .apply()
                if (profile.selectable) GracePeriodManager.clearChoicePending(context)
                // The VPN was already sent to rebuild with the new plan from importPolicyPresetJson (key
                // "networkMode"). The timer starts AFTER applying: if applying failed, no countdown would remain
                // over something that was never opened.
                if (canonicalId == EnrollmentProfiles.PROFILE_GRACE && graceDurationMs > 0L) {
                    GracePeriodManager.start(context, graceDurationMs, graceTarget)
                }
            }
            applied
        } catch (e: Exception) {
            android.util.Log.e("PolicyManager", "applyMasterProfile failed: ${e.message}", e)
            false
        }
    }

    // ─────────────────────────────────────────────
    // REPARTO DE INTERNET (perfiles 1/2) — ver mdm/InternetAccessPolicy.kt
    // ─────────────────────────────────────────────

    private object NetKeys {
        const val KEY_NETWORK_MODE = "network_mode"
        const val KEY_GOOGLE_ACCOUNT_INTERNET = "google_account_internet"
        const val KEY_INTERNET_APPS = "internet_allowed_apps"
        const val KEY_INTERNET_APPS_INIT = "internet_allowed_apps_init"
        const val KEY_OFFLINE_INSTALL_PIN = "offline_install_requires_pin"
    }

    /** Current network mode. No data (device without a new-model profile) = open. */
    fun getNetworkMode(): EnrollmentProfiles.NetworkMode =
        EnrollmentProfiles.NetworkMode.fromKey(
            PrefsHelper.getMdmPrefs(context).getString(NetKeys.KEY_NETWORK_MODE, null)
        ) ?: EnrollmentProfiles.NetworkMode.OPEN

    fun isGoogleAccountInternetAllowed(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(NetKeys.KEY_GOOGLE_ACCOUNT_INTERNET, false)

    /** Saves the network mode (called by the profile importer). */
    fun setNetworkPlan(mode: EnrollmentProfiles.NetworkMode, googleAccountInternet: Boolean, restartVpn: Boolean = true) {
        PrefsHelper.getMdmPrefs(context).edit()
            .putString(NetKeys.KEY_NETWORK_MODE, mode.key)
            .putBoolean(NetKeys.KEY_GOOGLE_ACCOUNT_INTERNET, googleAccountInternet)
            .apply()
        if (restartVpn) onNetworkPlanChanged()
    }

    /** Profile 2 internet list (Gmail and Waze by default). */
    fun getInternetAllowedApps(): Set<String> {
        val prefs = PrefsHelper.getMdmPrefs(context)
        return InternetAccessPolicy.effectiveUserList(
            prefs.getStringSet(NetKeys.KEY_INTERNET_APPS, null)?.toSet(),
            prefs.getBoolean(NetKeys.KEY_INTERNET_APPS_INIT, false)
        )
    }

    private fun saveInternetAllowedApps(set: Set<String>) {
        PrefsHelper.getMdmPrefs(context).edit()
            .putStringSet(NetKeys.KEY_INTERNET_APPS, LinkedHashSet(set))
            .putBoolean(NetKeys.KEY_INTERNET_APPS_INIT, true)
            .apply()
    }

    /** Can this app be put on the list? (never browsers or Nivut). */
    fun canHaveInternet(packageName: String): Boolean =
        InternetAccessPolicy.isAllowedInList(packageName, context.packageName, installedBrowserPackagesSafe())

    /**
     * Adds an app to the internet list. **The caller already verified the PIN**
     * (`PinGatePolicy.Action.ADD_INTERNET_APP`). Returns `false` if the app cannot have internet
     * (browser, WebView, Nivut) or the name is invalid.
     */
    fun addInternetAllowedApp(packageName: String): Boolean {
        if (!canHaveInternet(packageName)) return false
        val set = LinkedHashSet(getInternetAllowedApps())
        if (set.add(packageName.trim())) {
            saveInternetAllowedApps(set)
            onNetworkPlanChanged()
        }
        return true
    }

    /** Removes an app from the list. The caller already verified the PIN. */
    fun removeInternetAllowedApp(packageName: String): Boolean {
        val set = LinkedHashSet(getInternetAllowedApps())
        if (set.remove(packageName)) {
            saveInternetAllowedApps(set)
            onNetworkPlanChanged()
        }
        return true
    }

    private fun installedBrowserPackagesSafe(): Set<String> = try {
        getInstalledBrowserPackages()
    } catch (_: Exception) {
        emptySet()
    }

    /** Tunnel plan for the current state. Used by NivutVpnService when building the interface. */
    fun getTunnelPlan(): InternetAccessPolicy.TunnelPlan =
        InternetAccessPolicy.plan(
            mode = getNetworkMode(),
            userList = getInternetAllowedApps(),
            allowGoogleAccount = isGoogleAccountInternetAllowed(),
            ownPackage = context.packageName,
            dynamicBrowsers = installedBrowserPackagesSafe()
        )

    /** Should always-on VPN use lockdown? Only Android 10+ and a full tunnel. */
    fun isAlwaysOnLockdownWanted(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && getNetworkMode() != EnrollmentProfiles.NetworkMode.OPEN

    /**
     * Sets Nivut's always-on VPN according to the profile.
     *
     * Profiles 1/2 (Android 10+): lockdown = true with the allowed apps in the allowlist, so that if
     * the VPN drops, the covered apps stay WITHOUT network (fail closed). This is safe now because the
     * full tunnel drops everything on purpose (before, with a DNS-only tunnel, lockdown left the whole
     * device without browsing).
     * Grace / no profile: lockdown = false, as always.
     */
    fun applyAlwaysOnVpnForCurrentMode() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && isAlwaysOnLockdownWanted()) {
                val pm = context.packageManager
                val allow = getTunnelPlan().excludedPackages
                    .filter { it != context.packageName }
                    .filter { pkg ->
                        try { pm.getApplicationInfo(pkg, 0); true } catch (_: Exception) { false }
                    }
                    .toSet()
                dpm.setAlwaysOnVpnPackage(adminComponent, context.packageName, true, allow)
            } else {
                dpm.setAlwaysOnVpnPackage(adminComponent, context.packageName, false)
            }
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "applyAlwaysOnVpnForCurrentMode failed: ${e.message}")
            try {
                dpm.setAlwaysOnVpnPackage(adminComponent, context.packageName, false)
            } catch (_: Exception) { }
        }
    }

    /** The profile or the list changed: reaffirm lockdown and rebuild the tunnel. */
    fun onNetworkPlanChanged() {
        try {
            if (dpm.isDeviceOwnerApp(context.packageName)) applyAlwaysOnVpnForCurrentMode()
        } catch (_: Exception) { }
        try {
            org.nivut.app.service.NivutVpnService.invalidatePerAppInternetCache()
            val intent = Intent(context, org.nivut.app.service.NivutVpnService::class.java)
                .setAction("RESTART_VPN")
            org.nivut.app.util.ManagedServiceStarter.start(context, intent)
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "Could not rebuild the tunnel: ${e.message}")
        }
    }

    // ─────────────────────────────────────────────
    // OFFLINE APK INSTALL: PIN-protected switch
    // ─────────────────────────────────────────────

    /** By default it DOES ask for the PIN. See EnrollmentProfiles.DEFAULT_OFFLINE_INSTALL_REQUIRES_PIN. */
    fun isOfflineInstallPinRequired(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(
            NetKeys.KEY_OFFLINE_INSTALL_PIN, EnrollmentProfiles.DEFAULT_OFFLINE_INSTALL_REQUIRES_PIN
        )

    /**
     * Changes the switch. **The caller already verified the PIN.** If the current profile cuts
     * internet, it applies the install restrictions right away; during grace it only saves (install
     * stays free until a profile is applied).
     */
    fun setOfflineInstallPinRequired(required: Boolean): Boolean {
        PrefsHelper.getMdmPrefs(context).edit().putBoolean(NetKeys.KEY_OFFLINE_INSTALL_PIN, required).apply()
        val profile = EnrollmentProfiles.byId(getAppliedMasterProfileId()) ?: return true
        val block = EnrollmentProfiles.installRestrictionsBlocked(profile, required)
        var ok = setInstallAppsBlocked(block)
        if (!setRestriction(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES, block)) ok = false
        return ok
    }

    /**
     * Applies what QR enrollment left pending: the `EnrollmentProfiles.POST_ALTA` restrictions of
     * the profile set at enrollment.
     *
     * Called from the admin screen with the "Finish enrollment" button, once the Google account is
     * set and the language is final.
     *
     * @return `false` if nothing was pending or it is unknown which profile was applied.
     */
    fun finishEnrollment(): Boolean {
        val prefs = PrefsHelper.getMdmPrefs(context)
        if (!prefs.getBoolean("enrollment_pending", false)) return false
        val profileId = getAppliedMasterProfileId()
        val pendientes = EnrollmentProfiles.pendientesDeAlta(profileId)
        if (pendientes.isEmpty()) {
            // Nothing to apply, but the flag was set: it is cleared anyway so the UI stops offering a button
            // that does nothing.
            prefs.edit().putBoolean("enrollment_pending", false).apply()
            return false
        }
        var ok = true
        for (clave in pendientes) {
            try {
                // Same path as importPolicyPresetJson: setRestriction already saves the state, respects Nivut's
                // suspension and applies to the system. A second path is not created for the same thing.
                if (!setRestriction(clave, true)) ok = false
            } catch (e: Exception) {
                android.util.Log.e("PolicyManager", "finishEnrollment: failed $clave: ${e.message}", e)
                ok = false
            }
        }
        // The flag is lifted only if ALL were applied. If one failed, the button stays: better the
        // administrator taps it twice than the UI saying enrollment finished on a half-configured device.
        if (ok) prefs.edit().putBoolean("enrollment_pending", false).apply()
        return ok
    }

    /** Did QR enrollment leave restrictions unapplied? */
    fun isEnrollmentPending(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean("enrollment_pending", false)

    /** Id of the last master profile applied, or an empty string if none was ever applied. */
    fun getAppliedMasterProfileId(): String =
        PrefsHelper.getMdmPrefs(context).getString("master_profile_id", "") ?: ""

    /** When the last master profile was applied (epoch ms), or 0. */
    fun getAppliedMasterProfileAt(): Long =
        PrefsHelper.getMdmPrefs(context).getLong("master_profile_at", 0L)

    fun saveLocalPreset(presetName: String, jsonString: String) {
        val prefs = PrefsHelper.getMdmPrefs(context)
        val currentJson = prefs.getString("local_presets_map", "{}") ?: "{}"
        val obj = org.json.JSONObject(currentJson)
        obj.put(presetName, jsonString)
        prefs.edit().putString("local_presets_map", obj.toString()).apply()
    }

    fun getLocalPresets(): Map<String, String> {
        val prefs = PrefsHelper.getMdmPrefs(context)
        val currentJson = prefs.getString("local_presets_map", "{}") ?: "{}"
        val obj = org.json.JSONObject(currentJson)
        val map = mutableMapOf<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            map[key] = obj.getString(key)
        }
        return map
    }

    fun deleteLocalPreset(presetName: String) {
        val prefs = PrefsHelper.getMdmPrefs(context)
        val currentJson = prefs.getString("local_presets_map", "{}") ?: "{}"
        val obj = org.json.JSONObject(currentJson)
        obj.remove(presetName)
        prefs.edit().putString("local_presets_map", obj.toString()).apply()
    }

    private fun canonicalizeJson(value: Any?): String {
        return when (value) {
            null, org.json.JSONObject.NULL -> "null"
            is org.json.JSONObject -> {
                val keys = mutableListOf<String>()
                val iter = value.keys()
                while (iter.hasNext()) {
                    keys.add(iter.next())
                }
                keys.sort()
                val parts = keys.map { key ->
                    val escapedKey = org.json.JSONObject.quote(key)
                    val canonicalValue = canonicalizeJson(value.get(key))
                    "$escapedKey:$canonicalValue"
                }
                "{" + parts.joinToString(",") + "}"
            }
            is org.json.JSONArray -> {
                val parts = mutableListOf<String>()
                for (i in 0 until value.length()) {
                    parts.add(canonicalizeJson(value.get(i)))
                }
                "[" + parts.joinToString(",") + "]"
            }
            is String -> org.json.JSONObject.quote(value)
            is Number, is Boolean -> value.toString()
            else -> org.json.JSONObject.quote(value.toString())
        }
    }

    private fun computeHmacSha256(data: String): String {
        return try {
            val secretKey = "NivutMDM_Preset_HMAC_SecretKey_2026"
            val sha256Hmac = javax.crypto.Mac.getInstance("HmacSHA256")
            val secretKeySpec = javax.crypto.spec.SecretKeySpec(secretKey.toByteArray(Charsets.UTF_8), "HmacSHA256")
            sha256Hmac.init(secretKeySpec)
            val hash = sha256Hmac.doFinal(data.toByteArray(Charsets.UTF_8))
            hash.joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            ""
        }
    }

    // ──────────────────────────────────────────────
    // ACCESSIBILITY SERVICE PROTECTION
    // ──────────────────────────────────────────────

    fun isAccessibilityProtectionEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean("accessibility_protection_enabled", true)

    fun setAccessibilityProtection(enable: Boolean): Boolean {
        if (deferIfSuspended("accessibility_protection_enabled", enable)) return true
        val ok = applyAccessibilityProtection(enable)
        PrefsHelper.getMdmPrefs(context).edit().putBoolean("accessibility_protection_enabled", enable).apply()
        return ok
    }

    // ──────────────────────────────────────────────
    // Sub-switches of "Accessibility protections"
    //
    // All hang from the master switch `accessibility_protection_enabled`: if the master is off,
    // none of these does anything. They are OFF by default on purpose: each has a convenience cost
    // for the end user, and who pays it is decided by the administrator, not the code.
    //
    // A clarification to repeat every time this is touched: Android has NO API to prevent an
    // accessibility service from being disabled. There is no `DISALLOW_CONFIG_ACCESSIBILITY`, a
    // Device Owner's `setSecureSetting` does not accept `ENABLED_ACCESSIBILITY_SERVICES`, and
    // turning it back on from code needs `WRITE_SECURE_SETTINGS`, which a Device Owner does not have.
    // It is deliberate by Google: if an MDM could pin an accessibility service, any spyware with
    // Device Owner could too. What follows does not close that door; it makes it annoying enough
    // that crossing it is not worth it.
    // ──────────────────────────────────────────────

    /** Bounce the user if they enter the Accessibility menu in Settings. */
    fun isAccBounceSettingsEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean("acc_protect_bounce_settings", false)

    fun setAccBounceSettings(enable: Boolean): Boolean {
        if (deferIfSuspended("acc_protect_bounce_settings", enable)) return true
        PrefsHelper.getMdmPrefs(context).edit().putBoolean("acc_protect_bounce_settings", enable).apply()
        return true
    }

    /**
     * Asks the Watchdog for an immediate check of the accessibility state.
     *
     * Without this, the switches below took up to 20 seconds to take effect (the Watchdog cycle).
     * Whoever tests them taps the switch, looks at the device, sees nothing, and concludes they are
     * broken.
     */
    private fun kickWatchdog() {
        try {
            org.nivut.app.service.WatchdogForegroundService.requestImmediateCheck()
        } catch (e: Exception) {
            // The Watchdog may not be running yet; it is not an error.
        }
    }

    /** Insistent notice every ~18 s while accessibility is off. */
    fun isAccNagEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean("acc_protect_nag", false)

    fun setAccNag(enable: Boolean): Boolean {
        if (deferIfSuspended("acc_protect_nag", enable)) return true
        PrefsHelper.getMdmPrefs(context).edit().putBoolean("acc_protect_nag", enable).apply()
        kickWatchdog()
        return true
    }

    /** Suspend ALL non-critical apps (not only browsers) while it is off. */
    fun isAccSuspendAllEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean("acc_protect_suspend_all", false)

    fun setAccSuspendAll(enable: Boolean): Boolean {
        if (deferIfSuspended("acc_protect_suspend_all", enable)) return true
        PrefsHelper.getMdmPrefs(context).edit().putBoolean("acc_protect_suspend_all", enable).apply()
        // The reconciler decides and applies: it knows how to combine this switch with the protected boot
        // one and corrects against each app's real state. Nothing has to be ordered here: ordering
        // separately made the two mechanisms step on each other. See util/AccessibilityEnforcer.kt.
        try {
            org.nivut.app.util.AccessibilityEnforcer.reconcileNow(context)
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "Could not reconcile suspension: ${e.message}")
        }
        kickWatchdog()
        return true
    }

    // ──────────────────────────────────────────────
    // Arranque protegido  (ver util/BootGate.kt)
    // ──────────────────────────────────────────────

    /** On by default: it closes the reboot gap. */
    fun isBootGateEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean("boot_gate_enabled", true)

    fun setBootGateEnabled(enable: Boolean): Boolean {
        if (deferIfSuspended("boot_gate_enabled", enable)) return true
        org.nivut.app.util.BootGate.setEnabled(context, enable)
        return true
    }

    /** Besides the network filter, wait for Accessibility to be active. */
    fun isBootGateWaitAccessibilityEnabled(): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean("boot_gate_wait_accessibility", false)

    fun setBootGateWaitAccessibility(enable: Boolean): Boolean {
        if (deferIfSuspended("boot_gate_wait_accessibility", enable)) return true
        PrefsHelper.getMdmPrefs(context).edit().putBoolean("boot_gate_wait_accessibility", enable).apply()
        return true
    }

    // ──────────────────────────────────────────────
    /**
     * Applies the protection to the system through the DevicePolicyManager.
     * If enable=true, only Nivut may have an active accessibility service.
     * If enable=false or null, any service the user allows works.
     */
    fun applyAccessibilityProtection(enable: Boolean): Boolean {
        return try {
            val list = if (enable) listOf(context.packageName) else null
            dpm.setPermittedAccessibilityServices(adminComponent, list)
            android.util.Log.i("PolicyManager", "setPermittedAccessibilityServices: $list")
            true
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "Error applying accessibility protection: ${e.message}")
            false
        }
    }

    // ─────────────────────────────────────────────
    // PERSISTENCE AND RE-APPLY
    // ─────────────────────────────────────────────

    fun isRestrictionEnabled(restriction: String): Boolean {
        val prefs = PrefsHelper.getMdmPrefs(context)
        if (restriction == UserManager.DISALLOW_CONFIG_PRIVATE_DNS && !prefs.contains(restriction)) {
            return true // Bloquear configuración de DNS privado por defecto para proteger el filtro
        }
        if (restriction == UserManager.DISALLOW_SET_WALLPAPER && !prefs.contains(restriction)) {
            return true // Bloquear cambio de fondo por defecto para evitar catálogo de fotos online (Punto E)
        }
        return prefs.getBoolean(restriction, false)
    }

    fun healRestrictedEssentialApps() {
        val prefs = PrefsHelper.getMdmPrefs(context)
        if (prefs.getBoolean("essential_apps_healed_v2", false)) return
        val essentialApps = listOf(
            "com.sec.android.app.myfiles",
            "com.sec.android.app.voicenote",
            "com.google.android.apps.dynamite",
            "com.samsung.android.video"
        )
        for (pkg in essentialApps) {
            // Unhide if it was left hidden
            try {
                if (dpm.isApplicationHidden(adminComponent, pkg)) {
                    AppUnhideGuard.unhideSafely(context, dpm, adminComponent, pkg)
                }
            } catch (e: Exception) { }
            prefs.edit().putBoolean("hide_$pkg", false).apply()

            // Unsuspend if it was left suspended
            try {
                dpm.setPackagesSuspended(adminComponent, arrayOf(pkg), false)
            } catch (e: Exception) { }
            prefs.edit().putBoolean("suspend_$pkg", false).apply()
        }
        prefs.edit().putBoolean("essential_apps_healed_v2", true).apply()
    }

    /**
     * Auto-grants, from the Device Owner privilege, the DANGEROUS permissions the app itself
     * declares, and leaves them "managed by your organization" (the user sees the switch disabled in
     * Settings and cannot revoke them).
     *
     * Today the only dangerous permission Nivut declares is POST_NOTIFICATIONS (Android 13+): if the
     * user denies it, the accessibility-down notice and the watchdog notifications go silent, a real
     * silence. Auto-granting it closes that gap, and the iteration covers any dangerous permission
     * added in the future.
     *
     * setPermissionGrantState ONLY has effect on RUNTIME (dangerous) permissions. On a normal
     * permission or an app-op (SYSTEM_ALERT_WINDOW, MANAGE_EXTERNAL_STORAGE, SCHEDULE_EXACT_ALARM,
     * REQUEST_INSTALL_PACKAGES) it is a no-op: that is why the exact-alarm watchdog is fixed by
     * declaring the permission in the Manifest, not here. Each declared permission is tried; the
     * non-runtime ones are ignored by themselves. Idempotent and guarded to once per process.
     */
    fun autoGrantDeclaredPermissions() {
        if (permissionsAutoGranted) return
        try {
            if (!dpm.isDeviceOwnerApp(context.packageName)) return
            val declared = try {
                context.packageManager
                    .getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
                    .requestedPermissions
            } catch (e: Exception) { null } ?: return
            for (perm in declared) {
                val esPeligroso = try {
                    val info = context.packageManager.getPermissionInfo(perm, 0)
                    @Suppress("DEPRECATION")
                    val baseLevel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        info.protection
                    } else {
                        info.protectionLevel and android.content.pm.PermissionInfo.PROTECTION_MASK_BASE
                    }
                    baseLevel == android.content.pm.PermissionInfo.PROTECTION_DANGEROUS
                } catch (_: Exception) {
                    false
                }
                if (!esPeligroso) continue

                val estadoActual = try {
                    dpm.getPermissionGrantState(adminComponent, context.packageName, perm)
                } catch (_: Exception) {
                    null
                }
                if (!PolicyReconciler.esPermisoRuntimeAConceder(
                        esPeligroso = true,
                        grantStateActual = estadoActual,
                        estadoConcedido = DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
                    )
                ) {
                    continue
                }
                try {
                    dpm.setPermissionGrantState(
                        adminComponent, context.packageName, perm,
                        DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
                    )
                } catch (e: Exception) {
                    // A non-runtime permission returns false or throws: ignored.
                }
            }
            permissionsAutoGranted = true
            android.util.Log.i("PolicyManager", "Declared runtime permissions auto-granted (Device Owner)")
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "autoGrantDeclaredPermissions: ${e.message}")
        }
    }

    /**
     * Initial auto-provisioning when Nivut is installed as Device Owner, without requiring the
     * administrator to open the app manually to activate services:
     *  - Grants declared permissions and sets `PERMISSION_POLICY_AUTO_GRANT`.
     *  - Protects Accessibility and turns it on in Settings if it has `WRITE_SECURE_SETTINGS`.
     *  - Activates the DNS VPN filter silently (`setVpnConfigBlocked(true)` + `NivutVpnService`),
     *    unless `activateVpnBlock = false` (e.g. QR enrollment with a specific profile).
     *
     * Idempotent and protected so it does not overwrite the configuration of devices already in
     * production that update to this version.
     */
    /**
     * Applies in < 2 s the critical core of restrictions for builds with an integrated kosher ROM,
     * putting `DISALLOW_FACTORY_RESET` first so `first_boot.sh` confirms enrollment.
     */
    fun applyCriticalCoreNow(offlineMode: Boolean = false): Long {
        val t0 = android.os.SystemClock.elapsedRealtime()
        if (!dpm.isDeviceOwnerApp(context.packageName)) return 0L
        val prefs = PrefsHelper.getMdmPrefs(context)
        if (prefs.getBoolean("nivut_purged", false) || isNivutSuspended()) return 0L

        val targetRestrictions =
            org.nivut.app.provisioning.RomAutoEnroll.targetRomRestrictions(offlineMode = offlineMode)
        for (restriction in targetRestrictions) {
            when (restriction) {
                UserManager.DISALLOW_USER_SWITCH -> setUserSwitchBlocked(true)
                UserManager.DISALLOW_CONFIG_VPN -> {
                    if (offlineMode) {
                        setRestriction(UserManager.DISALLOW_CONFIG_VPN, true)
                    } else {
                        setVpnConfigBlocked(true)
                    }
                }
                else -> setRestriction(restriction, true)
            }
        }
        applySelfUserControlProtection(true)
        if (!offlineMode) {
            disablePrivateDns()
        }
        return android.os.SystemClock.elapsedRealtime() - t0
    }

    /**
     * Default configuration of an offline kosher ROM (e.g. a media player without Wi-Fi): own
     * permissions, user-control protection and aggressive Accessibility, BootGate, VPN and store
     * turned off; the exact DPM restrictions are set by [applyCriticalCoreNow] (kosher/work profiles
     * without app/APK install, plus a full Wi-Fi block).
     */
    fun applyOfflineRomDefaultsNow() {
        synchronized(initialProvisionLock) {
            try {
                if (!dpm.isDeviceOwnerApp(context.packageName)) return
                val prefs = PrefsHelper.getMdmPrefs(context)
                if (prefs.getBoolean("nivut_purged", false) || isNivutSuspended()) return

                permissionsAutoGranted = false
                autoGrantDeclaredPermissions()
                applySelfUserControlProtection(true)

                // No aggressive Accessibility protections or BootGate/VPN in offline mode
                prefs.edit()
                    .putBoolean("accessibility_protection_enabled", false)
                    .putBoolean("acc_protect_bounce_settings", false)
                    .putBoolean("acc_protect_nag", false)
                    .putBoolean("acc_protect_suspend_all", false)
                    .putBoolean("settings_evasion_enabled", false)
                    .putBoolean("boot_gate_enabled", false)
                    .putBoolean(KEY_INITIAL_AUTO_PROVISION, true)
                    .commit()
                try {
                    PlayStoreManager.setMode(context, PlayStoreCatalog.MODE_CLOSED)
                } catch (_: Exception) {}

                reapplyAllRestrictions()
                org.nivut.app.diag.DiagLog.i(
                    "provision",
                    "Initial offline kosher ROM profile applied (install not blocked, Wi-Fi blocked, no VPN/BootGate/aggressive Accessibility)"
                )
            } catch (e: Exception) {
                android.util.Log.w("PolicyManager", "applyOfflineRomDefaultsNow: ${e.message}")
            }
        }
    }

    @JvmOverloads
    fun ensureInitialAutoProvisioning(activateVpnBlock: Boolean = true) {
        val effectiveVpn = activateVpnBlock && !org.nivut.app.provisioning.RomAutoEnroll.isOfflineRomMode()
        synchronized(initialProvisionLock) {
            try {
                if (!dpm.isDeviceOwnerApp(context.packageName)) return
                val prefs = PrefsHelper.getMdmPrefs(context)
                if (prefs.getBoolean("nivut_purged", false) || isNivutSuspended()) return
                if (prefs.getBoolean(KEY_INITIAL_AUTO_PROVISION, false)) return

                val alreadyConfigured = org.nivut.app.security.PinManager.isPinConfigured(context) ||
                    prefs.contains(UserManager.DISALLOW_CONFIG_VPN) ||
                    prefs.contains("master_profile_id")
                if (alreadyConfigured) {
                    permissionsAutoGranted = false
                    autoGrantDeclaredPermissions()
                    applySelfUserControlProtection(true)
                    prefs.edit().putBoolean(KEY_INITIAL_AUTO_PROVISION, true).commit()
                    return
                }

                permissionsAutoGranted = false
                autoGrantDeclaredPermissions()
                applySelfUserControlProtection(true)

                if (!prefs.contains("accessibility_protection_enabled")) {
                    prefs.edit().putBoolean("accessibility_protection_enabled", true).commit()
                }
                if (isAccessibilityProtectionEnabled()) {
                    applyAccessibilityProtection(true)
                }
                org.nivut.app.util.AccessibilityZombieHealer.reEnableIfPermitted(
                    context,
                    allowBeforePin = true
                )

                if (effectiveVpn) {
                    setVpnConfigBlocked(true)
                    org.nivut.app.receiver.BootReceiver.ensureVpnRunning(context, force = true)
                }

                prefs.edit().putBoolean(KEY_INITIAL_AUTO_PROVISION, true).commit()
                org.nivut.app.diag.DiagLog.i(
                    "provision",
                    "Auto-aprovisionamiento inicial completado (permisos + accesibilidad + VPN=$effectiveVpn)"
                )
            } catch (e: Exception) {
                android.util.Log.w("PolicyManager", "ensureInitialAutoProvisioning: ${e.message}")
            }
        }
    }

    fun reapplyAllRestrictions() {
        synchronized(reapplyLock) {
        val prefs = PrefsHelper.getMdmPrefs(context)
        if (prefs.getBoolean("nivut_purged", false)) {
            android.util.Log.i("PolicyManager", "Nivut purged: skipping reapplyAllRestrictions")
            return
        }
        // While Nivut is suspended nobody applies anything again: not boot, not the 15-min Watchdog, not a
        // command from the admin screen. The only way to apply again is to remove the suspension, which
        // calls this same function after lowering the flag.
        if (isNivutSuspended()) {
            android.util.Log.i("PolicyManager", "Nivut suspended: skipping reapplyAllRestrictions")
            return
        }

        // Per-block stopwatch. On a slow device this function takes 15-20 s per pass and it was never
        // known WHICH block is heavy. It only writes to the log if the pass exceeds 30 s; with that the
        // next optimization is done with data.
        val timer = org.nivut.app.util.StepTimer { android.os.SystemClock.elapsedRealtime() }

        // Ensure the app's own dangerous permissions (today POST_NOTIFICATIONS) so the user cannot mute
        // the accessibility-down notice. Internal once-per-process guard: cheap.
        autoGrantDeclaredPermissions()
        ensureInitialAutoProvisioning()

        // Self-healing of essential/free apps (Files, Recorder, Google Chat, Video)
        healRestrictedEssentialApps()
        timer.mark("permissions and self-healing")

        val restrictions = listOf(
            UserManager.DISALLOW_FACTORY_RESET,
            UserManager.DISALLOW_INSTALL_APPS,
            UserManager.DISALLOW_UNINSTALL_APPS,
            UserManager.DISALLOW_DEBUGGING_FEATURES,
            UserManager.DISALLOW_USER_SWITCH,
            UserManager.DISALLOW_MODIFY_ACCOUNTS,
            UserManager.DISALLOW_SAFE_BOOT,
            UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES,
            UserManager.DISALLOW_CONFIG_WIFI,
            UserManager.DISALLOW_NETWORK_RESET,
            "no_config_mobile_networks",
            UserManager.DISALLOW_ADJUST_VOLUME,
            UserManager.DISALLOW_APPS_CONTROL,
            UserManager.DISALLOW_BLUETOOTH,
            UserManager.DISALLOW_BLUETOOTH_SHARING,
            UserManager.DISALLOW_MOUNT_PHYSICAL_MEDIA,
            UserManager.DISALLOW_CONFIG_TETHERING,
            UserManager.DISALLOW_CONFIG_VPN,
            // Without this, changing the device language evades any filter that depends on reading screen
            // text. See setLocaleChangeBlocked.
            UserManager.DISALLOW_CONFIG_LOCALE,
            // BUG FOUND WITH AN AUTOMATIC SYMMETRY CHECK.
            //
            // `DISALLOW_CONFIG_DATE_TIME` was in `liftAllForSuspension` and in `clearAllRestrictions` but
            // NOT here. So it was a restriction the project knew how to lift and clear but **not how to
            // re-apply after a reboot**: if it was ever active, it disappeared by itself on boot, silently.
            //
            // It was harmless while nothing activated it, but once added to the exportable profile it became
            // activatable, and the asymmetry became a real bug: apply a profile, the device blocks the date,
            // reboot, and the block is gone with nothing saying so. It is completed here so the four lists
            // (apply, suspend, purge and profile) say the same thing.
            UserManager.DISALLOW_CONFIG_DATE_TIME
        )

        // The declarative registry ones are added here, so a new restriction survives a reboot without
        // anyone having to remember to add it to this list too. See mdm/PolicySpec.kt.
        val todas = (restrictions + PolicySpec.EXTRA_RESTRICTIONS.map { it.restriction } + ROM_EXTRA_RESTRICTIONS).distinct()

        try {
            TempInstallWindowManager.checkAndExpire(context)
        } catch (_: Exception) {}
        val isInstallInProgress = PrefsHelper.getMdmPrefs(context).getBoolean("mdm_install_in_progress", false)
        val isTempInstallActive = TempInstallWindowManager.isActive(context)

        // Migration of the double source of truth of "block install" (see importPolicyPresetJson): a
        // device on which a profile left `no_install_apps = true` without the switch ever being touched
        // adopts that block as the switch's. Otherwise refreshInstallRestriction below would remove it,
        // which is exactly the bug.
        run {
            val p = PrefsHelper.getMdmPrefs(context)
            if (!p.contains("install_apps_blocked_admin") &&
                p.getBoolean(UserManager.DISALLOW_INSTALL_APPS, false)
            ) {
                p.edit().putBoolean("install_apps_blocked_admin", true).apply()
            }
        }

        // ── COMPARE BEFORE WRITING ─────────────────────────────
        //
        // This function used to ORDER everything again on every round (every 15 min, on every boot and
        // on every process start), whether set or not. And in the system none of those orders is free
        // even if nothing changes: on Android 13 each `addUserRestriction` rewrote `device_policies.xml`
        // with fsync and sent two broadcasts to every app listening for policy changes; on Android 14+ it
        // rewrites `device_policy_state.xml`. That was 20 to 40 per round. Now what the system has set is
        // read ONCE and only what is missing is written. The correction is still the same call as before,
        // so self-repair loses nothing; the only change is that nothing is written when there is nothing
        // to repair. Details, and why two reads are requested (the admin's and the effective one), in
        // mdm/PolicyReconciler.kt.
        val reales = leerRestriccionesReales()

        todas.forEach { restriction ->
            // The install one is decided by refreshInstallRestriction at the end of this function (native or
            // "programmatic" depending on whether there are allowed apps). Applying it here too set and
            // removed it in the same round.
            if (restriction == UserManager.DISALLOW_INSTALL_APPS) return@forEach
            if ((isInstallInProgress || isTempInstallActive) &&
                (restriction == UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                        restriction == UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY))
            ) {
                return@forEach
            }
            if (restriction == UserManager.DISALLOW_CONFIG_VPN && isTemporaryVpnUnlockActive()) {
                return@forEach
            }
            if (restriction == UserManager.DISALLOW_DEBUGGING_FEATURES && isTemporaryDebuggingUnlockActive()) {
                return@forEach
            }
            if (PolicyReconciler.hayQueAplicar(
                    isRestrictionEnabled(restriction),
                    reales.puestaPorNosotros(restriction),
                    reales.efectiva(restriction)
                )
            ) {
                try {
                    dpm.addUserRestriction(adminComponent, restriction)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }
        val userSwitchBlocked = isUserSwitchBlocked()
        PROFILE_CREATION_RESTRICTIONS.forEach { restriction ->
            if (PolicyReconciler.hayQueAplicar(
                    userSwitchBlocked,
                    reales.puestaPorNosotros(restriction),
                    reales.efectiva(restriction)
                )
            ) {
                try {
                    dpm.addUserRestriction(adminComponent, restriction)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }

        // Block Nivut's uninstall at system level.
        // Only if not already blocked (each call rewrote package-restrictions.xml).
        run {
            val yaBloqueada = try {
                dpm.isUninstallBlocked(adminComponent, context.packageName)
            } catch (e: Exception) {
                false
            }
            if (!yaBloqueada) {
                try {
                    dpm.setUninstallBlocked(adminComponent, context.packageName, true)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }
        applySelfUserControlProtection(true)

        timer.mark("restricciones")

        // Hardware settings.
        // Camera and screen capture have public reads: they are written only if the system does not have
        // them. The status bar and the lock screen have no public way to be read, so they stay as before
        // (and only when on).
        if (isCameraDisabled()) {
            val yaDeshabilitada = try {
                dpm.getCameraDisabled(adminComponent) &&
                    // Since Android 14 the camera is turned off with the "no_camera" restriction (DISALLOW_CAMERA,
                    // hidden in the SDK: hence the literal). It is also asked to TAKE EFFECT, with the same criterion
                    // as the restrictions above (if it does not take effect, the usual call forces re-sync). On some
                    // Android 14 versions the getter reads another place and always gives false: there it keeps
                    // writing as before.
                    (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
                        reales.efectiva("no_camera") == true)
            } catch (e: Exception) {
                false
            }
            if (!yaDeshabilitada) setCameraDisabled(true)
        }
        if (isKeyguardDisabled()) {
            setKeyguardDisabled(true)
        }
        if (isStatusBarDisabled()) {
            setStatusBarDisabled(true)
        }
        if (isScreenCaptureBlocked()) {
            val yaBloqueada = try {
                dpm.getScreenCaptureDisabled(adminComponent)
            } catch (e: Exception) {
                false
            }
            if (!yaBloqueada) setScreenCaptureBlocked(true)
        }
        if (isNivutLauncherEnabled()) {
            setNivutLauncherEnabled(true, openImmediately = false) // No interrumpir al usuario al re-aplicar políticas
        } else {
            setNivutLauncherComponentEnabled(false)
        }

        // Real OS kiosk. It is ALWAYS re-applied (with the corresponding value), not only when on: the
        // Lock Task whitelist is system state, not a preference of ours, and if it stayed set with the
        // switch off the device would remain pinned with the UI not showing it. See applyKioskLockTask.
        applyKioskLockTask(isKioskLockTaskEnabled())
        org.nivut.app.util.ManagedServiceStarter.syncRunningServices()



        timer.mark("hardware y kiosco")

        // Reinforce the Always-on VPN designation if the VPN restriction is active. DISALLOW_CONFIG_VPN
        // is already re-applied above in the generic loop, but that does not reconfigure the
        // DevicePolicyManager's Always-on itself (a separate system setting Android does not reassign).
        // Without this, if the system lost that setting (OEM reset, etc.) while the preference stays
        // saved as active, the device would have the filter nominally "active" with no real Always-on
        // designation behind it. Since it is also called from WatchdogWorker every 15 min, it also
        // propagates future changes of this block to already provisioned devices.
        //
        // Compared before writing (see reafirmarVpnPermanente). The DISALLOW_CONFIG_VPN restriction
        // itself was already ensured by the loop above.
        if (isRestrictionEnabled(UserManager.DISALLOW_CONFIG_VPN) &&
            !org.nivut.app.provisioning.RomAutoEnroll.isOfflineRomMode()
        ) {
            reafirmarVpnPermanente()
        }

        // Apply the internet-blocking proxy if enabled
        if (isInternetBlocked()) {
            if (!org.nivut.app.util.BootGate.isGateProxyPresent(context)) {
                setInternetBlocked(true)
            }
        } else {
            org.nivut.app.util.BootGate.healStuckProxy(context, "reapplyAllRestrictions")
        }

        timer.mark("vpn y proxy")

        // Hide/suspend Google Play Store if applicable and there is no update/temporary window
        val appController = AppController(context)
        val isPlayUpdateOpen = try {
            org.nivut.app.util.UpdateFlowManager.mustKeepPlayStoreOpen(context) ||
                org.nivut.app.util.PlayStoreSurgicalManager.mustKeepPlayStoreOpen(context)
        } catch (_: Exception) {
            false
        }
        // This block must look at "mdm_install_in_progress". The Watchdog runs every 15 minutes and the
        // update flow lasts up to 10, so they overlapped: the Watchdog suspended Play Store again with the
        // download half done, Android showed "app paused" under the black overlay, the automation found
        // no button, and the screen stayed stuck until the 10-minute watchdog.
        if (!isInstallInProgress && !isTempInstallActive && !isPlayUpdateOpen) {
            if (isPlayStoreOpenNoImagesEffective()) {
                ensurePlayStoreVisibleForOpenMode()
            } else {
                val shouldHidePlayStore = prefs.getBoolean("hide_com.android.vending", false)
                val playStoreHidden = if (shouldHidePlayStore) {
                    try {
                        val yaOculta = try {
                            dpm.isApplicationHidden(adminComponent, "com.android.vending")
                        } catch (_: Exception) {
                            false
                        }
                        if (!yaOculta) {
                            appController.hideApp("com.android.vending", true)
                        } else {
                            true
                        }
                    } catch (e: Exception) {
                        e.printStackTrace()
                        false
                    }
                } else {
                    false
                }
                val shouldSuspendPlayStore = prefs.getBoolean("suspend_com.android.vending", prefs.getBoolean("install_apps_blocked_admin", false))
                if (!playStoreHidden || !shouldSuspendPlayStore) {
                    try {
                        val yaSuspendida = try {
                            appController.isAppSuspended("com.android.vending")
                        } catch (_: Exception) {
                            !shouldSuspendPlayStore
                        }
                        if (yaSuspendida != shouldSuspendPlayStore) {
                            appController.suspendApp("com.android.vending", shouldSuspendPlayStore)
                            android.util.Log.i("PolicyManager", "reapplyAllRestrictions: Google Play Store suspension state applied ($shouldSuspendPlayStore)")
                        }
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }
            }
        }

        timer.mark("suspender Play Store")

        // ── Whitelist: reconcile the forbidden apps ──
        //
        // It goes here, inside the general re-apply: the `hide_<package>` preference was not rebuilt
        // anywhere, so anything that unhid an app left it visible forever while the UI kept showing it as
        // hidden. Whitelist decisions have exactly that failure mode, and `reapplyAllRestrictions` runs
        // every 15 minutes from the Watchdog: without this, a forbidden app reappears at the first reboot
        // and nobody notices.
        //
        // It reconciles (compares and corrects only what differs) instead of ordering: same pattern as
        // AppController.reconcileEmergencySuspend, and what makes it cheap to run every 15 minutes.
        try {
            val corregidas = WhitelistManager(context).reconcileApps()
            if (corregidas > 0) {
                android.util.Log.i("PolicyManager", "Lista blanca: $corregidas app(s) reconciliadas")
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        timer.mark("lista blanca")

        // ── Play store: pause what the store installed and no longer offers ──
        //
        // Same reason as the whitelist above: a pause (suspension) that something undid (a reboot, a
        // restore, the administrator) must come back by itself. It also leaves apps with that access
        // "without web" and rebuilds the kiosk list.
        try {
            PlayStoreManager.reconcile(context)
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "Play store: reconcile failed: ${e.message}")
        }
        if (PrefsHelper.getMdmPrefs(context).getBoolean(KEY_PROFILE_AUTO_BLOCK_WEBVIEW, false)) {
            applyDefaultProfileWebViewBlocks(clearManualUnblocks = false)
        }
        try {
            syncMeteredDataDisabledPackages()
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "Blocked metered data: sync failed: ${e.message}")
        }
        org.nivut.app.service.NivutVpnService.invalidatePerAppInternetCache()

        timer.mark("tiendas")

        // Apply FRP if enabled. Only if not already set by the same route: each call saved the policy AND
        // sent a broadcast to Play Services (two on the old route), every 15 minutes. See frpYaAplicada
        // and PolicyReconciler.frpAlDia.
        if (isFrpEnabled()) {
            val cuentas = frpCuentasFinales(getFrpAccounts(), useDefaultFrp(), true)
            if (!frpYaAplicada(cuentas, reales)) {
                setFrpPolicy(getFrpAccounts(), useDefaultFrp(), true)
            }
        }

        // Reinforce the Samsung Knox reset and flashing hardening after reboot. The generic
        // DISALLOW_FACTORY_RESET was already re-applied above in the loop; this only repeats the
        // Knox-specific part, which is not in that listOf because it is not a UserManager restriction.
        if (isRestrictionEnabled(UserManager.DISALLOW_FACTORY_RESET)) {
            KnoxHardening.setFactoryResetBlocked(context, true)
        }

        timer.mark("FRP y Knox")

        // One-time consumption after resuming if blockPopularRestricted was turned on during suspension
        if (prefs.getBoolean(KEY_POPULAR_NON_KOSHER_PENDING_APPLY, false)) {
            prefs.edit().remove(KEY_POPULAR_NON_KOSHER_PENDING_APPLY).commit()
            if (isBlockPopularRestrictedEnabled()) {
                setBlockPopularRestricted(true)
            }
        }

        // Suspend all installed standalone browsers if the policy is active
        if (areBrowsersSuspended()) {
            setBrowsersSuspended(true, fromWatchdog = prefs.getBoolean("browsers_suspended_by_watchdog", false))
        }

        // Suspend Android System WebView if the policy is active
        if (isSystemWebViewSuspended()) {
            setSystemWebViewSuspended(true)
        }

        timer.mark("navegadores y WebView")

        // Re-apply individual app suspensions (only those explicitly suspended). As above: the app being
        // updated is exempt while the flow lasts, or the Watchdog would suspend it mid-install.
        //
        // Battery: packages are enumerated with ONE call and nothing else. Before, this used
        // `getUserApps`, the DISPLAY list: for each installed app (200-400 counting system ones) it
        // loaded its name from its resources and made 3-4 system calls (has icon? hidden? suspended?)...
        // only to use the package name and `isCritical`. Same apps, same decisions (except that now apps
        // whose name could not be read are included too, which were skipped before). And suspension is read
        // from the flags that already come with the enumeration: if already suspended, it is not asked again.
        val updatingPkgNow = prefs.getString("updating_package", null)
        // Same flags as getUserApps: with MATCH_UNINSTALLED_PACKAGES hidden apps (setApplicationHidden)
        // are included too; without it they do not appear.
        val instaladas = try {
            context.packageManager.getInstalledApplications(PackageManager.MATCH_UNINSTALLED_PACKAGES)
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }
        for (info in instaladas) {
            val pkg = info.packageName
            if (pkg != "com.android.vending" &&
                pkg != updatingPkgNow &&
                !appController.isCritical(pkg)) {
                // Hiding goes FIRST and used to be missing entirely. liftAllForSuspension unhides all apps, and
                // on resume nobody hid them again: `hide_<package>` was not read anywhere except for Play Store. So
                // suspending and resuming left hidden apps visible FOREVER, with the UI saying otherwise.
                //
                // Order matters: hideApp(pkg, true) disables the package, and suspending it afterwards adds
                // nothing; also hideApp(pkg, false) already re-suspends if applicable. So: hide first, and suspend
                // only if it did NOT end up hidden.
                val debeOcultarse = prefs.getBoolean("hide_$pkg", false)
                if (debeOcultarse) {
                    val yaOculta = try {
                        dpm.isApplicationHidden(adminComponent, pkg)
                    } catch (_: Exception) {
                        false
                    }
                    if (!yaOculta) {
                        appController.hideApp(pkg, true)
                    }
                    continue
                }

                val defaultSuspended = AppController.DEFAULT_BLOCKED_PACKAGES.contains(pkg)
                val isIndividuallySuspended = if (!prefs.contains("suspend_$pkg") && defaultSuspended) {
                    true
                } else {
                    prefs.getBoolean("suspend_$pkg", false)
                }
                // If the enumeration flags already say "suspended", it is not asked again: suspendApp would have
                // checked with another system call (isPackageSuspended, which looks at the same flag) and would not
                // have touched the system. The only thing it did in that case was record the `suspend_<package>`
                // preference (matters for DEFAULT_BLOCKED_PACKAGES, which may be suspended without the preference
                // written): that is still done here, and only if missing.
                if (isIndividuallySuspended) {
                    if ((info.flags and AppController.FLAG_SUSPENDED) == 0) {
                        appController.suspendApp(pkg, true)
                    } else if (!appController.isPartialBlockOnly(pkg) &&
                        !prefs.getBoolean("suspend_$pkg", false)
                    ) {
                        prefs.edit().putBoolean("suspend_$pkg", true).apply()
                    }
                }
            }
        }

        timer.mark("app walk")

        // Android Auto stubs. The loop above no longer touches them (they count as critical), but that only
        // prevents hiding them FROM NOW ON. If one was left hidden or suspended from before (e.g. installed
        // with a Nivut version that did not recognize it yet and PackageReceiver hid it), it is undone here.
        // Without this Android Auto sees it as "not installed" and asks to "Download" again.
        try {
            val corregidos = AndroidAutoStubs.asegurarVisibles(context, dpm, adminComponent)
            if (corregidos > 0) {
                android.util.Log.i("PolicyManager", "Android Auto stubs: $corregidos visibility fix(es)")
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // Re-apply install restrictions
        refreshInstallRestriction()

        // Re-apply accessibility service protection. Only if the allowed list is not already "Nivut only"
        // (on Android 13 each call saves device_policies.xml and notifies the whole system).
        if (isAccessibilityProtectionEnabled()) {
            val permitidos = try {
                dpm.getPermittedAccessibilityServices(adminComponent)
            } catch (e: Exception) {
                null
            }
            if (!PolicyReconciler.mismoConjunto(permitidos, listOf(context.packageName))) {
                applyAccessibilityProtection(true)
            }
        }
        timer.mark("install and accessibility")
        if (timer.totalMs() > 30_000L) {
            org.nivut.app.diag.DiagLog.w(
                "reapply",
                "reapplyAllRestrictions exceeded 30 s (${timer.totalMs() / 1000} s). Per block: ${timer.summary()}"
            )
        }
        }
    }

    /**
     * The always-on VPN must be Nivut, without lockdown. Compared before writing: normally it already
     * is, and writing made the system go through the VPN configuration, the log and the Always-on
     * notification every 15 minutes. If the system lost it (manufacturer reset, etc.) it is set again
     * exactly as `setVpnConfigBlocked(true)` did.
     *
     * Side effect of the old write: if the VPN was down, the system also tried to start it
     * (`startAlwaysOnVpn`). That is not lost: `BootReceiver.ensureVpnRunning`, which WatchdogWorker
     * calls right after this function, and the 20 s cycle of WatchdogForegroundService (with a forced
     * retry every 5 min and the tunnel health check) cover it.
     */
    private fun reafirmarVpnPermanente() {
        val actual = try {
            dpm.getAlwaysOnVpnPackage(adminComponent)
        } catch (e: Exception) {
            null
        }
        val lockdown: Boolean? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                dpm.isAlwaysOnVpnLockdownEnabled(adminComponent)
            } catch (e: Exception) {
                null
            }
        } else {
            null
        }
        val lockdownDeseado = isAlwaysOnLockdownWanted()
        if (!PolicyReconciler.vpnPermanenteAlDia(actual, lockdown, context.packageName, lockdownDeseado)) {
            try {
                // lockdown only on profiles that cut internet (full tunnel, with allowed apps in the allowlist).
                // See applyAlwaysOnVpnForCurrentMode.
                applyAlwaysOnVpnForCurrentMode()
                android.util.Log.i("PolicyManager", "Always-on VPN reafirmada (lockdown=$lockdownDeseado) sobre ${context.packageName}")
            } catch (e: Exception) {
                android.util.Log.w("PolicyManager", "Could not configure Always-on VPN: ${e.message}")
            }
        }
        disablePrivateDns()
    }

    /**
     * Is the FRP policy Nivut asks for already set? Reads the same thing `setFrpPolicy` writes: the
     * official API (Android 11+) or, if that does not exist or the ROM does not support it, the Play
     * services restrictions. The decision lives in `PolicyReconciler.frpAlDia`, with tests.
     */
    private fun frpYaAplicada(cuentas: List<String>, reales: RestriccionesReales): Boolean {
        return try {
            val endurecimiento = reales.yaPuesta(UserManager.DISALLOW_FACTORY_RESET) &&
                reales.yaPuesta(UserManager.DISALLOW_SAFE_BOOT)
            val oficial: PolicyReconciler.FrpOficial =
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                    PolicyReconciler.FrpOficial.SinApi
                } else {
                    try {
                        val p = dpm.getFactoryResetProtectionPolicy(adminComponent)
                        if (p == null) {
                            PolicyReconciler.FrpOficial.SinPolitica
                        } else {
                            PolicyReconciler.FrpOficial.Politica(
                                p.isFactoryResetProtectionEnabled,
                                p.factoryResetProtectionAccounts.toSet()
                            )
                        }
                    } catch (e: UnsupportedOperationException) {
                        PolicyReconciler.FrpOficial.NoSoportada
                    }
                }
            val vieja = if (oficial is PolicyReconciler.FrpOficial.SinApi ||
                oficial is PolicyReconciler.FrpOficial.NoSoportada
            ) {
                val b = dpm.getApplicationRestrictions(adminComponent, GOOGLE_PLAY_SERVICES_PACKAGE)
                PolicyReconciler.FrpVieja(
                    cuentasPorClave = LEGACY_FRP_ACCOUNT_KEYS.map { k -> b.getStringArray(k)?.toSet() },
                    habilitada = b.getBoolean("factoryResetProtectionEnabled", false),
                    adminDeshabilitado = b.getBoolean("disableFactoryResetProtectionAdmin", true)
                )
            } else {
                null
            }
            PolicyReconciler.frpAlDia(cuentas.toSet(), endurecimiento, oficial, vieja)
        } catch (e: Exception) {
            // When in doubt, apply: it is the usual write.
            false
        }
    }

    // ─────────────────────────────────────────────
    // TEMPORARY NIVUT SUSPENSION
    //
    // "Suspend" leaves the device exactly as if Nivut were not installed, and turning it off brings
    // everything back as it was.
    //
    // The key to the design is that suspension does NOT delete or change any of the preferences that
    // store the desired configuration. It only lifts the real state in the operating system. Since
    // reapplyAllRestrictions rebuilds everything by reading those same preferences, removing the
    // suspension is simply calling it again: no copy of the previous state needs saving, which is
    // exactly where this kind of function usually breaks (incomplete copy, copy overwritten by
    // another change, copy lost on reboot).
    //
    // That is why `dpm.*` is called directly here instead of this class's setters: the setters write
    // the preference, and that would destroy the configuration to restore later.
    //
    // Scope: EVERYTHING is lifted, including the anti-tampering protections (factory reset block,
    // Knox/flashing, FRP and the Nivut uninstall block). It is a literal suspension. While it lasts,
    // the user can uninstall Nivut or wipe the device with no way back: use it only with the device
    // in view.
    // ─────────────────────────────────────────────

    fun isNivutSuspended(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("nivut_suspended", false)
    }

    fun getNivutSuspendedAt(): Long {
        return PrefsHelper.getMdmPrefs(context).getLong("nivut_suspended_at", 0L)
    }

    fun setNivutSuspended(suspend: Boolean): Boolean = synchronized(suspendLock) {
        val prefs = PrefsHelper.getMdmPrefs(context)
        if (isNivutSuspended() == suspend) return@synchronized true

        return@synchronized try {
            if (suspend) {
                // Cut any update in progress BEFORE releasing policies: otherwise a black screen would remain over
                // a device that no longer has any restriction.
                try {
                    // hasOpenFlow: also a Play Store update (which does not set the install flag while downloading).
                    if (org.nivut.app.util.UpdateFlowManager.hasOpenFlow(context)) {
                        org.nivut.app.util.UpdateFlowManager.forceCleanup(
                            context,
                            org.nivut.app.util.UpdateFlowManager.RESULT_CANCELLED
                        )
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }

                try {
                    TempInstallWindowManager.clearSilent(context, "Nivut suspension")
                } catch (_: Exception) {}

                // The flag goes first: the watchdogs (Foreground every 20 s, Worker every 15 min, BootReceiver)
                // read it so they do not apply anything again while the suspension lasts. If policies were lifted
                // before marking, the watchdog could re-impose them in between and leave the device half way.
                prefs.edit()
                    .putBoolean("nivut_suspended", true)
                    .putLong("nivut_suspended_at", System.currentTimeMillis())
                    .apply()
                liftAllForSuspension()
            } else {
                prefs.edit()
                    .putBoolean("nivut_suspended", false)
                    .remove("nivut_suspended_at")
                    .apply()
                // reapplyAllRestrictions rebuilds EVERYTHING from the preferences (restrictions, hardware,
                // launcher, VPN, FRP, Knox, individual app suspensions and install block).
                reapplyAllRestrictions()
                try {
                    org.nivut.app.receiver.BootReceiver.ensureVpnRunning(context)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
            try {
                org.nivut.app.diag.DiagLog.i(
                    "suspend",
                    if (suspend) "Nivut suspended" else "Nivut resumed"
                )
            } catch (_: Exception) { }
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    /**
     * Lifts the real state in the system without touching any preference. Each step has its own
     * try/catch: a manufacturer rejecting one call cannot leave the device half released.
     */
    private fun liftAllForSuspension() {
        val allRestrictions = (listOf(
            UserManager.DISALLOW_FACTORY_RESET,
            UserManager.DISALLOW_INSTALL_APPS,
            UserManager.DISALLOW_UNINSTALL_APPS,
            UserManager.DISALLOW_DEBUGGING_FEATURES,
            UserManager.DISALLOW_USER_SWITCH,
            UserManager.DISALLOW_MODIFY_ACCOUNTS,
            UserManager.DISALLOW_SAFE_BOOT,
            UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES,
            UserManager.DISALLOW_CONFIG_WIFI,
            UserManager.DISALLOW_NETWORK_RESET,
            "no_config_mobile_networks",
            UserManager.DISALLOW_ADJUST_VOLUME,
            UserManager.DISALLOW_APPS_CONTROL,
            UserManager.DISALLOW_BLUETOOTH,
            UserManager.DISALLOW_BLUETOOTH_SHARING,
            UserManager.DISALLOW_MOUNT_PHYSICAL_MEDIA,
            UserManager.DISALLOW_CONFIG_TETHERING,
            UserManager.DISALLOW_CONFIG_VPN,
            UserManager.DISALLOW_CONFIG_DATE_TIME,
            // This was missing. It is in reapplyAllRestrictions but was not here, so a "suspended" device
            // still could not change language, the opposite of "left as if Nivut were not installed".
            UserManager.DISALLOW_CONFIG_LOCALE
        ) + PROFILE_CREATION_RESTRICTIONS + PolicySpec.EXTRA_RESTRICTIONS.map { it.restriction } + ROM_EXTRA_RESTRICTIONS).distinct()
        // The declarative registry ones are ALWAYS added here, and this is not optional: a restriction that
        // is applied and not lifted turns the suspension into a lie. Adding them from the same list that
        // applies them means the bug cannot recur by oversight.
        // The kiosk is ALWAYS released on suspend: otherwise "left as if Nivut were not installed" would be
        // a lie, since the device could still not open anything outside the whitelist.
        applyKioskLockTask(false)
        // Touch ALWAYS comes back on suspend. A device "without Nivut" that does not respond to a finger is
        // not a device without Nivut. (The screen mode is left as is: it is cosmetic and does not prevent
        // using the device.)
        PrefsHelper.getMdmPrefs(context).edit().putBoolean("nokia_touch_enabled", true).apply()

        allRestrictions.forEach { restriction ->
            try {
                dpm.clearUserRestriction(adminComponent, restriction)
            } catch (e: Exception) {
                android.util.Log.w("PolicyManager", "Could not lift $restriction: ${e.message}")
            }
        }

        // Hardware y pantalla
        safely { dpm.setCameraDisabled(adminComponent, false) }
        safely { dpm.setScreenCaptureDisabled(adminComponent, false) }
        safely { dpm.setStatusBarDisabled(adminComponent, false) }
        safely { dpm.setKeyguardDisabled(adminComponent, false) }

        // Global "block all internet" proxy and BootGate
        safely { org.nivut.app.util.BootGate.release(context, "Nivut suspended") }
        safely { dpm.setRecommendedGlobalProxy(adminComponent, null) }

        // Always-on VPN designated by the MDM
        safely {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                dpm.setAlwaysOnVpnPackage(adminComponent, null, false)
            }
        }

        // Kosher launcher: return the native launcher, disable the component and stop the watermark
        safely { dpm.clearPackagePersistentPreferredActivities(adminComponent, context.packageName) }
        safely { setNivutLauncherComponentEnabled(false) }
        // The "home" entry was just removed, so on resume reapplyAllRestrictions must set it again without
        // asking. It is not a configuration preference (those are not touched here): it is technical state,
        // see reafirmarHomeSiHaceFalta.
        safely { PrefsHelper.getMdmPrefs(context).edit().remove(KEY_HOME_PPA_TS).apply() }
        safely {
            context.stopService(Intent(context, org.nivut.app.service.WatermarkService::class.java))
        }

        // Anti-tampering protections (lifted)
        safely { dpm.setUninstallBlocked(adminComponent, context.packageName, false) }
        applySelfUserControlProtection(false)
        safely { dpm.setPermissionPolicy(adminComponent, DevicePolicyManager.PERMISSION_POLICY_PROMPT) }
        safely { dpm.setPermittedAccessibilityServices(adminComponent, null) }
        safely { clearFrpPolicy() }
        safely { KnoxHardening.setFactoryResetBlocked(context, false) }

        // Cut the network filter
        safely {
            context.stopService(Intent(context, org.nivut.app.service.NivutVpnService::class.java))
        }
        // Per-app blocked mobile data (API 28+): release during suspension
        safely {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                dpm.setMeteredDataDisabledPackages(adminComponent, emptyList())
            }
        }
        safely { org.nivut.app.service.NivutVpnService.invalidatePerAppInternetCache() }

        // Unblock ALL apps: unsuspend in a single call (much faster than one per package) and unhide only
        // those that are hidden.
        try {
            val pm = context.packageManager
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                PackageManager.MATCH_UNINSTALLED_PACKAGES
            } else {
                @Suppress("DEPRECATION")
                PackageManager.GET_UNINSTALLED_PACKAGES
            }
            val packages = pm.getInstalledApplications(flags).map { it.packageName }

            packages.chunked(50).forEach { chunk ->
                safely { dpm.setPackagesSuspended(adminComponent, chunk.toTypedArray(), false) }
            }
            packages.forEach { pkg ->
                try {
                    if (dpm.isApplicationHidden(adminComponent, pkg)) {
                        AppUnhideGuard.unhideSafely(context, dpm, adminComponent, pkg)
                    }
                } catch (e: Exception) {
                    // System packages that do not allow the change: ignored.
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("PolicyManager", "Error unblocking apps for suspension", e)
        }

        android.util.Log.w("PolicyManager", "Nivut SUSPENDED: all restrictions lifted")
    }

    private inline fun safely(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "Suspension step skipped: ${e.message}")
        }
    }

    fun clearAllRestrictions() {
        val restrictions = (listOf(
            UserManager.DISALLOW_FACTORY_RESET,
            UserManager.DISALLOW_INSTALL_APPS,
            UserManager.DISALLOW_UNINSTALL_APPS,
            UserManager.DISALLOW_DEBUGGING_FEATURES,
            UserManager.DISALLOW_USER_SWITCH,
            UserManager.DISALLOW_MODIFY_ACCOUNTS,
            UserManager.DISALLOW_SAFE_BOOT,
            UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES,
            UserManager.DISALLOW_CONFIG_WIFI,
            UserManager.DISALLOW_NETWORK_RESET,
            "no_config_mobile_networks",
            UserManager.DISALLOW_ADJUST_VOLUME,
            UserManager.DISALLOW_APPS_CONTROL,
            UserManager.DISALLOW_BLUETOOTH,
            UserManager.DISALLOW_BLUETOOTH_SHARING,
            UserManager.DISALLOW_MOUNT_PHYSICAL_MEDIA,
            UserManager.DISALLOW_CONFIG_TETHERING,
            UserManager.DISALLOW_CONFIG_VPN,
            // Both were missing. Without the language one, a device on which the language-block switch was
            // turned on is left UNABLE TO CHANGE LANGUAGE forever after the purge, and no app with Device Owner
            // remains that could undo it.
            UserManager.DISALLOW_CONFIG_DATE_TIME,
            UserManager.DISALLOW_CONFIG_LOCALE
        ) + PROFILE_CREATION_RESTRICTIONS + PolicySpec.EXTRA_RESTRICTIONS.map { it.restriction } + ROM_EXTRA_RESTRICTIONS).distinct()
        // As in liftAllForSuspension: the registry ones are added from the SAME list that applies them.
        // A restriction the purge does not clear leaves the device WORSE than before installing Nivut, with
        // no Device Owner app that could undo it.

        try {
            TempInstallWindowManager.clearSilent(context, "full purge")
        } catch (_: Exception) {}

        // FIRST OF ALL. A purged device left in Lock Task cannot open any app outside the list, and there is
        // NO Device Owner app left that could release it: it would be unusable forever. Same mistake as the
        // language one, but worse. It goes first in case something fails further below.
        applyKioskLockTask(false)
        // As above, for a stronger reason: after the purge no Device Owner app remains that could restore
        // touch or exit keypad mode.
        PrefsHelper.getMdmPrefs(context).edit()
            .putBoolean("nokia_touch_enabled", true)
            .putBoolean("nokia_keypad_mode", false)
            .apply()

        restrictions.forEach { restriction ->
            try {
                dpm.clearUserRestriction(adminComponent, restriction)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        // Allow uninstall, user control and permission policy after the purge
        try {
            dpm.setUninstallBlocked(adminComponent, context.packageName, false)
        } catch (e: Exception) {
            e.printStackTrace()
        }
        applySelfUserControlProtection(false)
        safely { dpm.setPermissionPolicy(adminComponent, DevicePolicyManager.PERMISSION_POLICY_PROMPT) }

        // Allow other accessibility services after the purge
        try {
            dpm.setPermittedAccessibilityServices(adminComponent, null)
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // Reset hardware
        setCameraDisabled(false)
        setKeyguardDisabled(false)
        setStatusBarDisabled(false)
        setScreenCaptureBlocked(false)
        setNivutLauncherEnabled(false, openImmediately = false)


        // Limpiar proxy global y BootGate
        try {
            org.nivut.app.util.BootGate.cancelSafetyAlarm(context)
        } catch (e: Exception) { }
        safely { org.nivut.app.util.BootGate.release(context, "purga total") }
        safely { dpm.setRecommendedGlobalProxy(adminComponent, null) }
        setInternetBlocked(false)

        clearFrpPolicy()

        // Limpiar endurecimiento Knox (Samsung)
        KnoxHardening.setFactoryResetBlocked(context, false)
        setSettingsEvasionEnabled(false)

        // Habilitar Google Play Store
        try {
            dpm.setPackagesSuspended(adminComponent, arrayOf("com.android.vending"), false)
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // Reactivar navegadores
        setBrowsersSuspended(false)

        // Reactivar Android System WebView
        setSystemWebViewSuspended(false)

        // Clear all WebView restrictions and inherited image-blocking preferences
        WebViewBlockManager.clearAll(context)
        try {
            context.deleteSharedPreferences("image_block_prefs")
        } catch (_: Exception) {}

        // Detener servicio VPN
        try {
            val vpnIntent = Intent(context, org.nivut.app.service.NivutVpnService::class.java)
            context.stopService(vpnIntent)
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // This was missing entirely: the purge only unsuspended Play Store, browsers and WebView, so every
        // app suspended one by one from the admin tool stayed SUSPENDED after Nivut was gone, and since the
        // preferences are cleared below, even the list of which ones was lost. The code is the same as
        // liftAllForSuspension already uses; the only reason it was not here is that the two functions
        // were written separately.
        //
        // It goes AFTER everything else and BEFORE clearing the preferences, on purpose: step 1 of
        // executeFullPurge re-suspends apps when unhiding them (hideApp(pkg,false) suspends again if
        // suspend_<package> exists), so this must be the last thing touching suspension.
        try {
            val pm = context.packageManager
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                PackageManager.MATCH_UNINSTALLED_PACKAGES
            } else {
                @Suppress("DEPRECATION")
                PackageManager.GET_UNINSTALLED_PACKAGES
            }
            val packages = pm.getInstalledApplications(flags).map { it.packageName }
            // In batches of 50: setPackagesSuspended with huge lists can fail entirely.
            packages.chunked(50).forEach { chunk ->
                try {
                    dpm.setPackagesSuspended(adminComponent, chunk.toTypedArray(), false)
                } catch (e: Exception) {
                    android.util.Log.w("PolicyManager", "Purge: could not release a batch: ${e.message}")
                }
            }
            // And unhide whatever was left hidden. executeFullPurge already does it in its step 1, but this
            // is the safety net: if that step failed for some app, a hidden app is a DISABLED app, the worst
            // thing to leave on a device we no longer control.
            packages.forEach { pkg ->
                try {
                    if (dpm.isApplicationHidden(adminComponent, pkg)) {
                        AppUnhideGuard.unhideSafely(context, dpm, adminComponent, pkg)
                    }
                } catch (e: Exception) {
                    // System packages that do not allow the change: ignored.
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("PolicyManager", "Purga: error liberando apps", e)
        }

        // Release the Always-on VPN designation, as liftAllForSuspension does. Otherwise the system keeps
        // Nivut recorded as the permanent VPN of a package that no longer applies any policy.
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                dpm.setAlwaysOnVpnPackage(adminComponent, null, false)
            }
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "Purge: could not clear Always-on VPN: ${e.message}")
        }

        // Per-app blocked mobile data (API 28+): release on purge/revocation
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                dpm.setMeteredDataDisabledPackages(adminComponent, emptyList())
            }
        } catch (e: Exception) {
            android.util.Log.w("PolicyManager", "Purge: could not clear blocked metered data: ${e.message}")
        }


        // Clear local preferences synchronously before resetting in-memory tries (including the
        // suspension flag: after the purge there is no policy left to suspend)
        PrefsHelper.getMdmPrefs(context).edit().clear().commit()

        try {
            org.nivut.app.NivutApplication.domainRuleManager.loadRules()
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // The whitelist Trie lives in static memory, so deleting the preferences does not empty it. Without
        // this, "revoke permissions" (which calls here without uninstalling) would leave the strict filter
        // applying over a configuration that no longer exists on disk.
        try {
            WhitelistManager(context).reload()
        } catch (e: Exception) {
            e.printStackTrace()
        }
        try {
            org.nivut.app.service.NivutVpnService.invalidatePerAppInternetCache()
        } catch (_: Exception) { }
    }

    private fun getInstalledBrowserPackages(): Set<String> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com"))
        val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        }
        return list.map { it.activityInfo.packageName }
            .filterNot { it == context.packageName }
            .toSet()
    }

    fun getBrowserPackagesForReconcile(): Set<String> =
        (getInstalledBrowserPackages() + KNOWN_BROWSER_PACKAGES).toSet()

    fun suspendAllKnownBrowsers(suspend: Boolean) {
        val pm = context.packageManager
        val dynamicBrowsers = getInstalledBrowserPackages()
        // The installed ones, with their flags: the PackageInfo was already requested to know if they were.
        val instalados = LinkedHashMap<String, Int>()
        for (pkg in (dynamicBrowsers + KNOWN_BROWSER_PACKAGES)) {
            if (pkg in instalados) continue
            try {
                instalados[pkg] = pm.getPackageInfo(pkg, 0).applicationInfo?.flags ?: 0
            } catch (e: Exception) {
                // Not installed (or hidden): not sent, as before.
            }
        }

        // On suspend, only those the system does not have suspended yet. See PolicyReconciler.paquetesAMandar.
        val aMandar = PolicyReconciler.paquetesAMandar(instalados, suspend, AppController.FLAG_SUSPENDED)
        if (aMandar.isNotEmpty()) {
            try {
                dpm.setPackagesSuspended(adminComponent, aMandar.toTypedArray(), suspend)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    @JvmOverloads
    fun setBrowsersSuspended(suspend: Boolean, fromWatchdog: Boolean = false): Boolean {
        val prefs = PrefsHelper.getMdmPrefs(context)
        if (!fromWatchdog) {
            prefs.edit().remove("browsers_suspended_by_watchdog").apply()
        }
        if (deferIfSuspended("browsers_suspended", suspend)) return true
        return try {
            suspendAllKnownBrowsers(suspend)
            prefs.edit().putBoolean("browsers_suspended", suspend).apply()
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun areBrowsersSuspended(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("browsers_suspended", false)
    }

    fun setSystemWebViewSuspended(suspend: Boolean): Boolean {
        val packages = listOf("com.google.android.webview", "com.android.webview")
        val pm = context.packageManager
        val instalados = LinkedHashMap<String, Int>()
        for (pkg in packages) {
            try {
                instalados[pkg] = pm.getPackageInfo(pkg, 0).applicationInfo?.flags ?: 0
            } catch (e: Exception) {
                // No instalado.
            }
        }
        if (instalados.isEmpty()) return false
        if (deferIfSuspended("system_webview_suspended", suspend)) return true
        return try {
            // On suspend, only what is not yet suspended. See PolicyReconciler.paquetesAMandar.
            val aMandar = PolicyReconciler.paquetesAMandar(instalados, suspend, AppController.FLAG_SUSPENDED)
            if (aMandar.isNotEmpty()) {
                dpm.setPackagesSuspended(adminComponent, aMandar.toTypedArray(), suspend)
            }
            PrefsHelper.getMdmPrefs(context).edit().putBoolean("system_webview_suspended", suspend).apply()
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun isSystemWebViewSuspended(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("system_webview_suspended", false)
    }

    fun isBlockPopularRestrictedEnabled(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("block_popular_restricted", false)
    }

    fun setBlockPopularRestricted(block: Boolean): Boolean {
        val prefs = PrefsHelper.getMdmPrefs(context)
        if (block && isNivutSuspended()) {
            prefs.edit()
                .putBoolean("block_popular_restricted", true)
                .putBoolean(KEY_POPULAR_NON_KOSHER_PENDING_APPLY, true)
                .apply()
            android.util.Log.i("PolicyManager", "Nivut suspended: 'block_popular_non_kosher' pending, applied on resume")
            return true
        }
        if (!block) {
            prefs.edit().remove(KEY_POPULAR_NON_KOSHER_PENDING_APPLY).apply()
        }
        prefs.edit().putBoolean("block_popular_restricted", block).apply()
        return try {
            val appController = AppController(context)
            val pm = context.packageManager
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                PackageManager.MATCH_UNINSTALLED_PACKAGES
            } else {
                @Suppress("DEPRECATION")
                PackageManager.GET_UNINSTALLED_PACKAGES
            }
            val installedApps = pm.getInstalledApplications(flags)
            val restrictedApps = installedApps.filter { app ->
                PopularRestrictedApps.isPopularRestricted(app.packageName) &&
                !appController.isCritical(app.packageName)
            }

            if (block) {
                for (app in restrictedApps) {
                    // Make sure it is not suspended before trying to hide it
                    try {
                        dpm.setPackagesSuspended(adminComponent, arrayOf(app.packageName), false)
                    } catch (e: Exception) { }
                    prefs.edit().putBoolean("suspend_${app.packageName}", false).apply()

                    // Hide right away; if the OEM rejects hiding the system package, suspend it
                    if (!appController.hideApp(app.packageName, true)) {
                        appController.suspendApp(app.packageName, true)
                    }
                }
            } else {
                val browsersAreSuspended = areBrowsersSuspended()
                val browserPkgs = if (browsersAreSuspended) getBrowserPackagesForReconcile() else emptySet()
                for (app in restrictedApps) {
                    appController.hideApp(app.packageName, false)
                    if (browsersAreSuspended && app.packageName in browserPkgs) {
                        try {
                            dpm.setPackagesSuspended(adminComponent, arrayOf(app.packageName), true)
                        } catch (_: Exception) { }
                        continue
                    }
                    try {
                        dpm.setPackagesSuspended(adminComponent, arrayOf(app.packageName), false)
                    } catch (e: Exception) { }
                    prefs.edit().putBoolean("suspend_${app.packageName}", false).apply()
                }
            }
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    // ─────────────────────────────────────────────
    // FACTORY RESET PROTECTION (FRP)
    // ─────────────────────────────────────────────
    /**
     * The accounts `setFrpPolicy` will set. Separated so `reapplyAllRestrictions` compares against
     * EXACTLY the same list that would be written.
     */
    private fun frpCuentasFinales(accountsList: List<String>, useDefault: Boolean, enabled: Boolean): List<String> =
        if (useDefault && enabled) {
            org.nivut.app.util.Constants.getDefaultFrpAccounts()
        } else {
            accountsList.map { it.trim() }.filter { it.isNotEmpty() }
        }

    fun setFrpPolicy(accountsList: List<String>, useDefault: Boolean, enabled: Boolean): Boolean {
        return try {
            val finalAccounts = frpCuentasFinales(accountsList, useDefault, enabled)

            // If enabled but not using default and the account list is empty, we cannot configure it
            if (enabled && !useDefault && finalAccounts.isEmpty()) {
                return false
            }

            if (enabled && isNivutSuspended()) {
                PrefsHelper.getMdmPrefs(context).edit()
                    .putBoolean("frp_enabled", true)
                    .putBoolean("frp_use_default", useDefault)
                    .putStringSet("frp_accounts", accountsList.toSet())
                    .apply()
                android.util.Log.i("PolicyManager", "Nivut suspended: FRP saved, applied on resume")
                return true
            }

            var success = false

            // 1. Try the official Android 11+ API
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    applyOfficialFrpPolicy(finalAccounts, enabled)
                    success = true
                } catch (e: Exception) {
                    e.printStackTrace()
                    // If it fails (e.g. the ROM lacks the service), try the fallback
                }
            }

            // 2. Fall back to GMS restrictions if the official API failed or Android < 11
            if (!success) {
                try {
                    applyLegacyFrpPolicy(finalAccounts, enabled)
                    success = true
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }

            if (success) {
                setLegacyFrpHardening(enabled)

                val prefs = PrefsHelper.getMdmPrefs(context)
                prefs.edit()
                    .putBoolean("frp_enabled", enabled)
                    .putBoolean("frp_use_default", useDefault)
                    .putStringSet("frp_accounts", accountsList.toSet())
                    .apply()
            }
            success
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    private fun applyOfficialFrpPolicy(accounts: List<String>, enabled: Boolean) {
        if (enabled && accounts.isNotEmpty()) {
            val policy = android.app.admin.FactoryResetProtectionPolicy.Builder()
                .setFactoryResetProtectionAccounts(accounts)
                .setFactoryResetProtectionEnabled(true)
                .build()
            dpm.setFactoryResetProtectionPolicy(adminComponent, policy)
        } else {
            dpm.setFactoryResetProtectionPolicy(adminComponent, null)
        }
    }

    private fun applyLegacyFrpPolicy(accounts: List<String>, enabled: Boolean) {
        val bundle = try {
            dpm.getApplicationRestrictions(adminComponent, GOOGLE_PLAY_SERVICES_PACKAGE)
        } catch (e: Exception) {
            Bundle()
        }

        if (enabled && accounts.isNotEmpty()) {
            val accountsArray = accounts.toTypedArray()
            LEGACY_FRP_ACCOUNT_KEYS.forEach { key ->
                bundle.putStringArray(key, accountsArray)
            }
            bundle.putBoolean("factoryResetProtectionEnabled", true)
            bundle.putBoolean("disableFactoryResetProtectionAdmin", false)
        } else {
            LEGACY_FRP_ACCOUNT_KEYS.forEach { key ->
                bundle.remove(key)
            }
            bundle.putBoolean("factoryResetProtectionEnabled", false)
            bundle.putBoolean("disableFactoryResetProtectionAdmin", true)
        }

        dpm.setApplicationRestrictions(adminComponent, GOOGLE_PLAY_SERVICES_PACKAGE, bundle)
        notifyLegacyFrpChanged()
    }

    private fun clearFrpPolicy() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                dpm.setFactoryResetProtectionPolicy(adminComponent, null)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        try {
            applyLegacyFrpPolicy(emptyList(), false)
        } catch (e: Exception) {
            e.printStackTrace()
        }
        try {
            setLegacyFrpHardening(false)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun notifyLegacyFrpChanged() {
        val intent = Intent(FRP_CONFIG_CHANGED_ACTION).apply {
            setPackage(GOOGLE_PLAY_SERVICES_PACKAGE)
        }
        context.sendBroadcast(intent)
    }

    private fun setLegacyFrpHardening(enabled: Boolean) {
        listOf(
            UserManager.DISALLOW_FACTORY_RESET,
            UserManager.DISALLOW_SAFE_BOOT
        ).forEach { restriction ->
            try {
                if (enabled) {
                    dpm.addUserRestriction(adminComponent, restriction)
                } else if (!isRestrictionEnabled(restriction)) {
                    dpm.clearUserRestriction(adminComponent, restriction)
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun isFrpEnabled(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("frp_enabled", false)
    }

    fun useDefaultFrp(): Boolean {
        return PrefsHelper.getMdmPrefs(context).getBoolean("frp_use_default", true)
    }

    fun getFrpAccounts(): List<String> {
        val set = PrefsHelper.getMdmPrefs(context).getStringSet("frp_accounts", null)
        return if (set != null && set.isNotEmpty()) {
            set.toList()
        } else {
            emptyList()
        }
    }
}

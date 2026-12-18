package org.nivut.app.provisioning

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.os.UserManager
import org.nivut.app.NivutApplication
import org.nivut.app.diag.DiagLog
import org.nivut.app.mdm.EnrollmentProfiles
import org.nivut.app.mdm.PolicyManager
import org.nivut.app.security.PinManager
import org.nivut.app.util.PrefsHelper
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Nivut ROM integration (e.g. offline media players or phones with the APK in `/system/priv-app/`).
 *
 * It activates **only** when the marker files injected in the `/system` partition exist
 * (`/system/etc/nivut/rom_autoenroll` and optionally `/system/etc/nivut/rom_pin_seed`), so on
 * devices installed normally through ADB/QR it changes nothing.
 */
object RomAutoEnroll {
    const val MARKER = "/system/etc/nivut/rom_autoenroll"
    const val PIN_SEED_FILE = "/system/etc/nivut/rom_pin_seed"
    const val MODE_M36_OFFLINE = "m36_kosher_offline"
    private const val KEY_ROM_ENROLLED_MODE = "rom_autoenroll_applied_mode"

    /** Maximum time to wait for `dpm set-device-owner` to complete after `onEnabled`. */
    private const val DO_WAIT_MS = 30_000L
    private const val DO_POLL_MS = 250L
    private val esperando = AtomicBoolean(false)

    @Volatile
    private var cachedRomMode: String? = null

    @Volatile
    private var romModeChecked = false

    /**
     * Parses a pre-hashed PIN seed in the format `sha256:<saltB64>:<hashB64>`.
     * Ignores empty lines and `#` comments. Returns `Pair(saltB64, hashB64)`, or `null` if invalid.
     */
    internal fun parsePinSeed(raw: String?): Pair<String, String>? {
        if (raw.isNullOrBlank()) return null
        val line = raw.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            ?: return null
        val parts = line.split(":")
        if (parts.size != 3) return null
        if (!parts[0].equals("sha256", ignoreCase = true)) return null
        val saltB64 = parts[1].trim()
        val hashB64 = parts[2].trim()
        if (saltB64.isEmpty() || hashB64.isEmpty()) return null
        return saltB64 to hashB64
    }

    internal fun isOfflineModeValue(mode: String?): Boolean =
        mode?.trim().equals(MODE_M36_OFFLINE, ignoreCase = true)

    internal val OMITTED_INSTALL_RESTRICTIONS: Set<String> = setOf(
        UserManager.DISALLOW_INSTALL_APPS,
        UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES,
        "no_install_unknown_sources_globally"
    )

    internal val ANDROID_13_WIFI_RESTRICTIONS: List<String> = listOf(
        "no_add_wifi_config",
        "no_change_wifi_state",
        "no_wifi_direct"
    )

    /**
     * Exact DPM restrictions that ROM mode applies when provisioning: the active ones of
     * profiles 1/2 (`PROFILE_NO_INTERNET`/`PROFILE_SELECTED_APPS`) without the app/APK install
     * restrictions, plus a full Wi-Fi block in offline mode only.
     */
    internal fun targetRomRestrictions(
        offlineMode: Boolean,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): List<String> {
        val base = EnrollmentProfiles.byId(EnrollmentProfiles.PROFILE_NO_INTERNET)
            ?.restrictions
            ?.filterValues { it }
            ?.keys
            ?.filterNot { it in OMITTED_INSTALL_RESTRICTIONS }
            // ROM mode keeps its own restriction set: tethering is applied by the profile
            // chosen later (profiles 1/2 block it).
            ?.filterNot { it == UserManager.DISALLOW_CONFIG_TETHERING }
            ?: emptyList()

        return buildList {
            if (UserManager.DISALLOW_FACTORY_RESET in base) {
                add(UserManager.DISALLOW_FACTORY_RESET)
            }
            base.forEach { r ->
                if (r != UserManager.DISALLOW_FACTORY_RESET) add(r)
            }
            if (offlineMode) {
                add(UserManager.DISALLOW_CONFIG_WIFI)
                if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
                    addAll(ANDROID_13_WIFI_RESTRICTIONS)
                }
            }
        }.distinct()
    }

    fun readRomMode(): String? {
        if (romModeChecked) return cachedRomMode
        val mode = try {
            val f = File(MARKER)
            if (f.isFile) f.readText().trim().ifEmpty { null } else null
        } catch (_: Throwable) {
            null
        }
        cachedRomMode = mode
        romModeChecked = true
        return mode
    }

    fun isRomBuild(): Boolean = readRomMode() != null

    fun isOfflineRomMode(): Boolean = isOfflineModeValue(readRomMode())

    /**
     * If the ROM ships `/system/etc/nivut/rom_pin_seed` and no PIN is stored in `/data` yet,
     * pre-seeds the hash+salt so the initial admin PIN works without a creation wizard and
     * returns to the same PIN after a factory reset.
     */
    fun seedPinIfNeeded(context: Context): Boolean {
        return try {
            val appCtx = context.applicationContext
            if (!NivutApplication.isStorageUnlocked(appCtx)) return false
            val f = File(PIN_SEED_FILE)
            if (!f.isFile) return false
            val (saltB64, hashB64) = parsePinSeed(f.readText()) ?: return false
            PinManager.seedPrehashedAdminPinIfAbsent(appCtx, hashB64 = hashB64, saltB64 = saltB64)
        } catch (t: Throwable) {
            android.util.Log.w("RomAutoEnroll", "seedPinIfNeeded failed: ${t.message}")
            false
        }
    }

    fun applyIfNeeded(context: Context, origen: String) {
        try {
            val appCtx = context.applicationContext
            seedPinIfNeeded(appCtx)
            if (!isRomBuild()) return
            if (!NivutApplication.isStorageUnlocked(appCtx)) return
            if (PrefsHelper.getMdmPrefs(appCtx).getBoolean("nivut_purged", false)) return

            val dpm = appCtx.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            if (!dpm.isDeviceOwnerApp(appCtx.packageName)) {
                esperarDeviceOwner(appCtx, origen)
                return
            }
            Thread({
                aplicar(appCtx, origen)
            }, "nivut-rom-apply").apply { isDaemon = false }.start()
        } catch (t: Throwable) {
            android.util.Log.e("RomAutoEnroll", "[$origen] failed: ${t.message}", t)
        }
    }

    private fun esperarDeviceOwner(appCtx: Context, origen: String) {
        if (!esperando.compareAndSet(false, true)) return
        Thread({
            try {
                val dpm = appCtx.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
                val limite = SystemClock.elapsedRealtime() + DO_WAIT_MS
                var esDeviceOwner = false
                while (!esDeviceOwner && SystemClock.elapsedRealtime() < limite) {
                    esDeviceOwner = try {
                        dpm.isDeviceOwnerApp(appCtx.packageName)
                    } catch (_: Throwable) {
                        false
                    }
                    if (!esDeviceOwner) Thread.sleep(DO_POLL_MS)
                }
                if (esDeviceOwner) {
                    aplicar(appCtx, "$origen, tras esperar DO")
                }
            } catch (t: Throwable) {
                android.util.Log.e("RomAutoEnroll", "[$origen] DO wait failed: ${t.message}", t)
            } finally {
                esperando.set(false)
            }
        }, "nivut-rom-espera-do").apply { isDaemon = false }.start()
    }

    private fun aplicar(appCtx: Context, origen: String) {
        try {
            seedPinIfNeeded(appCtx)
            val mode = readRomMode() ?: return
            val offline = isOfflineModeValue(mode)
            val pm = PolicyManager(appCtx)
            val prefs = PrefsHelper.getMdmPrefs(appCtx)

            val yaEnrolado = prefs.getString(KEY_ROM_ENROLLED_MODE, null)
            if (yaEnrolado.isNullOrEmpty()) {
                val nucleoMs = pm.applyCriticalCoreNow(offlineMode = offline)
                try {
                    DiagLog.i("rom", "ROM critical core applied in $nucleoMs ms [$origen]")
                } catch (_: Throwable) {}

                if (offline) {
                    pm.applyOfflineRomDefaultsNow()
                } else {
                    pm.ensureInitialAutoProvisioning(activateVpnBlock = true)
                    pm.reapplyAllRestrictions()
                }
                prefs.edit().putString(KEY_ROM_ENROLLED_MODE, mode).commit()
                android.util.Log.i("RomAutoEnroll", "[$origen] Blindaje ROM inicial aplicado (modo=$mode)")
            } else {
                pm.autoGrantDeclaredPermissions()
                if (!offline) {
                    pm.ensureInitialAutoProvisioning(activateVpnBlock = true)
                }
                pm.reapplyAllRestrictions()
            }
        } catch (t: Throwable) {
            android.util.Log.e("RomAutoEnroll", "[$origen] apply failed: ${t.message}", t)
        }
    }
}

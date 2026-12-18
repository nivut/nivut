package org.nivut.app.util

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.os.UserManager
import android.util.Log
import org.nivut.app.R
import org.nivut.app.mdm.PlayStoreManager
import org.nivut.app.mdm.PolicyManager
import org.nivut.app.mdm.UpdateRoutePlanner
import org.nivut.app.mdm.UpdateStepLog
import org.nivut.app.receiver.NivutAdminReceiver
import org.nivut.app.receiver.PackageReceiver
import org.nivut.app.service.NivutAccessibilityService

/**
 * Single control point of the "update an app through Google Play with the screen covered" flow.
 *
 * Rules of this file:
 *
 *  1. EVERY start goes through [start] and EVERY exit through [finish]. There is no other valid
 *     way to touch "mdm_install_in_progress".
 *  2. [finish] is idempotent and always removes the overlay, even if the flow is already marked
 *     finished. It is the safety net against stuck screens.
 *  3. Preferences are cleared BEFORE sending HOME. The other way round there was a real race: the
 *     launcher's accessibility event arrived with "mdm_install_in_progress" still true and the
 *     service relaunched Play Store, leaving the user in a loop.
 *  4. The watchdog alarm is cancelled only once the restrictions are restored, not before: if the
 *     process dies in the middle, the alarm remains the only guarantee that the device is not left
 *     unlocked.
 *  5. Nivut has a single route: Google Play driven by Accessibility. The constants
 *     ROUTE_HOSTED/PREF_* of UpdateRoutePlanner remain for stored-state compatibility.
 *  6. The effective route lives in KEY_ROUTE and governs EVERYTHING that touches the screen: the
 *     black overlay, the Accessibility ticker, the Play Store relaunch and going HOME at the end.
 *  7. Every decision leaves a STEP with its time in KEY_STEPS (`UpdateStepLog`): it shows live on
 *     the black screen and whole in the admin view, and is kept until the next update.
 *  8. With the phone LOCKED the screen is not covered: the overlay is an accessibility window and
 *     sits ABOVE the keyguard and the navigation bar, so the user could not unlock and Google Play
 *     (open behind the keyguard) would never be seen. Instead it waits for the unlock (see
 *     NivutAccessibilityService.scanAndAct) with a notice on the lock screen.
 *  9. finish ALWAYS runs on the main thread. Some closes arrive from background threads (the
 *     store route, the WatchdogWorker): serializing them on one thread is what makes the
 *     `finishing` flag below safe.
 */
object UpdateFlowManager {

    private const val TAG = "Nivut_Update"
    const val PKG_PLAY_STORE = "com.android.vending"

    // ── Claves de SharedPreferences ──
    const val KEY_PKG = "updating_package"
    const val KEY_IN_PROGRESS = "mdm_install_in_progress"
    const val KEY_STAGE = "update_flow_stage"
    const val KEY_DETAIL = "update_flow_detail"
    const val KEY_STARTED_AT = "update_flow_started_at"
    const val KEY_SOURCE = "update_flow_source"
    const val KEY_CANCELABLE = "update_flow_cancelable"
    const val KEY_BASE_VERSION = "update_flow_base_version"
    const val KEY_LAST_RESULT = "update_flow_last_result"
    const val KEY_LAST_RESULT_AT = "update_flow_last_result_at"
    const val KEY_LAST_RESULT_PKG = "update_flow_last_result_pkg"
    const val KEY_DEBUG_LABELS = "update_flow_debug_labels"

    /**
     * Human-readable reason of the last close. It makes the difference between "could not update"
     * (useless) and "180 MB of free space missing" (which the owner can fix). Published to the admin view.
     */
    const val KEY_LAST_RESULT_REASON = "update_flow_last_result_reason"
    /** Free space measured at the last pre-check, in MB. */
    const val KEY_LAST_FREE_MB = "update_flow_last_free_mb"

    /** Effective route: ROUTE_PLAY_STORE, ROUTE_HOSTED or "" (still choosing). */
    const val KEY_ROUTE = "update_flow_route"
    /** What the admin requested: auto / play / hosted. */
    const val KEY_ROUTE_PREF = "update_flow_route_pref"
    /** Why that route was chosen. */
    const val KEY_ROUTE_WHY = "update_flow_route_why"
    /** Step-by-step log (UpdateStepLog format). Survives the close. */
    const val KEY_STEPS = "update_flow_steps"
    /** Percentage of the download in progress, or -1. */
    const val KEY_PROGRESS = "update_flow_progress"
    /** Who installed the app being updated (Play Store, the Store, ADB...). */
    const val KEY_INSTALLER = "update_flow_installer"
    const val KEY_BASE_VERSION_NAME = "update_flow_base_version_name"
    /** Version the app ended with when the last flow closed. */
    const val KEY_VERSION_AFTER = "update_flow_version_after"

    // ── THE SAME FLOW, TO INSTALL FROM THE PLAY STORE ──
    //
    // The Nivut store installs a NEW app through Google Play "with the screen covered, with the exact
    // same update system". So there is no second flow: it is this one, with a MODE. All that changes
    // with MODE_INSTALL:
    //   - the package does NOT have to be installed at start (and "already installed" is the success,
    //     instead of "versionCode changed");
    //   - it always goes through Google Play (the Nivut Store copy serves to update what is already
    //     there, not to install new apps);
    //   - the texts say "install" instead of "update".
    // Everything else (black screen, restrictions lifted ONLY for that package, Accessibility watch,
    // 10-minute watchdog, single close in finish) is literally the same code.
    /** Mode of the open flow: [MODE_UPDATE] (default, also if the key is missing) or [MODE_INSTALL]. */
    const val KEY_MODE = "update_flow_mode"
    /** Mode of the last closed flow (so the admin view says "install" and not "update"). */
    const val KEY_LAST_MODE = "update_flow_last_mode"
    /**
     * Display name of the app being installed. An app not yet installed has no label in the system:
     * `appLabel` returned the package name ("com.waze") on the black screen. It is stored together with
     * the package it belongs to.
     */
    const val KEY_LABEL = "update_flow_label"
    const val KEY_LABEL_PKG = "update_flow_label_pkg"
    const val MODE_UPDATE = "update"
    const val MODE_INSTALL = "install"

    // ── Rutas ──
    const val ROUTE_PLAY_STORE = UpdateRoutePlanner.ROUTE_PLAY_STORE
    const val ROUTE_HOSTED = UpdateRoutePlanner.ROUTE_HOSTED

    // ── Stages ── (the texts live in UpdateRoutePlanner, which is pure and has tests)
    const val STAGE_IDLE = UpdateRoutePlanner.STAGE_IDLE
    const val STAGE_PREPARING = UpdateRoutePlanner.STAGE_PREPARING
    const val STAGE_CHOOSING_ROUTE = UpdateRoutePlanner.STAGE_CHOOSING_ROUTE
    const val STAGE_OPENING_STORE = UpdateRoutePlanner.STAGE_OPENING_STORE
    const val STAGE_WAITING_STORE = UpdateRoutePlanner.STAGE_WAITING_STORE
    const val STAGE_WAITING_UNLOCK = UpdateRoutePlanner.STAGE_WAITING_UNLOCK
    const val STAGE_LOOKING_BUTTON = UpdateRoutePlanner.STAGE_LOOKING_BUTTON
    const val STAGE_CONFIRMING = UpdateRoutePlanner.STAGE_CONFIRMING
    const val STAGE_QUEUED = UpdateRoutePlanner.STAGE_QUEUED
    const val STAGE_DOWNLOADING = UpdateRoutePlanner.STAGE_DOWNLOADING
    const val STAGE_INSTALLING = UpdateRoutePlanner.STAGE_INSTALLING
    const val STAGE_HOSTED_DOWNLOADING = UpdateRoutePlanner.STAGE_HOSTED_DOWNLOADING
    const val STAGE_HOSTED_VERIFYING = UpdateRoutePlanner.STAGE_HOSTED_VERIFYING
    const val STAGE_HOSTED_INSTALLING = UpdateRoutePlanner.STAGE_HOSTED_INSTALLING
    const val STAGE_FINISHING = UpdateRoutePlanner.STAGE_FINISHING

    // ── Resultados ──
    const val RESULT_UPDATED = UpdateRoutePlanner.RESULT_UPDATED
    const val RESULT_UP_TO_DATE = UpdateRoutePlanner.RESULT_UP_TO_DATE
    const val RESULT_CANCELLED = UpdateRoutePlanner.RESULT_CANCELLED
    const val RESULT_TIMEOUT = UpdateRoutePlanner.RESULT_TIMEOUT
    const val RESULT_ERROR = UpdateRoutePlanner.RESULT_ERROR

    // Results added later. Before, ALL these cases ended as RESULT_UP_TO_DATE ("the app is already up to
    // date") or a generic RESULT_ERROR. Both are lies and both make the owner look for the problem in the
    // wrong place: the "I update and nothing happens" symptom was, measured on the device, lack of space.
    /** Not enough storage space on the device. */
    const val RESULT_NO_SPACE = UpdateRoutePlanner.RESULT_NO_SPACE
    /** Play Store asks to sign in: the device has no Google account. */
    const val RESULT_NEEDS_ACCOUNT = UpdateRoutePlanner.RESULT_NEEDS_ACCOUNT
    /** The listing does not exist, or Play Store says the app is not compatible. */
    const val RESULT_NOT_AVAILABLE = UpdateRoutePlanner.RESULT_NOT_AVAILABLE
    /** Network or Play Store server error. */
    const val RESULT_STORE_ERROR = UpdateRoutePlanner.RESULT_STORE_ERROR

    // ──────────────────────────────────────────────
    // Free space check
    //
    // The cheapest and most useful check: it is done BEFORE covering the screen and before lifting any
    // restriction, so when space is missing the device does not even enter the flow: the admin view gets
    // the exact reason and the user never sees a black screen they cannot remove. Play Store DOES show
    // its own "free up space" dialog, but the flow's opaque overlay covered it 100%.
    // ──────────────────────────────────────────────

    /**
     * System working margin, in MB. Play Store does not just download the APK and install it: it
     * downloads, verifies, and on Android 7-11 also compiles the code with dex2oat, which needs its own
     * temporary space. The practical rule is to have several times the package size free.
     */
    private const val INSTALL_HEADROOM_MB = 250L
    /** Multiplier over the size of the already installed APK. */
    private const val INSTALL_SIZE_FACTOR = 3L
    /** Absolute floor: below this Play Store updates nothing, not even small apps. */
    private const val MIN_FREE_MB = 400L

    class SpaceCheck(val freeMb: Long, val neededMb: Long) {
        val ok: Boolean get() = freeMb >= neededMb
        val missingMb: Long get() = if (ok) 0L else neededMb - freeMb
    }

    /** Free MB on the data partition, or -1 if it could not be measured. */
    fun freeSpaceMb(context: Context): Long = try {
        val stat = StatFs(context.filesDir.absolutePath)
        (stat.availableBlocksLong * stat.blockSizeLong) / (1024L * 1024L)
    } catch (e: Exception) {
        -1L
    }

    /** Size in MB of the package's already installed APK, or -1 if it could not be measured. */
    private fun installedApkSizeMb(context: Context, packageName: String): Long = try {
        val dir = context.packageManager.getApplicationInfo(packageName, 0).sourceDir
        val len = java.io.File(dir).length()
        if (len > 0L) len / (1024L * 1024L) else -1L
    } catch (e: Exception) {
        -1L
    }

    /**
     * How much space is needed and how much there is. Estimated from the already installed APK because
     * the new version's size cannot be known without opening Play Store, and opening it is exactly what
     * we want to avoid when it will not work. The estimate is deliberately conservative: better to ask
     * the owner to free 300 MB too many than leave them ten minutes looking at a black screen.
     */
    fun checkSpace(context: Context, packageName: String): SpaceCheck {
        val free = freeSpaceMb(context)
        val apk = installedApkSizeMb(context, packageName)
        val needed = if (apk > 0L) {
            maxOf(MIN_FREE_MB, apk * INSTALL_SIZE_FACTOR + INSTALL_HEADROOM_MB)
        } else {
            MIN_FREE_MB
        }
        // free = -1 means "could not be measured": the flow is not blocked for that.
        return SpaceCheck(if (free < 0L) Long.MAX_VALUE else free, needed)
    }

    // ── Origenes ──
    const val SOURCE_ADMIN = "admin"
    const val SOURCE_LOCAL = "local"

    const val ACTION_TIMEOUT = "UPDATE_TIMEOUT"
    const val WATCHDOG_REQUEST_CODE = 9911

    /** Maximum time the flow may last before the watchdog cancels it. */
    const val WATCHDOG_TIMEOUT_MS = 10 * 60 * 1000L

    /** Delay before re-suspending Play Store, so the pause dialog does not appear. */
    const val RESTORE_DELAY_MS = 600L

    private val mainHandler = Handler(Looper.getMainLooper())

    /** Runs on the main thread (right away if already on it). Used by the store route. */
    fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Safe.guard("updateFlow.runOnMain") { block() }
        } else {
            mainHandler.post { Safe.guard("updateFlow.runOnMainPost") { block() } }
        }
    }

    private val stateLock = Any()
    @Volatile private var finishing = false
    /**
     * true while the final notice is shown on the black overlay (up to 5 s) or the post-close restore
     * window runs: it prevents the Play Store guard of `NivutAccessibilityService` or a duplicate
     * `finish` from erasing the notice too early or firing a duplicate `GLOBAL_ACTION_HOME`.
     */
    @Volatile private var finishingNoticeActive = false
    private var finishRunnable: Runnable? = null
    private var restoreRunnable: Runnable? = null
    private const val KEY_PREV_UNINSTALL_BLOCKED = "update_flow_prev_uninstall_blocked"
    private const val KEY_PREV_UNINSTALL_PKG = "update_flow_prev_uninstall_pkg"

    fun isFinishingNoticeActive(): Boolean = finishingNoticeActive

    private fun restorePreviousUninstallBlock(context: Context) {
        val prefs = PrefsHelper.getMdmPrefs(context)
        val prevPkg = prefs.getString(KEY_PREV_UNINSTALL_PKG, null)
        if (!prevPkg.isNullOrBlank()) {
            try {
                val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
                val admin = ComponentName(context, NivutAdminReceiver::class.java)
                dpm.setUninstallBlocked(
                    admin,
                    prevPkg,
                    prefs.getBoolean(KEY_PREV_UNINSTALL_BLOCKED, false)
                )
            } catch (e: Exception) {
                Log.w(TAG, "Could not restore setUninstallBlocked for $prevPkg: ${e.message}")
            }
        }
        if (prefs.contains(KEY_PREV_UNINSTALL_BLOCKED) || prefs.contains(KEY_PREV_UNINSTALL_PKG)) {
            prefs.edit()
                .remove(KEY_PREV_UNINSTALL_BLOCKED)
                .remove(KEY_PREV_UNINSTALL_PKG)
                .apply()
        }
    }

    // ──────────────────────────────────────────────
    // Consultas
    // ──────────────────────────────────────────────

    /**
     * Is there a flow with install restrictions lifted? `mdm_install_in_progress` + package. The flag is
     * only set on the Google Play route (and, for seconds, during the Store's silent install, set by
     * InstallAccessWindow): while the route is being chosen or the Store copy downloads, the device
     * keeps all its restrictions. For "is an update open, by any route?" see [hasOpenFlow].
     */
    fun isRunning(context: Context): Boolean {
        val p = PrefsHelper.getMdmPrefs(context)
        return p.getBoolean(KEY_IN_PROGRESS, false) && !p.getString(KEY_PKG, null).isNullOrBlank()
    }

    /** Is an update open, by any route? Only looks at the package. */
    fun hasOpenFlow(context: Context): Boolean =
        !PrefsHelper.getMdmPrefs(context).getString(KEY_PKG, null).isNullOrBlank()

    /**
     * Is the open flow still ALIVE? Used by [start] so a new request is not rejected because of a dead
     * one. Dead means: a Google Play flow whose install flag was lowered (restoreInstallRestrictions
     * from elsewhere: without the flag, the Accessibility cycle no longer serves it), or one that has
     * lasted longer than any legitimate flow (STALE_AFTER_MS). The second case exists because the store
     * route does not have the flag on while downloading.
     */
    fun hasLiveFlow(context: Context): Boolean {
        val p = PrefsHelper.getMdmPrefs(context)
        if (p.getString(KEY_PKG, null).isNullOrBlank()) return false
        val route = p.getString(KEY_ROUTE, ROUTE_PLAY_STORE) ?: ROUTE_PLAY_STORE
        if (route == ROUTE_PLAY_STORE && !p.getBoolean(KEY_IN_PROGRESS, false)) return false
        val started = p.getLong(KEY_STARTED_AT, 0L)
        val now = System.currentTimeMillis()
        if (started > 0L && now >= started && now - started > STALE_AFTER_MS) return false
        return true
    }

    /**
     * Identity of the open flow: its start time. Whoever works in the background for a flow (the store
     * route) saves it at the start and asks with [isSameFlow], so a NEW flow of the same package is
     * never confused with the old one.
     */
    fun flowToken(context: Context): Long =
        PrefsHelper.getMdmPrefs(context).getLong(KEY_STARTED_AT, 0L)

    fun isSameFlow(context: Context, packageName: String, token: Long): Boolean =
        isActiveFor(context, packageName) && flowToken(context) == token

    /**
     * The flow's effective route. An ABSENT key reads as Google Play on purpose: it is the state left
     * by a flow started by an earlier version (e.g. the process died midway and came back already
     * updated), for which the only existing route was Play Store. New flows write "" while choosing.
     */
    fun currentRoute(context: Context): String =
        PrefsHelper.getMdmPrefs(context).getString(KEY_ROUTE, ROUTE_PLAY_STORE) ?: ROUTE_PLAY_STORE

    /**
     * Is the open flow an INSTALL from the Play store? An absent key is an update: it is what flows
     * started by an earlier version leave.
     */
    fun isInstallMode(context: Context): Boolean =
        PrefsHelper.getMdmPrefs(context).getString(KEY_MODE, MODE_UPDATE) == MODE_INSTALL

    /** "install" or "update" depending on the open flow, to build messages. */
    fun verb(context: Context): String = if (isInstallMode(context)) "instalar" else "actualizar"

    /**
     * Is a flow THROUGH GOOGLE PLAY running? It is the only thing that enables what touches the screen:
     * the black overlay, the ticker, relaunching Play Store and letting Play Store open without bouncing
     * it. With the store route (or while choosing) the phone is used normally and filters keep working.
     */
    fun isPlayStoreFlowRunning(context: Context): Boolean =
        isRunning(context) && currentRoute(context) == ROUTE_PLAY_STORE

    /**
     * Must Google Play stay UNCOVERED? While the Google Play route lasts, nothing may hide or suspend it
     * again.
     *
     * Seen in a device logcat: the flow unhid Play Store (`setApplicationHidden(false)`), Android sent
     * PACKAGE_ADDED for com.android.vending (to the system a hidden app "is not installed", and unhiding
     * it is "installing it"), and Nivut's PackageReceiver, seeing "Play Store was installed", hid and
     * suspended it again per the administrator's preference. 0.2 s after opening, Android closed it
     * ("Force stopping com.android.vending: hiding pkg"). The cycle reopened it every 1.5 s until
     * giving up after 75 s. It happened on every device with Play Store HIDDEN (or suspended with "hide
     * icons of suspended").
     *
     * It is the single source of truth that AppController (hide/suspend), PackageReceiver,
     * PolicyManager.restoreInstallRestrictions and the kiosk list consult before touching Google Play.
     * What is requested in between is noted as intent and applied by the flow's close
     * (restoreInstallRestrictions), as always.
     */
    fun mustKeepPlayStoreOpen(context: Context): Boolean = isPlayStoreFlowRunning(context)

    /** What can be MEASURED about why Google Play does not appear. */
    data class PlayStoreState(val hidden: Boolean, val suspended: Boolean, val lockTaskBlocks: Boolean)

    fun playStoreState(context: Context): PlayStoreState {
        val ctx = context.applicationContext
        val dpm = ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
            ?: return PlayStoreState(false, false, false)
        val admin = ComponentName(ctx, NivutAdminReceiver::class.java)
        val oculta = try { dpm.isApplicationHidden(admin, PKG_PLAY_STORE) } catch (e: Exception) { false }
        val suspendida = try { dpm.isPackageSuspended(admin, PKG_PLAY_STORE) } catch (e: Exception) { false }
        val kiosco = try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            val enLockTask = am != null && am.lockTaskModeState != android.app.ActivityManager.LOCK_TASK_MODE_NONE
            enLockTask && !dpm.isLockTaskPermitted(PKG_PLAY_STORE)
        } catch (e: Exception) {
            false
        }
        return PlayStoreState(oculta, suspendida, kiosco)
    }

    /**
     * With kiosk mode (Lock Task) on, the list of apps that may come to the front includes Google Play
     * while the Google Play route lasts (see PolicyManager.lockTaskAllowedPackages). This rewrites it.
     * It does nothing if the kiosk is off.
     */
    fun refreshKioskForUpdate(context: Context) {
        try {
            val pm = PolicyManager(context.applicationContext)
            if (pm.isKioskLockTaskEnabled() && !pm.isNivutSuspended()) pm.applyKioskLockTask(true)
        } catch (e: Exception) {
            Log.w(TAG, "Could not update the kiosk list: ${e.message}")
        }
    }

    /**
     * Is THIS package's flow still open? Unlike [isRunning] it does not look at
     * `mdm_install_in_progress`: `InstallAccessWindow` sets it to false when it fails midway through an
     * install (restoreInstallRestrictions) and that does not mean the flow ended: it may continue
     * through Google Play. What says it ended is that [finish] cleared the package.
     */
    fun isActiveFor(context: Context, packageName: String): Boolean =
        !finishing && PrefsHelper.getMdmPrefs(context).getString(KEY_PKG, null) == packageName

    /** Is the lock screen up? With the keyguard up nothing is covered: see rule 8 of the header. */
    @Volatile private var keyguardCachedAt = 0L
    @Volatile private var keyguardCached = false

    fun invalidateKeyguardCache() {
        keyguardCachedAt = 0L
    }

    /**
     * Queried on every accessibility event while the flow lasts (up to ten per second) and is a system
     * call: it is remembered for 300 ms.
     */
    fun isKeyguardLocked(context: Context): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (keyguardCachedAt != 0L && now - keyguardCachedAt < 300L) return keyguardCached
        val v = try {
            (context.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager)
                ?.isKeyguardLocked == true
        } catch (e: Exception) {
            false
        }
        keyguardCached = v
        keyguardCachedAt = now
        return v
    }

    fun wasRecentlyUpdated(context: Context, packageName: String): Boolean {
        val p = PrefsHelper.getMdmPrefs(context)
        val lastPkg = p.getString(KEY_LAST_RESULT_PKG, null) ?: return false
        if (lastPkg != packageName) return false
        val lastAt = p.getLong(KEY_LAST_RESULT_AT, 0L)
        return lastAt > 0L && kotlin.math.abs(System.currentTimeMillis() - lastAt) < 30_000L
    }

    /** Noted by InstallAccessWindow when opening its install window (Store APK / OTA). */
    const val KEY_INSTALL_STARTED_AT = "mdm_install_started_at"
    private const val KEY_STALE_TOKEN = "install_stale_token"
    private const val KEY_STALE_SEEN_AT = "install_stale_seen_at"
    private const val STALE_AFTER_MS = 25 * 60 * 1000L

    /**
     * SAFETY NET FOR AN INSTALL THAT STAYED "IN PROGRESS" FOREVER.
     *
     * While `mdm_install_in_progress` is true, `refreshInstallRestriction` and
     * `reapplyAllRestrictions` do NOT touch the install block: it is what lets Play Store (or the
     * Store's installer) install. The two normal closes are alarms (10 min this flow, 2 min that of
     * InstallAccessWindow) and **alarms do not survive a reboot**. A phone that rebooted (or ran out of
     * battery) in the middle was left with the flag on and, in the InstallAccessWindow case, with
     * `DISALLOW_INSTALL_APPS` and `DISALLOW_INSTALL_UNKNOWN_SOURCES` lifted: free install with no end
     * date. The Play Store flow was rescued by Accessibility on reconnect; the Store's, nobody.
     *
     * Called by WatchdogWorker on every round (~15 min; survives reboots and process death). It does
     * not compare clocks against the flow start: it saves which flow it saw (its start marks, as
     * identity) and since when. If the SAME flow is still "in progress" 25 minutes later, it is dead
     * (none legitimate lasts that long) and is closed by the normal path. A new flow changes the identity
     * and restarts the count, so an update that started a minute ago is never cut.
     */
    fun healStaleInstall(context: Context, source: String): Boolean {
        val ctx = context.applicationContext
        val p = PrefsHelper.getMdmPrefs(ctx)
        // A store-route flow may be left with the package set and `mdm_install_in_progress` false
        // (InstallAccessWindow lowers it if an attempt fails and the flow continues through Google Play). If
        // the process dies right there, that is also a hung flow: it counts as "in progress" for this net.
        val hayFlujo = p.getBoolean(KEY_IN_PROGRESS, false) || !p.getString(KEY_PKG, null).isNullOrBlank()
        if (!hayFlujo) {
            if (p.contains(KEY_PREV_UNINSTALL_PKG)) {
                restorePreviousUninstallBlock(ctx)
            }
            if (p.contains(KEY_STALE_TOKEN)) {
                p.edit().remove(KEY_STALE_TOKEN).remove(KEY_STALE_SEEN_AT).apply()
            }
            return false
        }
        val token = p.getLong(KEY_STARTED_AT, 0L).toString() + "|" +
            p.getLong(KEY_INSTALL_STARTED_AT, 0L) + "|" + (p.getString(KEY_PKG, null) ?: "")
        val now = System.currentTimeMillis()
        val seenAt = p.getLong(KEY_STALE_SEEN_AT, 0L)
        if (p.getString(KEY_STALE_TOKEN, null) != token || seenAt <= 0L || now < seenAt) {
            // First time this flow is seen (or the clock went backwards): counting starts.
            p.edit().putString(KEY_STALE_TOKEN, token).putLong(KEY_STALE_SEEN_AT, now).apply()
            return false
        }
        if (now - seenAt < STALE_AFTER_MS) return false

        Log.w(TAG, "Hung install for ${(now - seenAt) / 60000} min ($token), first seen from $source: closing it.")
        p.edit().remove(KEY_STALE_TOKEN).remove(KEY_STALE_SEEN_AT).apply()
        restorePreviousUninstallBlock(ctx)
        if (isRunning(ctx) || !currentPackage(ctx).isNullOrBlank()) {
            forceCleanup(ctx, RESULT_TIMEOUT)
        } else {
            PolicyManager(ctx).restoreInstallRestrictions()
        }
        return true
    }

    /**
     * CLOSES A FLOW THAT WAS ORPHANED WHEN THE PROCESS RESTARTED.
     *
     * If the process dies midway through a flow, nobody ends it. Without this the flow stayed "in
     * progress" until the 10-minute watchdog and a new request was rejected with "an update is already
     * in progress". What is closed and what is not is decided by UpdateRoutePlanner.orphanReasonAfterRestart
     * (with tests): the Google Play route is resumed by Accessibility, and an install already handed to
     * the system is finished by Android.
     *
     * Called by NivutApplication when the process starts.
     */
    fun closeOrphanedAfterRestart(context: Context) {
        val ctx = context.applicationContext
        val pkg = currentPackage(ctx)
        if (pkg.isNullOrBlank()) return
        val motivo = UpdateRoutePlanner.orphanReasonAfterRestart(currentRoute(ctx), currentStage(ctx)) ?: return
        Log.w(TAG, "Orphaned flow at process start ($pkg): $motivo")
        if (targetAlreadyUpdated(ctx)) {
            step(ctx, UpdateStepLog.OK, ctx.getString(R.string.upd_step_orphan_installed))
            finish(ctx, RESULT_UPDATED, null, "$motivo; the new version was already installed.")
            return
        }
        // The final step ("Ended without updating: <reason>") is noted by finish.
        finish(
            ctx, RESULT_ERROR,
            ctx.getString(R.string.upd_err_interrupted, appLabel(ctx, pkg)),
            "$motivo."
        )
    }

    fun currentPackage(context: Context): String? =
        PrefsHelper.getMdmPrefs(context).getString(KEY_PKG, null)

    fun currentStage(context: Context): String =
        PrefsHelper.getMdmPrefs(context).getString(KEY_STAGE, STAGE_IDLE) ?: STAGE_IDLE

    fun currentDetail(context: Context): String? =
        PrefsHelper.getMdmPrefs(context).getString(KEY_DETAIL, null)

    fun isCancelable(context: Context): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(KEY_CANCELABLE, true)

    fun appLabel(context: Context, packageName: String): String = try {
        context.packageManager.getApplicationLabel(
            context.packageManager.getApplicationInfo(packageName, 0)
        ).toString()
    } catch (e: Exception) {
        // An app not yet installed has no label in the system; the Play store notes the name its list shows
        // together with the package.
        val p = PrefsHelper.getMdmPrefs(context)
        val saved = p.getString(KEY_LABEL, null)
        if (!saved.isNullOrBlank() && p.getString(KEY_LABEL_PKG, null) == packageName) saved else packageName
    }

    fun versionCodeOf(context: Context, packageName: String): Long = try {
        val info = try {
            context.packageManager.getPackageInfo(packageName, 0)
        } catch (e: Exception) {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(packageName, android.content.pm.PackageManager.MATCH_UNINSTALLED_PACKAGES)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
        else @Suppress("DEPRECATION") info.versionCode.toLong()
    } catch (e: Exception) {
        -1L
    }

    fun versionNameOf(context: Context, packageName: String): String = try {
        val info = try {
            context.packageManager.getPackageInfo(packageName, 0)
        } catch (e: Exception) {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(packageName, android.content.pm.PackageManager.MATCH_UNINSTALLED_PACKAGES)
        }
        info.versionName ?: ""
    } catch (e: Exception) {
        ""
    }

    /**
     * Who installed the app. It is the first question when "Play Store does not update it": Google Play
     * can only replace an app signed the same as its own, and an app that came from the Nivut Store, an
     * APK or ADB may be signed by someone else (e.g. a third party signs the store copy of Waze).
     */
    fun installerOf(context: Context, packageName: String): String = try {
        val pm = context.packageManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val src = pm.getInstallSourceInfo(packageName)
            src.installingPackageName ?: src.initiatingPackageName ?: ""
        } else {
            @Suppress("DEPRECATION")
            pm.getInstallerPackageName(packageName) ?: ""
        }
    } catch (e: Exception) {
        ""
    }

    fun installerLabel(context: Context, installer: String): String = when {
        installer.isBlank() -> context.getString(R.string.upd_installer_unknown)
        installer == PKG_PLAY_STORE -> "Google Play"
        installer == context.packageName -> context.getString(R.string.upd_installer_nivut_store)
        else -> installer
    }

    /**
     * Is it an app managed by Google Play? Play Store installed it, or it came from the factory (Play
     * updates preinstalled Google apps even if the installer shows empty). It decides which route goes
     * first in automatic mode: see UpdateRoutePlanner.
     */
    fun isPlayManaged(context: Context, packageName: String, installer: String): Boolean {
        if (installer == PKG_PLAY_STORE) return true
        if (installer.isNotBlank()) return false
        return try {
            val ai = context.packageManager.getApplicationInfo(packageName, 0)
            (ai.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
        } catch (e: Exception) {
            false
        }
    }

    /**
     * More reliable signal than any on-screen text: if the package's versionCode changed from what it
     * had at start, the update ALREADY installed, regardless of what Play Store shows or whether the
     * ACTION_PACKAGE_REPLACED broadcast arrived.
     */
    fun targetAlreadyUpdated(context: Context): Boolean {
        val pkg = currentPackage(context) ?: return false
        // In an INSTALL there is no starting version to compare: success is that the package now exists.
        // Same criterion as always (what the system measures, not what the Play Store screen says), with
        // another question.
        if (isInstallMode(context)) return versionCodeOf(context, pkg) >= 0L
        val base = PrefsHelper.getMdmPrefs(context).getLong(KEY_BASE_VERSION, -1L)
        if (base < 0L) return false
        val now = versionCodeOf(context, pkg)
        return now >= 0L && now != base
    }

    /**
     * Text the user sees on the black screen for each stage.
     *
     * @param install true in a Play store install: only the stages naming the update change.
     */
    fun stageLabel(stage: String?, detail: String?, install: Boolean = false): String {
        if (!detail.isNullOrBlank()) return detail
        if (install) {
            when (stage) {
                STAGE_PREPARING -> return AppText.get(R.string.upd_stage_preparing_install)
                STAGE_WAITING_UNLOCK -> return AppText.get(R.string.upd_stage_unlock_install)
                STAGE_LOOKING_BUTTON -> return AppText.get(R.string.upd_stage_looking_install)
                STAGE_DOWNLOADING -> return AppText.get(R.string.upd_stage_downloading_install)
                else -> {}
            }
        }
        return AppText.get(
            when (stage) {
                STAGE_PREPARING -> R.string.upd_stage_preparing
                STAGE_CHOOSING_ROUTE -> R.string.upd_stage_choosing_route
                STAGE_OPENING_STORE -> R.string.upd_stage_opening_store
                STAGE_WAITING_STORE -> R.string.upd_stage_waiting_store
                STAGE_WAITING_UNLOCK -> R.string.upd_stage_unlock
                STAGE_LOOKING_BUTTON -> R.string.upd_stage_looking_button
                STAGE_CONFIRMING -> R.string.upd_stage_confirming
                STAGE_QUEUED -> R.string.upd_stage_queued
                STAGE_DOWNLOADING -> R.string.upd_stage_downloading
                STAGE_INSTALLING -> R.string.upd_stage_installing
                STAGE_HOSTED_DOWNLOADING -> R.string.upd_stage_hosted_downloading
                STAGE_HOSTED_VERIFYING -> R.string.upd_stage_hosted_verifying
                STAGE_HOSTED_INSTALLING -> R.string.upd_stage_hosted_installing
                STAGE_FINISHING -> R.string.upd_stage_finishing
                else -> R.string.overlay_default_subtitle
            }
        )
    }

    /** Message for a flow that is already running, shown when a new request is rejected. */
    private fun busyMessage(ctx: Context, requestedPkg: String): String {
        val other = currentPackage(ctx)
        val install = isInstallMode(ctx)
        return if (other == requestedPkg) {
            ctx.getString(if (install) R.string.upd_err_install_running_same else R.string.upd_err_update_running_same)
        } else {
            ctx.getString(
                if (install) R.string.upd_err_install_running_other else R.string.upd_err_update_running_other,
                appLabel(ctx, other ?: "")
            )
        }
    }

    /** User-facing text for a timeout close, by the stage where the flow got stuck. */
    private fun timeoutNoticeForStage(ctx: Context, stage: String?): String = ctx.getString(
        when (stage) {
            STAGE_WAITING_UNLOCK -> R.string.upd_timeout_unlock
            STAGE_PREPARING, STAGE_OPENING_STORE, STAGE_WAITING_STORE -> R.string.upd_timeout_open_page
            STAGE_LOOKING_BUTTON, STAGE_CONFIRMING -> R.string.upd_timeout_button
            STAGE_QUEUED -> R.string.upd_timeout_queued
            STAGE_DOWNLOADING -> R.string.upd_timeout_download
            STAGE_INSTALLING -> R.string.upd_timeout_install
            else -> R.string.upd_timeout_generic
        }
    )

    /**
     * Saves the labels of the buttons the scan saw on the listing. It lets a device in an unforeseen
     * language be diagnosed without asking the owner for an ADB: they are visible in the admin view.
     */
    fun reportDebugLabels(context: Context, labels: List<String>) {
        if (labels.isEmpty()) return
        val joined = labels.joinToString(" · ").take(300)
        val prefs = PrefsHelper.getMdmPrefs(context)
        if (prefs.getString(KEY_DEBUG_LABELS, null) == joined) return
        prefs.edit().putString(KEY_DEBUG_LABELS, joined).apply()
    }

    // ──────────────────────────────────────────────
    // Step-by-step log
    // ──────────────────────────────────────────────

    private val stepsLock = Any()
    /** Log lines shown on the black screen. */
    private const val OVERLAY_STEP_LINES = 4

    /**
     * Notes a flow step: what it decided, saw, pressed, what the system answered. It shows live on the
     * black screen (the last lines) and whole in the admin view. A step equal to the previous one is not
     * repeated (guaranteed by UpdateStepLog), so it can be called from the 700 ms cycle without filling it.
     *
     * @param evenIfIdle note even if no flow is open (used by [finish] for the final step and [start] to
     *   leave a prior rejection written).
     */
    fun step(context: Context, kind: String, msg: String, evenIfIdle: Boolean = false) {
        val ctx = context.applicationContext
        val prefs = PrefsHelper.getMdmPrefs(ctx)
        if (!evenIfIdle && prefs.getString(KEY_PKG, null).isNullOrBlank()) return
        val raw: String
        synchronized(stepsLock) {
            val before = prefs.getString(KEY_STEPS, null)
            raw = UpdateStepLog.append(before, UpdateStepLog.Step(System.currentTimeMillis(), kind, msg))
            if (raw == before) return
            prefs.edit().putString(KEY_STEPS, raw).apply()
        }
        Log.i(TAG, "[paso/$kind] $msg")
        NivutAccessibilityService.instance?.overlayManager
            ?.updateBlockingSteps(UpdateStepLog.tailForOverlay(raw, OVERLAY_STEP_LINES))
    }

    fun stepsTail(context: Context): String =
        UpdateStepLog.tailForOverlay(PrefsHelper.getMdmPrefs(context).getString(KEY_STEPS, null), OVERLAY_STEP_LINES)

    // ──────────────────────────────────────────────
    // Notification-bar notice
    //
    // Two uses, both cases where there is NO black screen: the store route (silent: the user keeps using
    // the phone) and the locked phone (the black screen would cover the lock screen). VISIBILITY_PUBLIC so
    // it can be read with the phone locked, which is exactly when it is most needed.
    // ──────────────────────────────────────────────

    private const val NOTIF_CHANNEL = "nivut_app_updates"
    private const val NOTIF_ID = 47_900

    private fun ensureNotifChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager ?: return
            if (nm.getNotificationChannel(NOTIF_CHANNEL) != null) return
            val canal = android.app.NotificationChannel(
                NOTIF_CHANNEL, context.getString(R.string.upd_channel_name),
                android.app.NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = context.getString(R.string.upd_channel_desc)
                // No sound or vibration: it updates often while downloading.
                setSound(null, null)
                enableVibration(false)
                lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(canal)
        } catch (e: Exception) {
            Log.w(TAG, "Could not create the notification channel: ${e.message}")
        }
    }

    /**
     * @param progress 0..100, -1 = indeterminate, null = no bar.
     * @param ongoing true while the flow lasts (cannot be swiped away).
     */
    fun notifyUser(context: Context, title: String, text: String, progress: Int?, ongoing: Boolean) {
        val ctx = context.applicationContext
        try {
            ensureNotifChannel(ctx)
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager ?: return
            val b = androidx.core.app.NotificationCompat.Builder(ctx, NOTIF_CHANNEL)
                .setSmallIcon(if (ongoing) android.R.drawable.stat_sys_download else android.R.drawable.stat_sys_download_done)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(androidx.core.app.NotificationCompat.BigTextStyle().bigText(text))
                .setOnlyAlertOnce(true)
                .setOngoing(ongoing)
                .setAutoCancel(!ongoing)
                .setVisibility(androidx.core.app.NotificationCompat.VISIBILITY_PUBLIC)
                .setPriority(androidx.core.app.NotificationCompat.PRIORITY_DEFAULT)
            if (progress != null) {
                if (progress < 0) b.setProgress(0, 0, true) else b.setProgress(100, progress.coerceIn(0, 100), false)
            }
            if (!ongoing) b.setTimeoutAfter(10 * 60 * 1000L)
            nm.notify(NOTIF_ID, b.build())
        } catch (e: Exception) {
            // Without notification permission (Android 13+) or an odd manufacturer: the flow goes on anyway, the
            // admin view and the log say the same.
            Log.w(TAG, "Could not show the notification: ${e.message}")
        }
    }

    fun cancelUserNotification(context: Context) {
        try {
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager)
                ?.cancel(NOTIF_ID)
        } catch (e: Exception) {
            // nada
        }
    }

    // ──────────────────────────────────────────────
    // Arranque
    // ──────────────────────────────────────────────

    /**
     * @param routePref what the admin requested: "auto" (default), "play" or "hosted". See
     *   UpdateRoutePlanner. Old callers (the phone screen, the widget) do not pass it and stay automatic.
     * @return null if it started fine; an error message if it could not start.
     */
    fun start(
        context: Context,
        packageName: String,
        source: String,
        cancelable: Boolean,
        routePref: String = UpdateRoutePlanner.PREF_AUTO
    ): String? = startFlow(context, packageName, source, cancelable, routePref, MODE_UPDATE, null)

    /**
     * INSTALL a NEW app through Google Play with this same flow (called by `PlayStoreManager.install`,
     * which already checked the app is allowed).
     *
     * Always through Google Play (the Nivut Store copy only updates what is already installed) and with
     * the screen covered from the first second. Returns null if it started and a ready-to-show message if not.
     *
     * @param label the name the store's list shows: the black screen says "Installing Waze" even if
     *   Waze does not exist on the device yet.
     */
    fun startInstall(
        context: Context,
        packageName: String,
        label: String,
        source: String = SOURCE_LOCAL
    ): String? = startFlow(context, packageName, source, true, UpdateRoutePlanner.PREF_PLAY, MODE_INSTALL, label)

    private fun startFlow(
        context: Context,
        packageName: String,
        source: String,
        cancelable: Boolean,
        routePref: String,
        mode: String,
        displayLabel: String?
    ): String? {
        val ctx = context.applicationContext
        val policyManager = PolicyManager(ctx)
        val install = mode == MODE_INSTALL
        // Install never goes through the Nivut Store copy: it forces Google Play.
        val pref = if (install) UpdateRoutePlanner.PREF_PLAY else UpdateRoutePlanner.normalizePref(routePref)

        if (packageName.isBlank()) return ctx.getString(R.string.upd_err_no_pkg)

        if (policyManager.isNivutSuspended()) {
            return ctx.getString(R.string.upd_err_nivut_suspended)
        }

        // hasLiveFlow and not isRunning: a store-route flow is open without the install flag on, and a dead
        // one must not block new requests.
        if (hasLiveFlow(ctx)) {
            return busyMessage(ctx, packageName)
        }

        if (PrefsHelper.getMdmPrefs(ctx).getBoolean(KEY_IN_PROGRESS, false)) {
            return ctx.getString(R.string.upd_err_other_install)
        }

        // Accessibility is needed ONLY for the Google Play route. In automatic mode the Store copy may still
        // serve (silent, does not touch the screen), so it is rejected here only if Google Play was forced;
        // in automatic mode UpdateRoutePlanner decides with the rest of the data.
        if (pref == UpdateRoutePlanner.PREF_PLAY && NivutAccessibilityService.instance == null) {
            return ctx.getString(R.string.upd_err_a11y_off)
        }

        val installed = try {
            ctx.packageManager.getPackageInfo(packageName, 0)
            true
        } catch (e: Exception) {
            false
        }
        if (install) {
            if (installed) return ctx.getString(R.string.upd_err_already_installed, packageName)
            // SAFETY NET: even though `PlayStoreManager.install` already checked, a package the store does not
            // offer NOW is never installed through here. This function is public and the install flow is exactly
            // what unhides Google Play.
            if (!PlayStoreManager.isOffered(ctx, packageName)) {
                return ctx.getString(R.string.upd_err_not_offered, packageName)
            }
        } else if (!installed) {
            return ctx.getString(R.string.upd_err_not_installed, packageName)
        }

        // ── Pre-checks ──
        //
        // They go BEFORE covering the screen and before lifting a single restriction, on purpose: if the flow
        // cannot finish, the best it can do is not start. That way the admin view gets the exact reason, the
        // device is never left with Play Store uncovered and the user never sees a black screen over a Play
        // Store dialog they can neither read nor answer.

        // 1. Play Store installed and enabled. If the administrator disabled it (not suspended: DISABLED),
        //    setPackagesSuspended(false) does not revive it and the flow would open nothing. (If Google Play
        //    was forced it is rejected here; in automatic mode it is one more input of the plan.)
        val playProblem = playStoreProblem(ctx)
        if (pref == UpdateRoutePlanner.PREF_PLAY && playProblem != null) return playProblem

        val prefs = PrefsHelper.getMdmPrefs(ctx)
        val label = if (install) (displayLabel?.trim().takeUnless { it.isNullOrEmpty() } ?: packageName)
        else appLabel(ctx, packageName)
        // For an app not yet installed these three give -1 / "" / "" (nothing to measure): intentional, the
        // success of an install is another question (see targetAlreadyUpdated).
        val baseVc = versionCodeOf(ctx, packageName)
        val baseVn = versionNameOf(ctx, packageName)
        val installer = installerOf(ctx, packageName)
        val pedido = if (install) "install $label (Play store)" else "update $label (version $baseVn)"

        // 2. Free space. The device had no room, Play Store created the install session and discarded it, and
        //    the flow stayed ten minutes on "Downloading..." without ever saying why.
        val space = checkSpace(ctx, packageName)
        if (space.freeMb != Long.MAX_VALUE) {
            prefs.edit().putLong(KEY_LAST_FREE_MB, space.freeMb).apply()
        }
        if (!space.ok) {
            val reason = ctx.getString(
                R.string.upd_err_no_space, space.freeMb, space.neededMb, space.missingMb
            )
            // The rejection is also left in the step log, so the admin view shows what happened with the last
            // request even though it did not start.
            prefs.edit().putString(KEY_STEPS, "").apply()
            step(ctx, UpdateStepLog.INFO, ctx.getString(R.string.upd_step_request_rejected, pedido), evenIfIdle = true)
            step(ctx, UpdateStepLog.ERROR, ctx.getString(R.string.upd_step_not_started, reason), evenIfIdle = true)
            recordResult(ctx, RESULT_NO_SPACE, packageName, reason, mode)
            Log.w(TAG, "Flow ($mode) for $packageName rejected for lack of space: $reason")
            return reason
        }

        val claimError = synchronized(stateLock) {
            if (hasLiveFlow(ctx)) {
                return@synchronized busyMessage(ctx, packageName)
            }
            if (prefs.getBoolean(KEY_IN_PROGRESS, false)) {
                return@synchronized ctx.getString(R.string.upd_err_other_install)
            }

            finishRunnable?.let { mainHandler.removeCallbacks(it) }
            restoreRunnable?.let { mainHandler.removeCallbacks(it) }
            finishRunnable = null
            restoreRunnable = null
            finishing = false
            finishingNoticeActive = false
            invalidateKeyguardCache()

            restorePreviousUninstallBlock(ctx)

            prefs.edit()
                .putString(KEY_PKG, packageName)
                .putString(KEY_MODE, mode)
                .putString(KEY_LABEL, if (install) label else "")
                .putString(KEY_LABEL_PKG, if (install) packageName else "")
                // The install flag is NOT set here. The route that needs it sets it when it needs it:
                // beginPlayStoreRoute for Google Play, and InstallAccessWindow for the seconds the silent install
                // lasts. While the route is chosen or the Store copy downloads, the device keeps all its
                // restrictions on (see isRunning).
                .putString(KEY_STAGE, STAGE_PREPARING)
                .remove(KEY_DETAIL)
                .remove(KEY_DEBUG_LABELS)
                .putLong(KEY_STARTED_AT, System.currentTimeMillis())
                .putString(KEY_SOURCE, source)
                .putBoolean(KEY_CANCELABLE, cancelable)
                .putLong(KEY_BASE_VERSION, baseVc)
                // Route not yet chosen: until it is, nothing covers the screen or drives Play Store (see
                // isPlayStoreFlowRunning).
                .putString(KEY_ROUTE, UpdateRoutePlanner.ROUTE_UNDECIDED)
                .putString(KEY_ROUTE_PREF, pref)
                .remove(KEY_ROUTE_WHY)
                .putInt(KEY_PROGRESS, -1)
                .putString(KEY_INSTALLER, installer)
                .putString(KEY_BASE_VERSION_NAME, baseVn)
                .remove(KEY_VERSION_AFTER)
                .putString(KEY_STEPS, "")
                .apply()
            null
        }
        if (claimError != null) return claimError

        NivutAccessibilityService.instance?.invalidateFlagsCache()
        NivutAccessibilityService.instance?.overlayManager?.clearBlockingSteps()

        if (install) {
            step(ctx, UpdateStepLog.INFO, ctx.getString(R.string.upd_step_request_install, label))
        } else {
            step(ctx, UpdateStepLog.INFO,
                ctx.getString(R.string.upd_step_request_update, label, baseVn, baseVc, installerLabel(ctx, installer)))
        }
        if (!install && installer.isNotBlank() && installer != PKG_PLAY_STORE) {
            step(ctx, UpdateStepLog.WARN, ctx.getString(R.string.upd_step_warn_not_play))
        }
        if (space.freeMb != Long.MAX_VALUE) {
            step(ctx, UpdateStepLog.OK, ctx.getString(R.string.upd_step_free_space, space.freeMb, space.neededMb))
        }

        armWatchdog(ctx)
        Log.i(TAG, "${if (install) "Install" else "Update"} flow started for $packageName (source=$source, requested route=$pref)")

        // Nivut: the only route is Google Play (the hosted copy no longer exists).
        return beginPlayStoreRoute(
            ctx, packageName,
            if (install) "Install from the catalog." else "Update through Google Play."
        )
    }

    /** Can Google Play be used on this device? `null` = yes; otherwise why not, ready to show. */
    fun playStoreProblem(context: Context): String? {
        val storeState = try {
            context.packageManager.getApplicationEnabledSetting(PKG_PLAY_STORE)
        } catch (e: Exception) {
            return context.getString(R.string.upd_err_play_missing)
        }
        if (storeState == PackageManager.COMPONENT_ENABLED_STATE_DISABLED ||
            storeState == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
        ) {
            return context.getString(R.string.upd_err_play_disabled)
        }
        return null
    }

    /**
     * The Google Play route: unhide Play Store, cover the screen, open the listing and let Accessibility
     * drive it. It can also be reached from the store route when the Store copy did not work (then it is
     * called from a background thread: everything here is safe off the main thread; the overlay and the
     * ticker are posted to the main thread).
     *
     * @return null if it started; otherwise the reason (and the flow was already closed with it).
     */
    fun beginPlayStoreRoute(context: Context, packageName: String, why: String): String? {
        val ctx = context.applicationContext
        if (!isActiveFor(ctx, packageName)) return ctx.getString(R.string.upd_err_flow_closed)
        if (NivutAccessibilityService.instance == null) {
            val msg = ctx.getString(R.string.upd_err_a11y_off)
            step(ctx, UpdateStepLog.ERROR, ctx.getString(R.string.upd_step_a11y_off))
            finish(ctx, RESULT_ERROR, msg, msg)
            return msg
        }
        playStoreProblem(ctx)?.let { msg ->
            step(ctx, UpdateStepLog.ERROR, msg)
            finish(ctx, RESULT_STORE_ERROR, msg, msg)
            return msg
        }

        val prefs = PrefsHelper.getMdmPrefs(ctx)
        val cancelable = isCancelable(ctx)
        prefs.edit()
            .putString(KEY_ROUTE, ROUTE_PLAY_STORE)
            .putString(KEY_ROUTE_WHY, why)
            // If we got here after a failed Store attempt, InstallAccessWindow may have lowered this flag when
            // restoring restrictions (see isActiveFor): without it the rest of the flow would think nothing is
            // in progress.
            .putBoolean(KEY_IN_PROGRESS, true)
            .putInt(KEY_PROGRESS, -1)
            .apply()
        step(ctx, UpdateStepLog.INFO, "Camino elegido: Google Play. $why")

        NivutAccessibilityService.instance?.invalidateFlagsCache()
        // With the kiosk on, Google Play enters its list while this lasts.
        refreshKioskForUpdate(ctx)

        // With the phone locked, showOverlay covers nothing and the Accessibility cycle waits for the unlock
        // (it notes it in the log and warns on the lock screen): see scanAndAct, step 2-bis.
        showOverlay(ctx, packageName, STAGE_PREPARING, null, cancelable)

        try {
            val dpm = ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            val admin = ComponentName(ctx, NivutAdminReceiver::class.java)

            val wasUninstallBlocked = try { dpm.isUninstallBlocked(admin, packageName) } catch (e: Exception) { false }
            prefs.edit()
                .putBoolean(KEY_PREV_UNINSTALL_BLOCKED, wasUninstallBlocked)
                .putString(KEY_PREV_UNINSTALL_PKG, packageName)
                .apply()
            try { dpm.setUninstallBlocked(admin, packageName, true) } catch (e: Exception) { }

            try {
                org.nivut.app.mdm.AppUnhideGuard.unhideSafely(ctx, dpm, admin, PKG_PLAY_STORE)
            } catch (e: Exception) {
                Log.w(TAG, "Could not unhide Play Store: ${e.message}")
            }
            try {
                dpm.setPackagesSuspended(admin, arrayOf(PKG_PLAY_STORE), false)
            } catch (e: Exception) {
                Log.w(TAG, "Could not unsuspend Play Store: ${e.message}")
            }
            try {
                dpm.clearUserRestriction(admin, UserManager.DISALLOW_INSTALL_APPS)
            } catch (e: Exception) {
                Log.w(TAG, "Could not remove install restrictions: ${e.message}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error preparing policies for the update: ${e.message}")
        }
        step(ctx, UpdateStepLog.ACT, ctx.getString(R.string.upd_step_play_unhidden))

        wakeScreen(ctx)

        setStage(ctx, STAGE_OPENING_STORE)
        val opened = openStore(ctx, packageName)
        if (!opened) {
            step(ctx, UpdateStepLog.ERROR, ctx.getString(R.string.upd_step_open_failed))
            finish(ctx, RESULT_STORE_ERROR, ctx.getString(R.string.upd_err_cannot_open_play),
                "startActivity(market://details) failed for $packageName")
            return ctx.getString(R.string.upd_err_cannot_open_play)
        }
        step(ctx, UpdateStepLog.ACT, ctx.getString(R.string.upd_step_opened))

        setStage(ctx, STAGE_WAITING_STORE)
        invalidateKeyguardCache()

        ensureSessionWatcherStarted(ctx, packageName)
        NivutAccessibilityService.instance?.startUpdateTicker()

        return null
    }

    /**
     * Registers (or reaffirms when the accessibility service reconnects) the `PackageInstaller` session
     * observer with the update flow's callbacks.
     */
    fun ensureSessionWatcherStarted(context: Context, packageName: String) {
        val ctx = context.applicationContext
        PlayUpdateSessionWatcher.start(
            ctx, packageName,
            onProgress = { pct ->
                setStage(ctx, STAGE_DOWNLOADING, ctx.getString(R.string.upd_downloading_pct, pct), progress = pct)
            },
            onFinished = { ok ->
                if (ok) {
                    step(ctx, UpdateStepLog.OK, ctx.getString(R.string.upd_step_system_confirmed))
                    finish(ctx, RESULT_UPDATED, null)
                } else {
                    // success=false is NOT conclusive: Play Store splits large downloads into several sessions and
                    // discards intermediate ones. So the flow is NOT closed here. All that is done is leaving the
                    // timestamp (written by the watcher) so the scanAndAct cycle can tell "still downloading" from "the
                    // system aborted the install", which is what happens when there is no space.
                    step(ctx, UpdateStepLog.WARN, ctx.getString(R.string.upd_step_session_failed))
                    Log.w(TAG, "Install session aborted by the system for $packageName")
                }
            }
        )
    }

    /**
     * Leaves Play Store ready to open: unhides and unsuspends.
     *
     * Also called on every relaunch, not only at start. It is cheap (two DPM calls that are no-ops if
     * already free) and closes a real race: `setPackagesSuspended(false)` is not instant, and the start
     * did `startActivity` a few milliseconds later. On a slow device that was enough for the system to
     * show the "app paused" dialog instead of the listing, and the flow waited for a Play Store window
     * that would never come. Also the 15-minute WatchdogWorker may suspend it again in the middle of a
     * long flow.
     */
    private fun unlockPlayStore(context: Context) {
        try {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            val admin = ComponentName(context, NivutAdminReceiver::class.java)
            try { org.nivut.app.mdm.AppUnhideGuard.unhideSafely(context, dpm, admin, PKG_PLAY_STORE) } catch (e: Exception) { }
            try { dpm.setPackagesSuspended(admin, arrayOf(PKG_PLAY_STORE), false) } catch (e: Exception) { }
        } catch (e: Exception) {
            Log.w(TAG, "Could not unstick Play Store: ${e.message}")
        }
    }

    fun openStore(context: Context, packageName: String): Boolean {
        val ctx = context.applicationContext
        unlockPlayStore(ctx)
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$packageName")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                setPackage(PKG_PLAY_STORE)
            }
            ctx.startActivity(intent)
            return true
        } catch (e: Exception) {
            Log.w(TAG, "market:// with fixed package failed (${e.message}); trying without fixing the package")
        }
        // Second attempt: the same market:// scheme but letting the system resolve it. It covers devices
        // where Play Store lives under another package name or where Android 11's visibility filter acts up.
        //
        // A third attempt used to open https://play.google.com/... in a BROWSER. It was removed on purpose
        // and must not be put back, for two reasons: (a) nothing can be installed from the Play Store web, so
        // it fixed nothing; (b) this is a kosher device with browsers suspended, and the flow lifts install
        // restrictions for up to 10 minutes: opening a browser there is exactly the hole the rest of the
        // project closes. If Play Store does not open, the right path is to fail with a clear reason, which
        // is what start does.
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$packageName"))
                .apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            ctx.startActivity(intent)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Could not open Play Store: ${e.message}")
            false
        }
    }

    // ──────────────────────────────────────────────
    // Progreso
    // ──────────────────────────────────────────────

    /**
     * @param progress percentage of a download (0..100). On changing to a non-download stage it goes back
     *   to -1 by itself, so the admin view does not show an old bar.
     */
    fun setStage(context: Context, stage: String, detail: String? = null, progress: Int? = null) {
        val ctx = context.applicationContext
        // isActiveFor and not isRunning: on the store route, InstallAccessWindow lowers
        // `mdm_install_in_progress` if an attempt fails, and the flow stays open.
        val pkg = currentPackage(ctx) ?: return
        if (!isActiveFor(ctx, pkg)) return
        val prefs = PrefsHelper.getMdmPrefs(ctx)
        val prevStage = prefs.getString(KEY_STAGE, STAGE_IDLE)
        val prevDetail = prefs.getString(KEY_DETAIL, null)
        val effectiveDetail = detail ?: if (stage == prevStage) prevDetail else null
        val esDescarga = stage == STAGE_DOWNLOADING || stage == STAGE_HOSTED_DOWNLOADING
        val prevProgress = prefs.getInt(KEY_PROGRESS, -1)
        val newProgress = when {
            progress != null -> progress
            esDescarga -> prevProgress
            else -> -1
        }

        if (prevStage == stage && prevDetail == effectiveDetail && prevProgress == newProgress) return

        val editor = prefs.edit().putString(KEY_STAGE, stage).putInt(KEY_PROGRESS, newProgress)
        if (effectiveDetail == null) editor.remove(KEY_DETAIL) else editor.putString(KEY_DETAIL, effectiveDetail)
        editor.apply()

        val instalando = isInstallMode(ctx)
        NivutAccessibilityService.instance?.overlayManager?.let { om ->
            om.updateBlockingMessage(null, stageLabel(stage, effectiveDetail, instalando))
            // The bar with the real percentage on the black screen (if unknown, the spinner).
            om.updateBlockingProgress(if (newProgress >= 0) newProgress else null)
        }

        // One step per stage CHANGE (not per percentage point: that goes in KEY_PROGRESS). Fine decisions
        // (which button, why) are noted by whoever decides. If the stage is already among the last steps it
        // is not repeated: the Google Play cycle may go back and forth between "Waiting for Google Play" and
        // "Looking for update" while the listing draws, which would fill the log with back-and-forth pushing
        // out what matters (what it pressed).
        if (prevStage != stage && stage != STAGE_IDLE) {
            val etiqueta = stageLabel(stage, null, instalando).removeSuffix("...").removeSuffix("…")
            val recientes = UpdateStepLog.decode(prefs.getString(KEY_STEPS, null)).takeLast(4).map { it.msg }
            if (etiqueta !in recientes) step(ctx, UpdateStepLog.INFO, etiqueta)
        }

    }

    fun showOverlay(
        context: Context,
        packageName: String,
        stage: String,
        detail: String? = null,
        cancelable: Boolean = isCancelable(context)
    ) {
        val service = NivutAccessibilityService.instance ?: return
        val ctx = context.applicationContext
        // The black screen exists ONLY on the Google Play route: it is what protects the uncovered Play Store.
        // On the Store route (or while choosing) there is nothing to protect and the user keeps using the phone.
        if (currentRoute(ctx) != ROUTE_PLAY_STORE) return
        // With the lock screen up it is NOT covered: the overlay sits above the keyguard and the navigation
        // bar, and the user could not unlock. Accessibility puts it back as soon as they unlock (see scanAndAct).
        if (isKeyguardLocked(ctx)) {
            if (service.overlayManager.isBlockingMessageVisible()) {
                service.overlayManager.hideBlockingMessageOverlay()
            }
            return
        }
        val effectiveDetail = detail ?: currentDetail(ctx)
        val instalando = isInstallMode(ctx)
        service.overlayManager.showBlockingMessageOverlay(
            title = (if (instalando) "Instalando " else "Actualizando ") + appLabel(ctx, packageName),
            subtitle = stageLabel(stage, effectiveDetail, instalando),
            cancelable = cancelable,
            onCancel = { requestCancel(ctx) }
        )
        service.overlayManager.updateBlockingSteps(stepsTail(ctx))
        val pct = PrefsHelper.getMdmPrefs(ctx).getInt(KEY_PROGRESS, -1)
        service.overlayManager.updateBlockingProgress(if (pct >= 0) pct else null)
    }

    // ──────────────────────────────────────────────
    // Cancelacion y cierre
    // ──────────────────────────────────────────────

    fun requestCancel(context: Context) {
        val ctx = context.applicationContext
        Log.i(TAG, "Cancellation requested by the user/admin")
        // With the silent install already in PackageInstaller's hands there is no way to stop it, and closing
        // the flow here would leave the admin view saying "cancelled" for an app that finishes installing two
        // seconds later. The truth is told.
        if (currentRoute(ctx) == ROUTE_HOSTED && currentStage(ctx) == STAGE_HOSTED_INSTALLING) {
            step(ctx, UpdateStepLog.WARN, ctx.getString(R.string.upd_step_cancel_too_late))
            return
        }
        step(ctx, UpdateStepLog.WARN, ctx.getString(R.string.upd_step_cancelled_by_user))
        finish(
            ctx, RESULT_CANCELLED,
            ctx.getString(if (isInstallMode(ctx)) R.string.upd_result_install_cancelled else R.string.upd_result_update_cancelled)
        )
    }


    /**
     * @param message what the user sees on the black screen before it is removed; may be null for the
     *   result's default text.
     * @param reason technical reason for the admin view. Saved even if the user is no longer looking: it
     *   is the only thing left afterwards, and avoids the next blind diagnosis session.
     */
    fun finish(context: Context, result: String, message: String? = null, reason: String? = null) {
        // ALWAYS on the main thread. Some closes come from background threads (the store route, the
        // WatchdogWorker via healStaleInstall) and others from the main one (PackageReceiver, the ticker, the
        // Cancel button). With a single thread + stateLock, `finishing` and the close runnables are serialized.
        if (Looper.myLooper() != Looper.getMainLooper()) {
            val appCtx = context.applicationContext
            mainHandler.post { Safe.guard("updateFlow.finishPost") { finish(appCtx, result, message, reason) } }
            return
        }
        val ctx = context.applicationContext
        val prefs = PrefsHelper.getMdmPrefs(ctx)
        val pkg: String?
        val wasRunning: Boolean
        synchronized(stateLock) {
            if (finishing) {
                if (!finishingNoticeActive) {
                    NivutAccessibilityService.instance?.overlayManager?.hideBlockingMessageOverlay()
                }
                return
            }
            pkg = prefs.getString(KEY_PKG, null)
            wasRunning = isRunning(ctx)
            finishing = true
            finishRunnable?.let { mainHandler.removeCallbacks(it) }
            restoreRunnable?.let { mainHandler.removeCallbacks(it) }
            finishRunnable = null
            restoreRunnable = null
        }

        // What must be known about the flow BEFORE clearing it.
        val route = currentRoute(ctx)
        // The mode is cleared further below along with the package; everything that follows uses this copy.
        val installMode = isInstallMode(ctx)
        val stageAlCerrar = prefs.getString(KEY_STAGE, STAGE_IDLE)
        // A TIME close says where it got stuck (it used to always be "took too long").
        val effectiveReason = reason ?: message
            ?: if (result == RESULT_TIMEOUT) UpdateRoutePlanner.timeoutReasonForStage(stageAlCerrar) else null
        // The user-facing text for a timeout names the stage in the user's language.
        val timeoutNotice = timeoutNoticeForStage(ctx, stageAlCerrar)
        val versionDespues = if (!pkg.isNullOrBlank()) {
            val vn = versionNameOf(ctx, pkg)
            val vc = versionCodeOf(ctx, pkg)
            if (vc >= 0L) "$vn ($vc)" else ""
        } else ""

        // The last log step: the outcome, with its reason. It goes BEFORE clearing the package (step does
        // not note without an open flow, except evenIfIdle).
        if (!pkg.isNullOrBlank()) {
            val kind = when (result) {
                RESULT_UPDATED, RESULT_UP_TO_DATE -> UpdateStepLog.OK
                RESULT_CANCELLED -> UpdateStepLog.WARN
                else -> UpdateStepLog.ERROR
            }
            val texto = when (result) {
                RESULT_UPDATED -> when {
                    installMode && versionDespues.isNotEmpty() -> ctx.getString(R.string.upd_step_done_installed_ver, versionDespues)
                    installMode -> ctx.getString(R.string.upd_step_done_installed)
                    versionDespues.isNotEmpty() -> ctx.getString(R.string.upd_step_done_updated_ver, versionDespues)
                    else -> ctx.getString(R.string.upd_step_done_updated)
                }
                RESULT_UP_TO_DATE ->
                    ctx.getString(if (installMode) R.string.upd_step_done_already_installed else R.string.upd_step_done_up_to_date)
                RESULT_CANCELLED -> ctx.getString(R.string.upd_step_cancelled)
                else -> ctx.getString(
                    if (installMode) R.string.upd_step_ended_no_install else R.string.upd_step_ended_no_update,
                    result,
                    if (!effectiveReason.isNullOrBlank()) ": $effectiveReason" else "."
                )
            }
            step(ctx, kind, texto, evenIfIdle = true)
        }

        Log.i(TAG, "Closing update flow: result=$result pkg=$pkg running=$wasRunning route=$route")

        PlayUpdateSessionWatcher.stop(ctx)
        val service = NivutAccessibilityService.instance
        service?.stopUpdateTicker()

        val cierre = prefs.edit()
            .remove(KEY_PKG)
            .remove(KEY_MODE)
            .putBoolean(KEY_IN_PROGRESS, false)
            .putString(KEY_STAGE, STAGE_IDLE)
            .remove(KEY_DETAIL)
            .remove(KEY_BASE_VERSION)
            .putInt(KEY_PROGRESS, -1)
        // A close WITHOUT a flow (forceCleanup from "Cancel" with everything already clean, or the old alarm
        // of an already ended flow) does not overwrite the result of the last real flow: it used to replace it
        // with "CANCELLED" / "TIMEOUT" of an empty package, and the admin view lost the reason of the last
        // real update.
        if (!pkg.isNullOrBlank()) {
            cierre.putString(KEY_VERSION_AFTER, versionDespues)
                .putString(KEY_LAST_MODE, if (installMode) MODE_INSTALL else MODE_UPDATE)
                .putString(KEY_LAST_RESULT, result)
                .putString(KEY_LAST_RESULT_PKG, pkg)
                .putString(KEY_LAST_RESULT_REASON, effectiveReason ?: "")
                .putLong(KEY_LAST_RESULT_AT, System.currentTimeMillis())
        }
        cierre.apply()

        // A Play store install that ended well: the store notes what it installed (to be able to pause it if
        // the store closes) and applies that app's "no web". It goes BEFORE refreshing the kiosk: the newly
        // installed app enters its list.
        if (installMode && !pkg.isNullOrBlank()) {
            try {
                PlayStoreManager.afterInstallFlow(ctx, pkg, result)
            } catch (e: Exception) {
                Log.w(TAG, "Could not record the Play store install: ${e.message}")
            }
        }

        // If the Android Auto install or update ended, install any missing stubs.
        if (pkg == org.nivut.app.mdm.AndroidAutoStubs.PKG_ANDROID_AUTO &&
            (result == RESULT_UPDATED || result == RESULT_UP_TO_DATE)
        ) {
            try {
                org.nivut.app.mdm.AndroidAutoStubInstaller.ensureInstalledForAndroidAuto(ctx)
            } catch (e: Exception) {
                Log.w(TAG, "Could not trigger Android Auto stub install: ${e.message}")
            }
        }

        // If Google Play had entered the kiosk list for this update, it leaves now (the flow is already marked
        // closed, so the list is built without it).
        if (route == ROUTE_PLAY_STORE) refreshKioskForUpdate(ctx)

        // Restore setUninstallBlocked synchronously on closing the flow, without waiting for the 5.6 s the
        // notice takes to read. That way, if the process dies while the final notice shows, the app is not
        // left with uninstall blocked forever.
        restorePreviousUninstallBlock(ctx)

        service?.invalidateFlagsCache()
        service?.resetUpdateSession()

        val label = if (!pkg.isNullOrBlank()) appLabel(ctx, pkg) else ctx.getString(R.string.upd_label_default)
        val finalNotice = if (installMode) when (result) {
            // An install flow: UP_TO_DATE should not happen (it does not start if already installed).
            RESULT_UP_TO_DATE -> message ?: ctx.getString(R.string.upd_result_install_up_to_date, label)
            RESULT_UPDATED -> message ?: ctx.getString(R.string.upd_result_install_done, label)
            RESULT_CANCELLED -> message ?: ctx.getString(R.string.upd_result_install_cancelled)
            RESULT_ERROR -> message ?: ctx.getString(R.string.upd_result_install_error)
            RESULT_TIMEOUT -> message ?: timeoutNotice
            RESULT_NO_SPACE -> message ?: ctx.getString(R.string.upd_result_install_no_space, label)
            RESULT_NEEDS_ACCOUNT -> message ?: ctx.getString(R.string.upd_result_needs_account)
            RESULT_NOT_AVAILABLE -> message ?: ctx.getString(R.string.upd_result_install_not_available, label)
            RESULT_STORE_ERROR -> message ?: ctx.getString(R.string.upd_result_store_error)
            else -> message
        } else when (result) {
            RESULT_UP_TO_DATE -> message ?: ctx.getString(R.string.upd_result_update_up_to_date, label)
            RESULT_UPDATED -> message ?: ctx.getString(R.string.upd_result_update_done)
            RESULT_CANCELLED -> message ?: ctx.getString(R.string.upd_result_update_cancelled)
            RESULT_ERROR -> message ?: ctx.getString(R.string.upd_result_update_error)
            RESULT_TIMEOUT -> message ?: timeoutNotice
            RESULT_NO_SPACE -> message ?: ctx.getString(R.string.upd_result_update_no_space, label)
            RESULT_NEEDS_ACCOUNT -> message ?: ctx.getString(R.string.upd_result_needs_account)
            RESULT_NOT_AVAILABLE -> message ?: ctx.getString(R.string.upd_result_update_not_available, label)
            RESULT_STORE_ERROR -> message ?: ctx.getString(R.string.upd_result_store_error)
            else -> message
        }

        // The notification-bar notice. On the store route it is the ONLY thing the user sees (there was no
        // black screen), and on the Google Play route it closes the "unlock the phone" one if left on.
        if (route == ROUTE_HOSTED && !pkg.isNullOrBlank() && !finalNotice.isNullOrBlank()) {
            notifyUser(ctx, label, finalNotice, null, ongoing = false)
        } else {
            cancelUserNotification(ctx)
        }

        val showNoticeOnOverlay = !finalNotice.isNullOrBlank() &&
            service?.overlayManager?.isBlockingMessageVisible() == true

        if (showNoticeOnOverlay) {
            service?.overlayManager?.updateBlockingMessage(
                title = label,
                subtitle = finalNotice
            )
            // So the final notice does not sit on top of an old bar ("Could not..." at 45 %).
            service?.overlayManager?.updateBlockingProgress(null)
        }

        // A notice that explains WHAT TO DO (free space, set up the account) must stay on screen long enough
        // to read. 1.8 s is enough for "done" and not for a two-line sentence.
        val needsReading = result == RESULT_NO_SPACE || result == RESULT_NEEDS_ACCOUNT ||
            result == RESULT_NOT_AVAILABLE || result == RESULT_STORE_ERROR ||
            result == RESULT_ERROR
        val delayMs = if (!showNoticeOnOverlay) 0L else if (needsReading) 5000L else 1800L

        synchronized(stateLock) {
            finishingNoticeActive = showNoticeOnOverlay || route == ROUTE_PLAY_STORE
        }

        val outerRunnable = Runnable {
            var innerPosted = false
            try {
                Safe.guard("updateFlow.finishOuter") {
                    synchronized(stateLock) { finishRunnable = null }
                    service?.overlayManager?.hideBlockingMessageOverlay()
                    service?.overlayManager?.clearBlockingSteps()

                    // Go back HOME only if Google Play was opened (it is to take it off the front). On the store route
                    // the user was using the phone: sending them home would close what they had open for no reason. Same
                    // if the flow never chose a route.
                    if (route == ROUTE_PLAY_STORE) {
                        try {
                            if (service != null) {
                                service.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
                            } else {
                                val home = Intent(Intent.ACTION_MAIN).apply {
                                    addCategory(Intent.CATEGORY_HOME)
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                ctx.startActivity(home)
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "Could not go back to home: ${e.message}")
                        }
                    }

                    val innerRunnable = Runnable {
                        try {
                            Safe.guard("updateFlow.finishInner") {
                                synchronized(stateLock) { restoreRunnable = null }
                                try {
                                    PolicyManager(ctx).restoreInstallRestrictions()
                                } catch (e: Exception) {
                                    Log.e(TAG, "Error restaurando restricciones: ${e.message}")
                                }
                                restorePreviousUninstallBlock(ctx)

                                cancelWatchdog(ctx)
                                releaseWake()
                                NivutAccessibilityService.instance?.overlayManager?.hideBlockingMessageOverlay()
                            }
                        } finally {
                            synchronized(stateLock) {
                                finishing = false
                                finishingNoticeActive = false
                            }
                        }
                    }
                    synchronized(stateLock) { restoreRunnable = innerRunnable }
                    innerPosted = mainHandler.postDelayed(innerRunnable, RESTORE_DELAY_MS)
                }
            } finally {
                if (!innerPosted) {
                    synchronized(stateLock) {
                        finishing = false
                        finishingNoticeActive = false
                    }
                }
            }
        }
        synchronized(stateLock) { finishRunnable = outerRunnable }
        mainHandler.postDelayed(outerRunnable, delayMs)

        if (!finalNotice.isNullOrBlank() && result != RESULT_UPDATED) {
            try {
                mainHandler.post {
                    Safe.guard("updateFlow.finishToast") {
                        android.widget.Toast.makeText(ctx, finalNotice, android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                // Toast from a context without UI: not critical.
            }
        }
    }

    /**
     * Called by the 10-minute watchdog and by anyone who suspects hung state. It restores even if the
     * preferences already say nothing is in progress, because the classic symptom was exactly that: clean
     * preferences and the overlay still on screen.
     */
    fun forceCleanup(context: Context, result: String) {
        val ctx = context.applicationContext
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { Safe.guard("updateFlow.forceCleanup") { forceCleanup(ctx, result) } }
            return
        }
        synchronized(stateLock) {
            finishRunnable?.let { mainHandler.removeCallbacks(it) }
            restoreRunnable?.let { mainHandler.removeCallbacks(it) }
            finishRunnable = null
            restoreRunnable = null
            finishing = false
            finishingNoticeActive = false
        }
        finish(ctx, result, null)
    }

    // ──────────────────────────────────────────────
    // Watchdog / pantalla / sincronizacion
    // ──────────────────────────────────────────────

    private fun watchdogPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, PackageReceiver::class.java).apply { action = ACTION_TIMEOUT }
        return PendingIntent.getBroadcast(
            context,
            WATCHDOG_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun armWatchdog(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val at = SystemClock.elapsedRealtime() + WATCHDOG_TIMEOUT_MS
        val pi = watchdogPendingIntent(context)
        // This alarm is the LAST guarantee that the black screen is removed and the device locks again if
        // everything else fails: the process dies, the ticker stops when the accessibility service rebinds
        // (see NivutAccessibilityService.onServiceConnected), or the main thread hangs. It must be scheduled
        // NO MATTER WHAT.
        //
        // WHY IT IS NO LONGER A PLAIN setExactAndAllowWhileIdle. Since Android 12 (API 31), setExact* and
        // setExactAndAllowWhileIdle require the exact-alarm permission; without it the call throws
        // SecurityException. The Manifest declared NONE, so on Android 12/13/14 the exception fell into the
        // catch and the watchdog alarm was NEVER scheduled: the flow's final backup was off SILENTLY, which is
        // exactly the kind of silence this subsystem must avoid. Now: (1) the Manifest declares
        // USE_EXACT_ALARM + SCHEDULE_EXACT_ALARM; (2) canScheduleExactAlarms is still checked live, because
        // an OEM may revoke it; (3) if exact is not possible, it falls back to setAndAllowWhileIdle, which
        // needs NO permission and still fires in Doze (the system may shift it a few minutes, tolerable for a
        // 10-minute cap).
        try {
            val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
            if (canExact) {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
                Log.w(TAG, "No exact-alarm permission: watchdog scheduled inexact (setAndAllowWhileIdle)")
            }
        } catch (e: Exception) {
            // Last resort: inexact, which requires no permission. Better a watchdog that slips a few minutes than
            // no watchdog.
            try {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
            } catch (e2: Exception) {
                Log.w(TAG, "Could not schedule the watchdog, not even inexact: ${e2.message}")
            }
        }
    }

    fun cancelWatchdog(context: Context) {
        try {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.cancel(watchdogPendingIntent(context))
        } catch (e: Exception) {
            Log.w(TAG, "Could not cancel the watchdog: ${e.message}")
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null

    private fun wakeScreen(context: Context) {
        try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            if (pm.isInteractive) return
            val existing = wakeLock
            if (existing != null && existing.isHeld) return
            @Suppress("DEPRECATION")
            val wl = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP or
                    PowerManager.ON_AFTER_RELEASE,
                "Nivut:UpdateFlowWake"
            )
            wl.acquire(30_000L)
            wakeLock = wl
        } catch (e: Exception) {
            Log.w(TAG, "Could not turn the screen on: ${e.message}")
        }
    }

    private fun releaseWake() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (e: Exception) {
            // the wake lock may have expired by itself
        }
        wakeLock = null
    }

    /**
     * Notes the result of an attempt and publishes it. Also used for prior rejections, where the flow
     * never started: without it, a "no space" from the admin view was seen only as a failed command, with
     * no record of why.
     */
    fun recordResult(
        context: Context,
        result: String,
        packageName: String?,
        reason: String?,
        mode: String = MODE_UPDATE
    ) {
        val ctx = context.applicationContext
        PrefsHelper.getMdmPrefs(ctx).edit()
            .putString(KEY_LAST_RESULT, result)
            .putString(KEY_LAST_RESULT_PKG, packageName ?: "")
            .putString(KEY_LAST_RESULT_REASON, reason ?: "")
            .putString(KEY_LAST_MODE, mode)
            .putLong(KEY_LAST_RESULT_AT, System.currentTimeMillis())
            .apply()
    }


}

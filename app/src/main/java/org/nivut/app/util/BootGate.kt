package org.nivut.app.util

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import org.nivut.app.mdm.PolicyManager
import org.nivut.app.receiver.BootReceiver
import org.nivut.app.receiver.ReviveReceiver

/**
 * PROTECTED BOOT: closes the gap between the device turning on and the filter really working.
 *
 * THE PROBLEM
 * Nivut's network restrictions (ad blocking, per-app WebView, domains, per-app internet) are not
 * applied by Android: they are applied by this app's filtering VPN. And that VPN is a service like any
 * other: when the phone turns on, Android first boots the system, then delivers the boot broadcast,
 * then our service asks for the VPN interface, then establishes it. That is several seconds (more on a
 * slow device, more still if the system postpones services) and during ALL that time the device has
 * unfiltered internet.
 *
 * WHY IT IS NOT FIXED WITH `lockdown=true`
 * Android has exactly the tool for this: `setAlwaysOnVpnPackage(..., lockdown = true)` makes the SYSTEM
 * let no packet through until the VPN is connected. It is free on battery because the kernel does it.
 * But it requires the VPN to take over ALL traffic, and this VPN is a split tunnel that only routes
 * DNS: with lockdown, everything that is not DNS has no way out and the device is left without
 * internet forever, not for a few seconds. It was tried twice (see the comment in
 * `PolicyManager.setVpnConfigBlocked`). Using it requires rewriting the VPN as a full tunnel: much more
 * battery, CPU and bug surface. Still undecided.
 *
 * WHAT THIS DOES INSTEAD
 * It reuses the mechanism the app ALREADY has for "block all internet": a global proxy pointed at a dead
 * port (127.0.0.1:9999). One DevicePolicyManager call, instant, with no battery cost while set (nothing
 * runs: it is a system setting).
 *
 *   1. At boot, `BootReceiver` calls `engage` BEFORE anything else. The proxy is set in milliseconds.
 *   2. When the tunnel's read loop really starts (not when the service starts: when it is already
 *      reading packets) the VPN calls `onFilterReady`.
 *   3. `onFilterReady` removes the proxy and the device has internet, already filtered.
 *
 * WHAT IT DOES NOT DO (STATED CLEARLY)
 * `setRecommendedGlobalProxy` is a RECOMMENDED proxy. Android's normal HTTP libraries respect it
 * (WebView, Chrome, OkHttp, HttpURLConnection), i.e. the vast majority of apps. An app that opens a raw
 * socket or uses QUIC ignoring the system configuration does NOT. So it closes the front door in the
 * first seconds; it is not a firewall.
 *
 * To make it hermetic, all apps would also have to be suspended during that window
 * (`AppController.setPackagesSuspended`): it is instant and free on battery too, and it is written and
 * ready behind the `boot_gate_suspend_apps` switch, off by default because it is more invasive.
 *
 * SAFETY NET
 * If the VPN never comes up (revoked permission, system error), the device must NOT be left without
 * internet forever: after `MAX_WINDOW_MS` the Watchdog releases the block anyway and notes it. A device
 * without internet and with no way to receive an admin command has to be fetched by hand.
 *
 * THE PROXY GETTING STUCK (fixed)
 * Symptom: "sometimes the internet goes down when I have Nivut", fixed by turning the VPN off and on. A
 * forensic diagnosis on the real device found the global proxy set at `127.0.0.1:9999` with the
 * physical network perfect.
 *
 * The root cause was the Direct Boot crash of `NivutApplication` (see that file's header): the process
 * died before the Watchdog started, so **nobody ran the `tick` that releases the block**. But this
 * file's safety net was not enough either, for three defects of its own:
 *
 *   1. **`release` returned before touching the proxy if `KEY_ACTIVE` was already false.** So if the
 *      flag was lost (process dead between the `apply` and the DPM call, exception midway through
 *      `engage`, window from a previous boot) the proxy stayed set and NO code path ever looked at it
 *      again. There was no reconciliation: it remembered what we had done instead of asking the system
 *      what was there.
 *   2. **`KEY_SINCE` stores `SystemClock.elapsedRealtime`, which resets on every boot.** If a window
 *      survived a reboot, `elapsed` was NEGATIVE, `elapsed > ceiling` never held and **the 120 s ceiling
 *      never expired**. No internet indefinitely, with the window "open" forever.
 *   3. **`WatchdogWorker` (WorkManager, every 15 min) did not call `tick`.** It is the only mechanism
 *      that survives process death, i.e. the only one that could have saved the case.
 *
 * All three are fixed, and the rule **reconcile, do not remember** now applies here too:
 * `healStuckProxy` asks the system whether the proxy is set (`Settings.Global`) instead of deducing it
 * from our preference, and removes it if there is no legitimate reason for it. It is called from process
 * start, `engage`, the Watchdog `tick`, the 15-minute `WatchdogWorker` and `onFilterReady`. The
 * worst case went from "no internet until someone opens the app and touches the VPN" to "no internet
 * 15 minutes at most, and it fixes itself".
 */
object BootGate {

    private const val TAG = "Nivut_BootGate"

    /** Serializes BootGate state transitions between BootReceiver, VPN and Watchdog. */
    private val gateLock = Any()

    /** Margin over the ceiling when scheduling the safety alarm, to guarantee elapsed > ceiling. */
    private const val ALARM_SLACK_MS = 2_000L

    /** Administrator switch. On by default. */
    const val KEY_ENABLED = "boot_gate_enabled"

    /** Besides the network filter, wait for Accessibility to be active. */
    const val KEY_WAIT_ACCESSIBILITY = "boot_gate_wait_accessibility"

    /** Optional hardening: suspend apps during the window. */
    const val KEY_SUSPEND_APPS = "boot_gate_suspend_apps"

    /** We are inside the protected boot window. */
    private const val KEY_ACTIVE = "boot_gate_active"

    /**
     * The same key as [KEY_ACTIVE], exposed so `AccessibilityEnforcer` can combine the two reasons apps may
     * have to be suspended (the switch and this boot window) in one place, instead of each acting on its own
     * and stepping on each other.
     */
    const val KEY_ACTIVE_PUBLIC = KEY_ACTIVE

    /** Moment (elapsedRealtime) when the window was activated. */
    private const val KEY_SINCE = "boot_gate_since"

    /** The filtering tunnel already confirmed it is reading packets in this window. */
    private const val KEY_FILTER_READY = "boot_gate_filter_ready"

    /** Last result, to show in the admin view. */
    const val KEY_LAST_RESULT = "boot_gate_last_result"

    /**
     * Hard ceiling of the window when waiting for the NETWORK FILTER. After this it is released even if the
     * filter did not come up: better a device unfiltered for a few minutes than a device without internet
     * and with no way to receive a rescue command.
     *
     * Bringing the VPN tunnel up takes seconds; two minutes is ample.
     */
    private const val MAX_WINDOW_MS = 120_000L

    /**
     * Ceiling when waiting for ACCESSIBILITY (`boot_gate_wait_accessibility`).
     *
     * The same 2-minute ceiling used to serve both, and that was wrong: they are waits of a different
     * nature. Waiting for the filter is waiting for a service to start (seconds). Waiting for accessibility
     * is waiting for A PERSON to go to Settings and enable it, which can take as long as it takes. With 2
     * minutes, whoever tested rebooted the device, took a little while to look, and by then the block had
     * released itself: it looked as if the switch did nothing.
     *
     * There is still a ceiling, on purpose: a device without internet cannot receive a rescue command.
     * 30 minutes is plenty of time to enable it and not much to be left stranded.
     */
    private const val MAX_ACCESSIBILITY_WINDOW_MS = 30 * 60 * 1000L

    /**
     * The dead-port proxy used both by this protected boot and by the "block internet" switch
     * (`PolicyManager.setInternetBlocked`).
     *
     * They are here so it can be RECOGNIZED in the system configuration, not only set. It is the difference
     * between "I think I removed it" and "the system says it is not there".
     */
    private const val GATE_PROXY_HOST = "127.0.0.1"
    private const val GATE_PROXY_PORT = "9999"

    fun isEnabled(context: Context): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        synchronized(gateLock) {
            PrefsHelper.getMdmPrefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
            if (!enabled) release(context, "interruptor apagado")
        }
    }

    fun isActive(context: Context): Boolean =
        PrefsHelper.getMdmPrefs(context).getBoolean(KEY_ACTIVE, false)

    fun lastResult(context: Context): String =
        PrefsHelper.getMdmPrefs(context).getString(KEY_LAST_RESULT, "") ?: ""

    // ──────────────────────────────────────────────────────────────────────────
    // PROXY RECONCILIATION
    // ──────────────────────────────────────────────────────────────────────────

    /**
     * Does the system have the dead-port proxy set RIGHT NOW?
     *
     * `Settings.Global` is asked, which is what the system really applies, instead of deducing it from our
     * preferences. That is the point: the preference can lie (process dead midway, window from another
     * boot), the system setting cannot.
     *
     * BOTH ways Android stores this are checked, because they vary by version and manufacturer: the
     * `global_http_proxy_host` / `global_http_proxy_port` pair and the `http_proxy` string ("host:port").
     * On a real Android 13 device the dump showed exactly this:
     *
     *     http_proxy=null
     *     global_http_proxy_host=127.0.0.1
     *     global_http_proxy_port=9999
     *
     * So looking only at `Settings.Global.HTTP_PROXY` (which looks like the "right" key for being the public
     * constant) would have given `false` in exactly the real case to detect. Checking both costs nothing and
     * does not depend on the version.
     *
     * Cost: `Settings.Global` reads are cached in the process by `NameValueCache` with generation tracking,
     * so after the first they come from memory unless the table changed. They are still ordered to cut as
     * early as possible: in the normal case (no proxy) it is two reads.
     *
     * On any read failure it returns `false` on purpose: this value only enables REMOVING the proxy, never
     * setting it, so when in doubt nothing is touched.
     */
    fun isGateProxyPresent(context: Context): Boolean = try {
        val cr = context.contentResolver
        val host = android.provider.Settings.Global
            .getString(cr, "global_http_proxy_host")?.trim()

        if (host == GATE_PROXY_HOST &&
            android.provider.Settings.Global.getString(cr, "global_http_proxy_port")?.trim() ==
            GATE_PROXY_PORT
        ) {
            true
        } else {
            android.provider.Settings.Global
                .getString(cr, android.provider.Settings.Global.HTTP_PROXY)?.trim() ==
                "$GATE_PROXY_HOST:$GATE_PROXY_PORT"
        }
    } catch (e: Exception) {
        false
    }

    /**
     * Is there a protected boot window open AND still in time?
     *
     * It is the only legitimate reason this module may have the network closed. Mind `elapsed < 0`:
     * [KEY_SINCE] stores `SystemClock.elapsedRealtime`, which resets on every device boot. A window that
     * survived a reboot gives a negative `elapsed`, which used to make the ceiling NEVER expire and leave the
     * device without internet forever. A negative time is not "just started": it is "from another boot",
     * i.e. expired.
     */
    private fun isWindowLegitimatelyOpen(context: Context): Boolean {
        val prefs = PrefsHelper.getMdmPrefs(context)
        if (!prefs.getBoolean(KEY_ACTIVE, false)) return false
        val since = prefs.getLong(KEY_SINCE, 0L)
        if (since <= 0L) return false
        val elapsed = SystemClock.elapsedRealtime() - since
        if (elapsed < 0L) return false
        val techo = if (stillWaitingForAccessibility(context)) {
            MAX_ACCESSIBILITY_WINDOW_MS
        } else {
            MAX_WINDOW_MS
        }
        return elapsed <= techo
    }

    /**
     * Removes the dead-port proxy if it was left set with no legitimate reason.
     *
     * It is the last-resort safety net: the only function of the module that does NOT trust any flag of ours
     * to decide whether there is something to clean. It looks at the real system state and compares. It is
     * idempotent and cheap (one `Settings.Global` read; in the normal case, which is 99.99% of the time, it
     * exits right there without touching anything else).
     *
     * It does NOT touch the proxy if:
     *  - ours is not the one set (a real corporate proxy may be configured);
     *  - the administrator has "block internet" on deliberately;
     *  - there is a protected boot window open and still in time.
     *
     * @return true if an orphan proxy actually had to be cleaned.
     */
    fun healStuckProxy(context: Context, reason: String): Boolean = synchronized(gateLock) {
        try {
            if (!isGateProxyPresent(context)) return@synchronized false

            val policy = PolicyManager(context)
            if (policy.isInternetBlocked()) return@synchronized false
            if (isWindowLegitimatelyOpen(context)) {
                // If the safety alarm fired early or while we are legitimately still waiting for Accessibility
                // (extended 30-min window), evaluate whether it can be released now or re-arm the alarm so the safety
                // net is not lost.
                if (reason == "alarma de seguridad") {
                    val waitingAccessibility = stillWaitingForAccessibility(context)
                    if (!waitingAccessibility) {
                        val filterReady = PrefsHelper.getMdmPrefs(context).getBoolean(KEY_FILTER_READY, false) ||
                            org.nivut.app.service.NivutVpnService.isTunnelRunning
                        if (!BootReceiver.shouldVpnBeRunning(context) || filterReady) {
                            release(context, "filter ready (safety alarm)")
                            return@synchronized true
                        }
                    }
                    armSafetyAlarm(context)
                }
                return@synchronized false
            }

            android.util.Log.w(
                TAG,
                "Orphan proxy detected ($GATE_PROXY_HOST:$GATE_PROXY_PORT) without a valid " +
                    "protected boot window. Releasing the network ($reason)."
            )
            policy.setNetworkGateBlocked(false)

            PrefsHelper.getMdmPrefs(context).edit()
                .putBoolean(KEY_ACTIVE, false)
                .putString(KEY_LAST_RESULT, "proxy huerfano liberado ($reason)")
                .apply()

            cancelSafetyAlarm(context)

            // Do not leave apps suspended by a window that no longer exists.
            try {
                AccessibilityEnforcer.reconcileNow(context)
            } catch (ignored: Exception) {
            }
            true
        } catch (e: Exception) {
            android.util.Log.w(TAG, "healStuckProxy: ${e.message}")
            false
        }
    }

    // ──────────────────────────────────────────────────────────────────────────

    /**
     * Closes the network preventively. Called by `BootReceiver` as early as possible. Idempotent and cheap:
     * if it does not apply, it exits right away.
     */
    fun engage(context: Context) = synchronized(gateLock) {
        try {
            // In Direct Boot (LOCKED_BOOT_COMPLETED, before the user unlocks for the first time) credential-encrypted
            // storage is not mounted yet, so preferences cannot be read and any attempt throws. It is not needed
            // either: until then user apps cannot even start. BootReceiver receives both broadcasts, so the block is
            // applied at BOOT_COMPLETED.
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                val um = context.getSystemService(android.os.UserManager::class.java)
                if (um != null && !um.isUserUnlocked) return@synchronized
            }

            if (org.nivut.app.provisioning.RomAutoEnroll.isOfflineRomMode()) {
                healStuckProxy(context, "modo offline ROM")
                return@synchronized
            }

            // First of all, clean an orphan proxy from a previous boot. It goes UP HERE, before all the early exits
            // below, precisely because the dangerous case is that one of them cuts in: if `engage` leaves without
            // opening a window but the previous boot left the proxy set, nobody is watching and the device boots
            // without internet.
            healStuckProxy(context, "boot")

            val policy = PolicyManager(context)

            // With Nivut suspended the administrator lifted everything on purpose.
            if (policy.isNivutSuspended()) return@synchronized
            if (!isEnabled(context)) return@synchronized

            // The administrator already had "block internet" set by hand: there is nothing to add and, above all,
            // it must not be touched on release.
            if (policy.isInternetBlocked()) return@synchronized

            // Check the LIVE state of both requirements (VPN and Accessibility): if the tunnel is already running
            // AND Accessibility is not missing (already active or not awaited), the dead-port proxy is not set. It
            // avoids 20-120 s cuts at boot when Always-On VPN and Accessibility came up before BOOT_COMPLETED.
            val waitingFilter = BootReceiver.shouldVpnBeRunning(context) &&
                !org.nivut.app.service.NivutVpnService.isTunnelRunning
            val waitingAccessibility = stillWaitingForAccessibility(context)
            if (!waitingFilter && !waitingAccessibility) {
                android.util.Log.i(
                    TAG,
                    "Filtro VPN y Accesibilidad ya listos (o no requeridos): omitiendo bloqueo preventivo de red."
                )
                return@synchronized
            }

            val prefs = PrefsHelper.getMdmPrefs(context)
            prefs.edit()
                .putBoolean(KEY_ACTIVE, true)
                .putLong(KEY_SINCE, SystemClock.elapsedRealtime())
                .putBoolean(KEY_FILTER_READY, !waitingFilter)
                .putString(KEY_LAST_RESULT, "en curso")
                .apply()

            policy.setNetworkGateBlocked(true)
            armSafetyAlarm(context)

            // Why apps are suspended here.
            //
            // The global proxy alone, when what is awaited is ACCESSIBILITY, is not noticeable: the user reboots,
            // opens WhatsApp, and WhatsApp opens anyway (the proxy stops HTTP traffic of the standard libraries, it
            // does not prevent an app from starting nor cover raw sockets). From outside, the "also wait for
            // Accessibility" switch seemed to do nothing.
            //
            // When what is awaited is for A PERSON to enable accessibility, the block has to be something visible.
            // Suspending apps is instant, free on battery (the system does it, not us) and fully reversible.
            //
            // For the network filter wait, on the other hand, only the proxy is kept: it lasts seconds and that was
            // explicitly judged enough.
            val suspendApps = prefs.getBoolean(KEY_SUSPEND_APPS, false) || waitingAccessibility
            if (suspendApps) {
                try {
                    // It is delegated to the reconciler instead of calling setBrowsersSuspended(true) (which would
                    // overwrite the admin's permanent `browsers_suspended` preference).
                    AccessibilityEnforcer.reconcileNow(context)
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "Could not suspend apps at boot: ${e.message}")
                }
            }

            android.util.Log.i(
                TAG,
                "Arranque protegido ACTIVO (esperaFiltro=$waitingFilter " +
                    "esperaAccesibilidad=$waitingAccessibility)."
            )
        } catch (e: Exception) {
            android.util.Log.e(TAG, "Failed to activate protected boot: ${e.message}")
            // When in doubt, do not leave the device closed.
            try { release(context, "error al activar") } catch (ignored: Exception) { }
        }
    }

    /**
     * Called by `NivutVpnService` when the tunnel's read loop is already reading. It is the only moment at
     * which it can be stated that the filter is working: the service being "started" is not enough,
     * `establish` may have returned null.
     */
    fun onFilterReady(context: Context) = synchronized(gateLock) {
        try {
            if (!isActive(context)) {
                // The tunnel is reading and no window is open: if an orphan proxy was left, this is the best possible
                // moment to remove it (the filter is already working, there is nothing to wait for).
                //
                // It is also what the owner used to do BY HAND to unstick the device: turn the VPN off and on. It used
                // to work only when the `KEY_ACTIVE` flag was still set; if lost, not even that helped. Now the manual
                // path always works, and the same path fires by itself every time the VPN is re-established.
                healStuckProxy(context, "tunnel reading, no window open")
                return@synchronized
            }
            // It is NOTED that the filter came up, not only released.
            //
            // Without this flag there was a real hole: with `boot_gate_wait_accessibility` on and the VPN needed,
            // the filter came up, this function exited without releasing (accessibility missing), and when the user
            // later enabled accessibility `tick` had no way to know the filter was already ready. It ended up
            // releasing by expiry and with the wrong message ("expired without confirming the filter"), several
            // seconds late and lying to the admin view.
            PrefsHelper.getMdmPrefs(context).edit().putBoolean(KEY_FILTER_READY, true).apply()

            if (stillWaitingForAccessibility(context)) {
                android.util.Log.i(TAG, "Network filter ready, but Accessibility is missing: staying closed.")
                return@synchronized
            }
            release(context, "filter ready")
        } catch (e: Exception) {
            android.util.Log.w(TAG, "onFilterReady: ${e.message}")
        }
    }

    /**
     * Called by the Watchdog on every cycle (every 20 s). It covers two cases `onFilterReady` cannot cover
     * alone: Accessibility becoming active AFTER the filter, and the filter never coming up (the window
     * expires).
     */
    fun tick(context: Context) = synchronized(gateLock) {
        try {
            if (!isActive(context)) {
                // It used to just return here, and that was the hole: with the window already closed NOBODY ever
                // looked at the proxy again. If the step of removing it was lost (process dead between the `apply`
                // and the DPM call, a DevicePolicyManager exception, a window from a previous boot), the device stayed
                // without internet indefinitely.
                //
                // It costs one Settings.Global read every 20 s, and in the normal case (no proxy set) it exits right there.
                healStuckProxy(context, "ciclo del Watchdog")
                return@synchronized
            }

            val since = PrefsHelper.getMdmPrefs(context).getLong(KEY_SINCE, 0L)
            val elapsed = SystemClock.elapsedRealtime() - since
            val waitingAccessibility = stillWaitingForAccessibility(context)
            // Two different ceilings because they are two different waits. See the comment of
            // MAX_ACCESSIBILITY_WINDOW_MS.
            val techo = if (waitingAccessibility) MAX_ACCESSIBILITY_WINDOW_MS else MAX_WINDOW_MS

            // `elapsed < 0` means the window comes from ANOTHER device boot: KEY_SINCE stores `elapsedRealtime`,
            // which goes back to zero on reboot. Before, that case entered no branch (`elapsed > ceiling` is false
            // with a negative number), so the ceiling NEVER expired and the block stayed set forever.
            if (since <= 0L || elapsed < 0L || elapsed > techo) {
                val motivo = when {
                    since <= 0L || elapsed < 0L -> "window from a previous boot"
                    waitingAccessibility -> "expired without Accessibility being enabled"
                    else -> "expired without confirming the filter"
                }
                android.util.Log.w(TAG, "Protected boot window expired ($motivo); releasing.")
                release(context, motivo)
                return@synchronized
            }

            if (waitingAccessibility) return@synchronized

            // Reaching here, accessibility is no longer an obstacle. It is released if the network filter is not
            // needed, or if it already confirmed it is working.
            val filterReady = PrefsHelper.getMdmPrefs(context).getBoolean(KEY_FILTER_READY, false) ||
                org.nivut.app.service.NivutVpnService.isTunnelRunning
            if (!BootReceiver.shouldVpnBeRunning(context)) {
                release(context, "no network filter pending")
            } else if (filterReady) {
                release(context, "filter ready")
            }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "tick: ${e.message}")
        }
    }

    private fun stillWaitingForAccessibility(context: Context): Boolean {
        val prefs = PrefsHelper.getMdmPrefs(context)
        if (!prefs.getBoolean(KEY_WAIT_ACCESSIBILITY, false)) return false
        return !isAccessibilityServiceActive(context)
    }

    /**
     * Reopens the network. Idempotent.
     *
     * This was the costliest defect of the whole module. The first line used to be
     * `if (!prefs.getBoolean(KEY_ACTIVE, false)) return`: so if the flag already showed off, this function
     * left **without even checking whether the proxy was still set**. There are several ways to reach that
     * combination (flag off + proxy set): the process dying between the `apply` below and the
     * DevicePolicyManager call, the DPM throwing, the window coming from another boot. In any of those the
     * device was left without internet and **no code path ever looked again**.
     *
     * Now the quick exit requires both: window closed AND proxy absent. The quick exit is still cheap (one
     * `Settings.Global` read), and the normal case ("nothing set") exits as fast as before.
     */
    fun release(context: Context, reason: String) = synchronized(gateLock) {
        val prefs = PrefsHelper.getMdmPrefs(context)
        if (!prefs.getBoolean(KEY_ACTIVE, false) && !isGateProxyPresent(context)) return@synchronized

        prefs.edit()
            .putBoolean(KEY_ACTIVE, false)
            .putString(KEY_LAST_RESULT, reason)
            .apply()

        cancelSafetyAlarm(context)

        try {
            val policy = PolicyManager(context)
            // Do not override an internet block set deliberately by the administrator.
            if (!policy.isInternetBlocked()) {
                policy.setNetworkGateBlocked(false)
            }
            // App suspension is handled by the reconciler: there is no active boot window any more, so if the
            // switch does not ask for it either, it releases them respecting the administrator's permanent policies
            // (`browsers_suspended`, `system_webview_suspended`, `suspend_<pkg>`).
            AccessibilityEnforcer.reconcileNow(context)
        } catch (e: Exception) {
            android.util.Log.e(TAG, "Failed to release protected boot: ${e.message}")
        }
        android.util.Log.i(TAG, "Arranque protegido LIBERADO ($reason).")
    }

    /**
     * Schedules an exact alarm (or high priority in Doze) in the system AlarmManager. It is the
     * hardware/system safety net: if the Nivut process dies, is closed by the user or suffers an ANR during
     * boot before releasing the proxy, the AlarmManager wakes ReviveReceiver so healStuckProxy releases
     * the network.
     */
    fun armSafetyAlarm(context: Context) {
        try {
            val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val prefs = PrefsHelper.getMdmPrefs(context)
            val since = prefs.getLong(KEY_SINCE, 0L)
            val timeoutMs = if (stillWaitingForAccessibility(context)) {
                MAX_ACCESSIBILITY_WINDOW_MS
            } else {
                MAX_WINDOW_MS
            }
            val now = SystemClock.elapsedRealtime()
            // ALARM_SLACK_MS (+2 s) is added to the real expiry to guarantee that when the alarm rings
            // `elapsed > ceiling` is true and healStuckProxy releases immediately.
            val triggerAt = if (since > 0L && now >= since) {
                (since + timeoutMs + ALARM_SLACK_MS).coerceAtLeast(now + ALARM_SLACK_MS)
            } else {
                now + timeoutMs + ALARM_SLACK_MS
            }
            val intent = Intent(context, ReviveReceiver::class.java).apply {
                action = BootReceiver.ACTION_BOOT_GATE_TIMEOUT
            }
            val pi = PendingIntent.getBroadcast(
                context,
                9922,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
                if (canExact) {
                    am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                } else {
                    am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                }
            } else {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }
            val delaySec = ((triggerAt - now).coerceAtLeast(0L)) / 1000L
            android.util.Log.i(TAG, "Boot safety alarm scheduled at ${delaySec}s.")
        } catch (e: Exception) {
            android.util.Log.w(TAG, "Could not arm boot safety alarm: ${e.message}")
        }
    }

    /** Cancels the safety alarm if the network was released normally. */
    fun cancelSafetyAlarm(context: Context) {
        try {
            val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val intent = Intent(context, ReviveReceiver::class.java).apply {
                action = BootReceiver.ACTION_BOOT_GATE_TIMEOUT
            }
            val pi = PendingIntent.getBroadcast(
                context,
                9922,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            am.cancel(pi)
        } catch (e: Exception) {
            // ignorar
        }
    }

    /**
     * Is OUR accessibility service active?
     *
     * It delegates to `AccessibilityEnforcer` on purpose: it is THE only place in the project that answers
     * that question. Before, this read the `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES` string on its
     * own, which does not reflect the master accessibility switch and changes in steps during a transition,
     * so protected boot and the Watchdog could hold different opinions about the same thing at the same
     * instant. A single source of truth.
     */
    fun isAccessibilityServiceActive(context: Context): Boolean =
        AccessibilityEnforcer.isServiceRunning(context)
}

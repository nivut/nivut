package org.nivut.app.service

import android.net.ConnectivityManager
import android.net.Network
import android.net.VpnService
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.ParcelFileDescriptor
import android.os.Build
import android.system.OsConstants
import org.nivut.app.dns.isBlockRule
import org.nivut.app.mdm.PerAppInternetBlockPolicy
import org.nivut.app.mdm.WebViewBlockManager
import org.nivut.app.mdm.WebViewPolicy
import org.nivut.app.util.AdBlocker
import org.nivut.app.util.DnsPacketParser
import org.nivut.app.util.IpPacketParser
import org.nivut.app.util.NetworkForwarder
import org.nivut.app.util.PrefsHelper
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.RejectedExecutionException

class NivutVpnService : VpnService() {

    companion object {
        /**
         * Hot-path logs (one log PER PACKET). Keep `false` in production.
         *
         * `Log.i` is not free: it builds the string and writes to the system log buffer. This ran on the
         * ONLY thread that reads the tunnel, so every millisecond spent there is a millisecond in which no
         * app can resolve a domain. As a `const val false`, R8 removes the whole blocks from release builds.
         */
        private const val VERBOSE = false

        /**
         * Tunnel MTU. Raised above the usual 1500 on purpose.
         *
         * Only DNS traffic goes through here (the tunnel is split: only the resolver IPs are routed). With
         * MTU 1500, a large DNS response (DNSSEC, many records, EDNS0 advertising 4096) produced a packet
         * larger than the interface, which the kernel silently drops: the query got no answer. The symptom
         * is "some sites do not load" while everything else works. Raising the MTU affects no other traffic.
         * If `establish` rejects it on some device, it falls back to 1500.
         */
        private const val TUNNEL_MTU = 4000
        private const val TUNNEL_MTU_FALLBACK = 1500

        // ──────────────────────────────────────────────────────────────────────────
        // TUNNEL ADDRESSES: SINGLE SOURCE OF TRUTH
        //
        // They used to be written by hand here AND in `NetworkForwarder.TUNNEL_ADDRESSES`. That duplicate
        // once caused a full internet outage: the upstream resolver exclusion list had `10.0.0.1` but NOT
        // `fd00::1`, so the filter could end up sending queries to itself. Now there is one place and
        // `NetworkForwarder` reads it from here.
        //
        // THE /32 MASK (and /128 on IPv6) IS NOT A PROBLEM. Measured on a real device (Android 16): after a
        // clean boot the system installs ALL TEN requested IPv4 routes, `10.0.0.1/32` included:
        //     10.0.0.1 dev tun0 table 1056 proto static scope link
        // So Android does NOT require the destination of an on-link route to belong to the interface's
        // subnet. DO NOT change this to /24: besides fixing nothing, `10.0.0.0/24` is one of the most common
        // home LAN ranges (several ISPs' default gateway is literally `10.0.0.1`), and routing the whole /24
        // to the tunnel (which drops everything that is not UDP/53) would leave devices on those networks
        // without internet.
        // ──────────────────────────────────────────────────────────────────────────
        const val TUNNEL_DNS_V4 = "10.0.0.1"
        const val TUNNEL_ADDR_V4 = "10.0.0.2"
        const val TUNNEL_DNS_V6 = "fd00::1"
        const val TUNNEL_ADDR_V6 = "fd00::2"

        /**
         * Wait between tearing the tunnel down and bringing it up again.
         *
         * THIS CONSTANT FIXES THE ROOT CAUSE OF "THE INTERNET GOES DOWN". Do not lower it to 0 "because it
         * is faster": see the long comment in `scheduleRestart`.
         */
        private const val RESTART_SETTLE_MS = 2_000L

        /** Same as above, but for a self-repair: it gets more margin. */
        private const val HEAL_SETTLE_MS = 3_500L

        private const val NOTIFICATION_ID = 9002
        private const val NETWORK_RESTART_DEBOUNCE_MS = 8_000L

        @Volatile private var instance: NivutVpnService? = null

        @JvmStatic
        fun syncForegroundIfRunning() {
            instance?.syncForegroundFromPolicy(resetFallback = true)
        }

        private val GIF_TOKENS = setOf("tenor", "giphy", "gboard-stickers")
        private val WILDCARD_V4: InetAddress = InetAddress.getByAddress(ByteArray(4))
        private val WILDCARD_V6: InetAddress = InetAddress.getByAddress(ByteArray(16))

        // Most common public DNS resolvers and known IP endpoints of DoH/DoT. Capturing them as /32 and
        // /128 sends through the tunnel both direct UDP/53 and DoH/DoT attempts by literal IP (which are
        // dropped because they are not UDP/53).
        internal val KNOWN_PUBLIC_DNS_V4 = listOf(
            "8.8.8.8", "8.8.4.4",                           // Google
            "1.1.1.1", "1.0.0.1",                           // Cloudflare
            "1.1.1.2", "1.0.0.2", "1.1.1.3", "1.0.0.3",     // Cloudflare Security / Family
            "9.9.9.9", "149.112.112.112",                   // Quad9
            "9.9.9.10", "149.112.112.10",                   // Quad9 Unsecured
            "9.9.9.11", "149.112.112.11",                   // Quad9 ECS
            "208.67.222.222", "208.67.220.220",             // OpenDNS
            "208.67.222.123", "208.67.220.123",             // OpenDNS FamilyShield
            "94.140.14.14", "94.140.15.15",                 // AdGuard DNS
            "94.140.14.15", "94.140.15.16",                 // AdGuard Family
            "94.140.14.140", "94.140.14.141",               // AdGuard Unfiltered
            "45.90.28.0", "45.90.30.0",                     // NextDNS
            "185.228.168.9", "185.228.169.9",               // CleanBrowsing Security
            "185.228.168.10", "185.228.169.11",             // CleanBrowsing Adult
            "185.228.168.168", "185.228.169.168",           // CleanBrowsing Family
            "194.242.2.2", "194.242.2.3", "194.242.2.4",    // Mullvad
            "76.76.2.0", "76.76.10.0",                      // ControlD Unfiltered
            "76.76.2.1", "76.76.10.1",                      // ControlD Malware
            "76.76.2.2", "76.76.10.2",                      // ControlD Ads/Trackers
            "223.5.5.5", "223.6.6.6"                        // AliDNS
        )
        internal val KNOWN_PUBLIC_DNS_V6 = listOf(
            "2001:4860:4860::8888", "2001:4860:4860::8844", // Google
            "2001:4860:4860::6464", "2001:4860:4860::64",   // Google DNS64
            "2606:4700:4700::1111", "2606:4700:4700::1001", // Cloudflare
            "2606:4700:4700::1112", "2606:4700:4700::1002", // Cloudflare Security
            "2606:4700:4700::1113", "2606:4700:4700::1003", // Cloudflare Family
            "2620:fe::fe", "2620:fe::9",                    // Quad9
            "2620:fe::10", "2620:fe::fe:10",                // Quad9 Unsecured
            "2620:fe::11", "2620:fe::fe:11",                // Quad9 ECS
            "2620:119:35::35", "2620:119:53::53",           // OpenDNS
            "2620:119:35::123", "2620:119:53::123",         // OpenDNS FamilyShield
            "2a10:50c0::ad1:ff", "2a10:50c0::ad2:ff",       // AdGuard DNS
            "2a10:50c0::bad1:ff", "2a10:50c0::bad2:ff",     // AdGuard Family
            "2a10:50c0::1:ff", "2a10:50c0::2:ff",           // AdGuard Unfiltered
            "2a07:a8c0::", "2a07:a8c1::",                   // NextDNS
            "2a0d:2a00:1::", "2a0d:2a00:2::",               // CleanBrowsing Security
            "2a0d:2a00:1::1", "2a0d:2a00:2::1",             // CleanBrowsing Adult
            "2a0d:2a00:1::2", "2a0d:2a00:2::2",             // CleanBrowsing Family
            "2a07:e340::2", "2a07:e340::3", "2a07:e340::4", // Mullvad
            "2606:1a40::", "2606:1a40:1::",                 // ControlD
            "2400:3200::1", "2400:3200:baba::1"             // AliDNS
        )

        // ──────────────────────────────────────────────────────────────────────────
        // ANDROID AUTO OUTSIDE THE TUNNEL
        //
        // SYMPTOM. With Nivut active, Android Auto does not connect to the car ("Communication error 21 -
        // Connecting to a VPN may prevent Android Auto from starting"). Error 21 is a GENERIC communication
        // failure with the car; the VPN sentence is the suspicion Android Auto adds.
        //
        // WHY. WIRED Android Auto works with a VPN: it goes over USB and does not use the network. WIRELESS
        // does not: it uses Bluetooth only to find the car's Wi-Fi, and then everything goes over that
        // Wi-Fi. Android Auto must open its sockets on that network, and a VPN without `allowBypass`
        // (this one) does not let the apps it covers pick another network. That this tunnel only captures
        // DNS changes nothing: it is the device's always-on VPN, so it covers ALL apps.
        //
        // FIX. Take Android Auto out of the tunnel with `addDisallowedApplication`, like Nivut itself. An
        // excluded app "uses the network as if the VPN were not there". It is the recommended exit for any
        // VPN (split tunneling).
        //
        // IT WORKS BECAUSE THE VPN RUNS WITHOUT LOCKDOWN: `setAlwaysOnVpnPackage(..., false)` in
        // PolicyManager, and DISALLOW_CONFIG_VPN prevents turning it on from Settings. In user reports,
        // excluding Android Auto was NOT enough while Android's "kill switch" (lockdown) was on. If it ever
        // moves to lockdown=true, retest Android Auto: the documented exit is the `lockdownAllowlist` of
        // `setAlwaysOnVpnPackage` (Android 10+).
        //
        // COST TO THE FILTER: practically none. ONLY the Android Auto app is excluded (no browser or
        // WebView). Apps projected to the car (Maps, Waze, Spotify, WhatsApp, the Assistant) run in THEIR
        // processes and stay filtered exactly the same.
        //
        // `com.google.android.gms` does NOT go in THIS list. It leaves the tunnel only in Profile 2 (for the
        // Google account and sync), decided by `InternetAccessPolicy.plan`; and in that profile the STRICT
        // mode of GoogleAccountWebPolicy bounces "Manage your Google account" via Accessibility, because DNS
        // no longer sees it. Nor `allowBypass`: it would let ANY app leave the filter just by binding to Wi-Fi.
        //
        // A DEVICE WITHOUT ANDROID AUTO DOES NOT LOSE THE FILTER (verified in Android's code):
        //  - The docs say `addDisallowedApplication` throws NameNotFoundException if the app is missing: it is
        //    caught below and we continue.
        //  - On recent Android, `Builder.verifyApp` does not even look at the result, so it does not throw.
        //  - The system (`Vpn.getAppUid`/`getAppsUids`) converts the name to a UID with its own identity,
        //    returns -1 if it does not exist and SKIPS it. `establish` does not fail.
        // If Android Auto is installed AFTER the tunnel is up, it is excluded at the next re-establishment
        // at the latest (network change, repair or reboot). On Android 10+ it comes preinstalled anyway.
        // ──────────────────────────────────────────────────────────────────────────
        private val ANDROID_AUTO_PACKAGES = listOf(
            "com.google.android.projection.gearhead" // Android Auto
        )

        /**
         * Is the tunnel really reading packets in this process?
         *
         * `BootReceiver.ensureVpnRunning` called `startForegroundService(NivutVpnService)` on EVERY 20 s
         * Watchdog cycle while any policy asked for the VPN, i.e. always. Each call is a Binder transaction
         * against ActivityManagerService and an `onStartCommand` that ends in `startVpn`, which takes
         * `lifecycleLock` and exits through `if (running) return`. Wasted work 4,320 times a day.
         *
         * This mirror of the `running` field lets whoever is about to start the service ask WITHOUT paying
         * the IPC. It is a mirror, not the source of truth: it is updated along with `running`, and if the
         * process dies it goes back to `false` when the class reloads, so it can never say "up" after a reboot.
         */
        @Volatile
        var isTunnelRunning: Boolean = false

        /**
         * In-memory cache of supported packages with per-app internet blocking active. Invalidated when the
         * policy changes or rules reload without restarting the tunnel.
         */
        @Volatile
        private var perAppBlockedPackagesCache: Set<String>? = null
        private val installedAppsEpoch = java.util.concurrent.atomic.AtomicLong(0L)

        @JvmStatic
        fun invalidatePerAppInternetCache() {
            perAppBlockedPackagesCache = null
            installedAppsEpoch.incrementAndGet()
        }

        @JvmStatic
        fun invalidateInstalledAppsCache() {
            installedAppsEpoch.incrementAndGet()
            perAppBlockedPackagesCache = null
        }

        // ══════════════════════════════════════════════════════════════════════════
        // TUNNEL HEALTH
        //
        // WHY THIS EXISTS. "Is the filter working?" used to be answered with `isTunnelRunning`, which only
        // says whether the THREAD is alive. The thread can be perfectly alive, blocked in `read`, on a
        // tunnel the system routes no packet to: that is exactly what was measured on a real device (the VPN
        // network's rules pointed to the route table of a previous `tun0`, which no longer existed and was
        // empty). For the user that is "the internet went down"; for Nivut, all green.
        //
        // The symptom had FIVE different causes over the project's life and all broke this same single
        // point. The sixth would have happened too. So instead of one more patch, the missing MEASUREMENT is
        // added, so the seventh is detected and repaired by itself.
        //
        // COST: two atomic counters (one per packet read, one per response written) and a comparison inside
        // the 20 s cycle the Watchdog ALREADY runs. Zero new threads, wakeups or system calls.
        // ══════════════════════════════════════════════════════════════════════════

        /** Packets read from the tunnel since the current one was established. */
        val tunnelPacketsIn = java.util.concurrent.atomic.AtomicLong(0L)

        /** Real UDP/53 DNS queries read from the tunnel since the current one was established. */
        val tunnelDnsQueriesIn = java.util.concurrent.atomic.AtomicLong(0L)

        /** DNS queries forwarded upstream that finished an attempt on the current tunnel. */
        val tunnelForwardedQueriesIn = java.util.concurrent.atomic.AtomicLong(0L)

        /** Real DNS responses received from upstream and written to the tunnel. */
        val tunnelUpstreamResponsesOut = java.util.concurrent.atomic.AtomicLong(0L)

        /** Local block responses (0.0.0.0 / :: / NODATA) written to the tunnel. */
        val tunnelBlockedResponsesOut = java.util.concurrent.atomic.AtomicLong(0L)

        /** Total DNS responses written back to the tunnel (legacy). */
        val tunnelResponsesOut = java.util.concurrent.atomic.AtomicLong(0L)

        /** `elapsedRealtime` when the loop really started reading. 0 = not reading. */
        @Volatile
        var tunnelReadyAtMs: Long = 0L

        /** Self-repairs done in this process lifetime. Reported to the admin tool. */
        @Volatile
        var tunnelHeals: Int = 0

        @Volatile
        private var lastHealAtMs: Long = 0L

        const val HEALTH_OK = "OK"
        const val HEALTH_OFF = "APAGADO"
        const val HEALTH_UNKNOWN = "SIN_DATOS"
        const val HEALTH_NO_CAPTURE = "SIN_CAPTURA"
        const val HEALTH_NO_UPSTREAM = "SIN_SALIDA"

        /**
         * How long to wait before believing "not one packet came in".
         *
         * With the screen on and a validated network, a normal Android resolves domains all the time by
         * itself (connectivity checks, FCM, syncs). Two and a half minutes without A SINGLE packet in those
         * conditions is not a quiet device: it is a tunnel not receiving traffic.
         */
        private const val CAPTURE_GRACE_MS = 150_000L

        /** Between self-repairs. Avoids a restart loop if the problem is something else. */
        private const val HEAL_COOLDOWN_MS = 300_000L

        /** Called by `NetworkForwarder` when it finishes each upstream query attempt. */
        @JvmStatic
        fun noteUpstreamQuery() {
            tunnelForwardedQueriesIn.incrementAndGet()
        }

        /** Called by `NetworkForwarder` when it writes a real upstream response to the tunnel. */
        @JvmStatic
        fun noteUpstreamResponse() {
            tunnelUpstreamResponsesOut.incrementAndGet()
            tunnelResponsesOut.incrementAndGet()
        }

        /** Called by `NetworkForwarder` when it writes a local block response to the tunnel. */
        @JvmStatic
        fun noteBlockedResponse() {
            tunnelBlockedResponsesOut.incrementAndGet()
            tunnelResponsesOut.incrementAndGet()
        }

        /** Backward-compatibility alias for `noteUpstreamResponse`. */
        @JvmStatic
        fun noteTunnelResponse() {
            noteUpstreamResponse()
        }

        internal fun evaluateTunnelHealth(
            tunnelRunning: Boolean,
            readyAtMs: Long,
            nowElapsedMs: Long,
            screenOn: Boolean,
            hasPhysicalNetwork: Boolean,
            packetsIn: Long,
            forwardedQueriesIn: Long,
            upstreamResponsesOut: Long
        ): String {
            if (!tunnelRunning) return HEALTH_OFF
            if (readyAtMs == 0L) return HEALTH_UNKNOWN
            if (nowElapsedMs - readyAtMs < CAPTURE_GRACE_MS) return HEALTH_UNKNOWN
            if (!screenOn) return HEALTH_UNKNOWN
            if (!hasPhysicalNetwork) return HEALTH_UNKNOWN

            if (packetsIn == 0L) return HEALTH_NO_CAPTURE
            if (forwardedQueriesIn > 0L && upstreamResponsesOut == 0L) return HEALTH_NO_UPSTREAM
            return HEALTH_OK
        }

        /**
         * Is the tunnel really filtering?
         *
         * Always returns `HEALTH_UNKNOWN` when the question cannot be answered honestly: tunnel just
         * brought up, screen off (the device may be in Doze resolving nothing, which is normal), or no
         * validated physical network (no network, no queries to capture). On purpose: a false positive
         * costs a tunnel restart, which is a couple of seconds without resolving for the WHOLE device.
         * Better to stay quiet than guess.
         */
        @JvmStatic
        fun tunnelHealth(context: android.content.Context): String = evaluateTunnelHealth(
            tunnelRunning = isTunnelRunning,
            readyAtMs = tunnelReadyAtMs,
            nowElapsedMs = android.os.SystemClock.elapsedRealtime(),
            screenOn = isScreenOn(context),
            hasPhysicalNetwork = hasValidatedPhysicalNetwork(context),
            packetsIn = tunnelPacketsIn.get(),
            forwardedQueriesIn = tunnelForwardedQueriesIn.get(),
            upstreamResponsesOut = tunnelUpstreamResponsesOut.get()
        )

        /**
         * If the tunnel is broken, it repairs itself: the same off-and-on the owner used to do by hand, but
         * automatic and with the wait the system needs to release the old interface (see `scheduleRestart`).
         *
         * Called by the 20 s cycle of `WatchdogForegroundService`.
         */
        // ── SLIDING WINDOW ──────────────
        //
        // `tunnelHealth` looks at counters ACCUMULATED since the tunnel came up: once ONE response passes,
        // it stays OK forever. So a tunnel that worked and THEN broke (queries enter but none returns) was
        // never repaired by itself. This measures the same over the last WINDOW_MS: if in that window at
        // least WINDOW_MIN_QUERIES queries went upstream and NO upstream response came out, the outbound
        // path is broken NOW. Local blocks (0.0.0.0) do NOT count as healthy upstream responses.
        private const val WINDOW_MS = 120_000L
        private const val WINDOW_MIN_QUERIES = 8L
        @Volatile private var windowStartAtMs = 0L
        @Volatile private var windowPacketsAtStart = 0L
        @Volatile private var windowResponsesAtStart = 0L

        internal fun evaluateWindowedUpstreamBroken(now: Long, inNow: Long, outNow: Long): Boolean {
            // Counters that went down = new tunnel: the window starts from zero.
            if (windowStartAtMs == 0L || inNow < windowPacketsAtStart || outNow < windowResponsesAtStart) {
                windowStartAtMs = now
                windowPacketsAtStart = inNow
                windowResponsesAtStart = outNow
                return false
            }
            if (now - windowStartAtMs < WINDOW_MS) return false
            val entraron = inNow - windowPacketsAtStart
            val salieron = outNow - windowResponsesAtStart
            windowStartAtMs = now
            windowPacketsAtStart = inNow
            windowResponsesAtStart = outNow
            return entraron >= WINDOW_MIN_QUERIES && salieron == 0L
        }

        private fun windowedUpstreamBroken(): Boolean = evaluateWindowedUpstreamBroken(
            now = android.os.SystemClock.elapsedRealtime(),
            inNow = tunnelForwardedQueriesIn.get(),
            outNow = tunnelUpstreamResponsesOut.get()
        )

        internal fun resetTelemetryForTest() {
            tunnelPacketsIn.set(0L)
            tunnelDnsQueriesIn.set(0L)
            tunnelForwardedQueriesIn.set(0L)
            tunnelUpstreamResponsesOut.set(0L)
            tunnelBlockedResponsesOut.set(0L)
            tunnelResponsesOut.set(0L)
            windowStartAtMs = 0L
            windowPacketsAtStart = 0L
            windowResponsesAtStart = 0L
            tunnelReadyAtMs = 0L
        }

        @JvmStatic
        fun healIfBroken(context: android.content.Context) {
            if (!isTunnelRunning) {
                windowStartAtMs = 0L
                return
            }
            val nowFast = android.os.SystemClock.elapsedRealtime()
            val readyAt = tunnelReadyAtMs
            if (readyAt == 0L || nowFast - readyAt < CAPTURE_GRACE_MS) {
                windowStartAtMs = 0L
                return
            }
            val pktIn = tunnelPacketsIn.get()
            val fwdIn = tunnelForwardedQueriesIn.get()
            val upOut = tunnelUpstreamResponsesOut.get()
            // Fast path without IPC: if it already captured packets and upstream is not at zero, only the
            // sliding window is checked (and if it fails, screen/network are confirmed with tunnelHealth).
            var health: String
            if (pktIn > 0L && (fwdIn == 0L || upOut > 0L)) {
                if (!windowedUpstreamBroken()) return
                health = tunnelHealth(context)
                if (health != HEALTH_OK) {
                    windowStartAtMs = 0L
                    return
                }
                health = HEALTH_NO_UPSTREAM
                windowStartAtMs = 0L
            } else {
                health = tunnelHealth(context)
                if (health != HEALTH_OK) {
                    windowStartAtMs = 0L
                } else if (windowedUpstreamBroken()) {
                    health = HEALTH_NO_UPSTREAM
                    windowStartAtMs = 0L
                }
            }
            if (health != HEALTH_NO_CAPTURE && health != HEALTH_NO_UPSTREAM) return

            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastHealAtMs < HEAL_COOLDOWN_MS) return
            lastHealAtMs = now
            tunnelHeals++

            android.util.Log.w(
                "NivutVPN",
                "Tunel en mal estado ($health): paquetes=${tunnelPacketsIn.get()} " +
                    "upstreamIn=${tunnelForwardedQueriesIn.get()} " +
                    "upstreamOut=${tunnelUpstreamResponsesOut.get()} " +
                    "bloqueadas=${tunnelBlockedResponsesOut.get()}. Auto-reparacion #$tunnelHeals."
            )
            try {
                val intent = Intent(context, NivutVpnService::class.java).apply {
                    action = "HEAL_VPN"
                }
                org.nivut.app.util.ManagedServiceStarter.start(context, intent)
            } catch (e: Exception) {
                android.util.Log.w("NivutVPN", "Could not request self-repair: ${e.message}")
            }
        }

        /** `isInteractive` exists since API 20 and the project's `minSdk` is 24: no branches. */
        private fun isScreenOn(context: android.content.Context): Boolean = try {
            context.getSystemService(android.os.PowerManager::class.java)?.isInteractive == true
        } catch (e: Exception) {
            false
        }

        /**
         * Is there any physical (non-VPN) network the system has VALIDATED?
         *
         * `TRANSPORT_VPN` is discarded on purpose and plain `cm.activeNetwork` is not used: that is exactly
         * the trap behind one of the outage causes.
         */
        private fun hasValidatedPhysicalNetwork(context: android.content.Context): Boolean = try {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            var found = false
            if (cm != null) {
                @Suppress("DEPRECATION")
                for (net in cm.allNetworks) {
                    val caps = cm.getNetworkCapabilities(net) ?: continue
                    if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) continue
                    if (caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                        found = true
                        break
                    }
                }
            }
            found
        } catch (e: Exception) {
            false
        }

        internal fun isEligiblePhysicalNetworkChange(
            hasCaps: Boolean,
            isVpnTransport: Boolean,
            handle: Long,
            lastHandle: Long
        ): Boolean {
            if (!hasCaps || isVpnTransport) return false
            if (handle == 0L || handle == lastHandle) return false
            return true
        }

        internal fun shouldTriggerTrailingRestart(
            targetHandle: Long,
            lastHandle: Long,
            livePhysicalHandle: Long
        ): Boolean {
            if (targetHandle == 0L || targetHandle == lastHandle) return false
            if (livePhysicalHandle != 0L &&
                (livePhysicalHandle == lastHandle || livePhysicalHandle != targetHandle)
            ) {
                return false
            }
            return true
        }
    }

    @Volatile private var vpnInterface: ParcelFileDescriptor? = null
    @Volatile private var running = false
    @Volatile private var destroyed = false
    @Volatile private var promotedByFallback = false
    @Volatile private var activeMtu: Int = TUNNEL_MTU
    private val lifecycleLock = Any()
    private lateinit var connectivityManager: ConnectivityManager
    private var dnsExecutor: java.util.concurrent.ExecutorService? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var lastNetworkRestartAtMs: Long = 0L
    @Volatile private var pendingNetworkHandle: Long = 0L

    /** For the wait between tearing down and bringing up the tunnel. See `scheduleRestart`. */
    private val restartHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /**
     * Until when a re-establishment is in progress.
     *
     * Without this the wait in `scheduleRestart` can skip itself: during those seconds `isTunnelRunning`
     * is `false`, so if the 20 s Watchdog cycle lands in the window, `BootReceiver.ensureVpnRunning`
     * starts the service and the tunnel is created BEFORE time, again on top of the dying interface,
     * which is exactly the bug the wait prevents. With the mark, `startVpn` refuses to start while
     * the wait is running.
     */
    @Volatile private var restartPendingUntilMs: Long = 0L

    private val pendingStart = Runnable {
        restartPendingUntilMs = 0L
        if (destroyed) return@Runnable
        try {
            startVpn()
        } catch (e: Exception) {
            android.util.Log.e("NivutVPN", "Failed to re-establish the tunnel after the wait: ${e.message}")
        }
    }

    private val trailingNetworkRestart = Runnable {
        val targetHandle = pendingNetworkHandle
        pendingNetworkHandle = 0L
        if (destroyed) return@Runnable
        val livePhysHandle = currentPhysicalNetworkHandle()
        if (!shouldTriggerTrailingRestart(targetHandle, lastNetworkHandle, livePhysHandle)) {
            return@Runnable
        }
        val isCurrentlyRunning = synchronized(lifecycleLock) { running && !destroyed }
        if (!isCurrentlyRunning) return@Runnable
        if (!org.nivut.app.receiver.BootReceiver.shouldVpnBeRunning(this)) return@Runnable
        android.util.Log.i("NivutVPN", "Applying deferred re-establishment after a burst of network changes.")
        lastNetworkRestartAtMs = android.os.SystemClock.elapsedRealtime()
        lastNetworkHandle = targetHandle
        val transport = describePhysicalTransport(targetHandle)
        val reason = if (transport != null) {
            "cambio de conectividad ($transport, diferido)"
        } else {
            "cambio de conectividad (diferido)"
        }
        scheduleRestart(RESTART_SETTLE_MS, reason)
    }

    private fun isVpnOrUnknownNetwork(network: Network): Boolean {
        val caps = try {
            connectivityManager.getNetworkCapabilities(network)
        } catch (_: Exception) {
            null
        }
        return caps == null || caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
    }

    private fun currentPhysicalNetworkHandle(): Long {
        try {
            connectivityManager.activeNetwork?.let { active ->
                val caps = connectivityManager.getNetworkCapabilities(active)
                if (caps != null && !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                    val h = active.networkHandle
                    if (h != 0L) return h
                }
            }
            var fallbackInternetHandle = 0L
            @Suppress("DEPRECATION")
            for (net in connectivityManager.allNetworks) {
                val caps = connectivityManager.getNetworkCapabilities(net) ?: continue
                if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) continue
                if (!caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
                val h = net.networkHandle
                if (h == 0L) continue
                if (caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    return h
                }
                if (fallbackInternetHandle == 0L) {
                    fallbackInternetHandle = h
                }
            }
            return fallbackInternetHandle
        } catch (_: Exception) {
            return 0L
        }
    }

    private fun describePhysicalTransport(preferredHandle: Long): String? {
        return try {
            val active = connectivityManager.activeNetwork
            val activeCaps = active?.let { connectivityManager.getNetworkCapabilities(it) }
                ?.takeUnless { it.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) }

            @Suppress("DEPRECATION")
            val byHandleCaps = if (preferredHandle != 0L) {
                connectivityManager.allNetworks
                    .firstOrNull { net ->
                        try { net.networkHandle == preferredHandle } catch (_: Exception) { false }
                    }
                    ?.let { connectivityManager.getNetworkCapabilities(it) }
                    ?.takeUnless { it.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) }
            } else {
                null
            }

            @Suppress("DEPRECATION")
            val chosenCaps = byHandleCaps ?: activeCaps ?: connectivityManager.allNetworks
                .asSequence()
                .mapNotNull { connectivityManager.getNetworkCapabilities(it) }
                .firstOrNull { caps ->
                    !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) &&
                        caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                }

            chosenCaps?.let { NetworkForwarder.transportLabelForCaps(it) }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Identifier of the last physical network seen. It avoids re-establishing the tunnel when
     * `onAvailable` fires for the same network as always (revalidations, capability changes), which
     * happens often, and each unnecessary re-establishment is a couple of seconds without resolving.
     */
    @Volatile private var lastNetworkHandle: Long = 0L

    /** Has the first onAvailable arrived since the callback was registered? */
    @Volatile private var firstDefaultNetworkSeen = false

    /**
     * Expensive instances that used to be built on EVERY DNS query. `PolicyManager` resolves the
     * DevicePolicyManager and builds a ComponentName in its constructor, and `getMdmPrefs` touches the
     * SharedPreferences manager. With an app opening that is dozens of constructions per second on
     * threads that must answer DNS fast. They are still always read fresh: PolicyManager queries the
     * preferences on every getter.
     */
    private val policyManager by lazy { org.nivut.app.mdm.PolicyManager(applicationContext) }
    private val mdmPrefs by lazy { PrefsHelper.getMdmPrefs(applicationContext) }

    /**
     * Is it necessary to find out which app made each query?
     *
     * Resolving the socket owner UID costs up to four system calls per query, and is only useful if
     * some PER-APP rule is configured. If none is (the most common setup), the result is discarded and
     * the global list applies. Cached with a short TTL so preferences are not re-read per query.
     */
    @Volatile private var needsUidLookup = false
    @Volatile private var needsUidLookupAt = 0L
    @Volatile private var needsUidLookupEpoch = -1L
    @Volatile private var perAppCacheEpoch = -1L

    @Volatile private var cachedAdBlocking = false

    /** The tunnel being built is a full one (profiles 1/2). Published when established. */
    @Volatile private var pendingFullBlock = false

    /** The active tunnel is a full one: every DNS query that arrives is from an app without internet. */
    @Volatile private var activeFullBlock = false
    @Volatile private var cachedGifsBlocked = false
    @Volatile private var cachedGoogleAccountWebBlocked = true
    @Volatile private var cachedGoogleAccountStrict = false
    @Volatile private var cachedPlayStoreNoImages = false
    @Volatile private var cachedSurgicalPlayActive = false
    private val validatedByNetworkHandle = java.util.concurrent.ConcurrentHashMap<Long, Boolean>()
    private var hotPrefsListenerRegistered = false
    private val hotPrefsListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null ||
            key == "global_ad_blocking" ||
            key == org.nivut.app.update.HageziListManager.MASTER_KEY ||
            key == "block_gifs" ||
            key == "block_google_account_web" ||
            key == org.nivut.app.mdm.GoogleAccountWebPolicy.KEY_MODE ||
            key == org.nivut.app.mdm.PlayStoreOpenModePolicy.PREF_KEY ||
            key == "surgical_play_active" ||
            key == "play_store_mode" ||
            key == "nivut_suspended"
        ) {
            refreshHotPolicyCache()
        }
    }

    private fun refreshHotPolicyCache() {
        try {
            // Active if EITHER the generic ad switch or the HaGeZi category master is on,
            // so category lists filter even without generic ad blocking.
            cachedAdBlocking = mdmPrefs.getBoolean("global_ad_blocking", false) ||
                mdmPrefs.getBoolean(org.nivut.app.update.HageziListManager.MASTER_KEY, false)
            cachedGifsBlocked = mdmPrefs.getBoolean("block_gifs", false)
            cachedGoogleAccountWebBlocked = mdmPrefs.getBoolean("block_google_account_web", true)
            cachedGoogleAccountStrict = org.nivut.app.mdm.GoogleAccountWebPolicy.isStrict(
                mdmPrefs.getString(
                    org.nivut.app.mdm.GoogleAccountWebPolicy.KEY_MODE,
                    org.nivut.app.mdm.GoogleAccountWebPolicy.MODE_NORMAL
                )
            )
            cachedPlayStoreNoImages = policyManager.isPlayStoreOpenNoImagesEffective()
            cachedSurgicalPlayActive = org.nivut.app.util.PlayStoreSurgicalManager.isActive(this)
        } catch (_: Exception) { }
    }

    private fun isPackageInstalled(pkg: String): Boolean = try {
        packageManager.getApplicationInfo(pkg, 0)
        true
    } catch (_: Exception) {
        false
    }

    private fun activePerAppInternetBlocked(): Set<String> {
        val curEpoch = installedAppsEpoch.get()
        val cached = perAppBlockedPackagesCache
        if (cached != null && perAppCacheEpoch == curEpoch) return cached
        val fresh = try {
            policyManager.getPerAppInternetBlockedPackages()
                .filterTo(LinkedHashSet()) { isPackageInstalled(it) }
        } catch (e: Exception) {
            emptySet()
        }
        perAppCacheEpoch = curEpoch
        perAppBlockedPackagesCache = fresh
        return fresh
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        // The always-on VPN is started by the system on unlock; if the process was born locked, complete
        // initialization. See NivutApplication.
        org.nivut.app.NivutApplication.ensureUnlockedInit(this, "VPN creada")
        val policyEnabled = org.nivut.app.mdm.PersistentNotificationPolicy.isEnabled(this)
        val pendingFg = org.nivut.app.mdm.PersistentNotificationPolicy.consumePendingForegroundStart(
            NivutVpnService::class.java.name
        )
        promotedByFallback = !policyEnabled && pendingFg
        if (policyEnabled || pendingFg) {
            ensureForeground()
        }
        connectivityManager = getSystemService(ConnectivityManager::class.java)
        refreshHotPolicyCache()
        if (!hotPrefsListenerRegistered) {
            try {
                mdmPrefs.registerOnSharedPreferenceChangeListener(hotPrefsListener)
                hotPrefsListenerRegistered = true
            } catch (_: Exception) { }
        }
        // Load the ad-blocking list asynchronously at startup
        AdBlocker.loadAsync(applicationContext)
        // Detect network changes (Wi-Fi <-> mobile data) to re-establish the tunnel proactively; see
        // registerNetworkWatcher below.
        registerNetworkWatcher()
    }

    private fun ensureForeground() {
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            try {
                startForeground(NOTIFICATION_ID, notification)
            } catch (_: Exception) { }
        }
    }

    private fun stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) { }
        try {
            getSystemService(android.app.NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        } catch (_: Exception) { }
    }

    /**
     * Decides between promoting to foreground (persistent notification) or running silently according
     * to `persistentNotificationsEnabled` and the caller's fallback state.
     */
    fun syncForegroundFromPolicy(resetFallback: Boolean = false) {
        if (resetFallback) promotedByFallback = false
        val policyEnabled = org.nivut.app.mdm.PersistentNotificationPolicy.isEnabled(this)
        when (org.nivut.app.mdm.PersistentNotificationPolicy.computeForegroundAction(
            policyEnabled = policyEnabled,
            requiredByCallerFallback = promotedByFallback
        )) {
            org.nivut.app.mdm.PersistentNotificationPolicy.ForegroundAction.PROMOTE_FOREGROUND -> {
                ensureForeground()
            }
            org.nivut.app.mdm.PersistentNotificationPolicy.ForegroundAction.RUN_BACKGROUND_REMOVE_NOTIFICATION -> {
                stopForegroundCompat()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent != null && intent.action != android.net.VpnService.SERVICE_INTERFACE &&
            !org.nivut.app.mdm.PersistentNotificationPolicy.isActionSync(intent)
        ) {
            promotedByFallback = intent.getBooleanExtra(
                org.nivut.app.mdm.PersistentNotificationPolicy.EXTRA_REQUIRE_FOREGROUND,
                false
            )
        } else if (intent?.action == android.net.VpnService.SERVICE_INTERFACE) {
            promotedByFallback = false
        }
        syncForegroundFromPolicy()
        val action = intent?.action
        // Who started this process (the system through always-on VPN, a START_STICKY restart, or a request
        // of ours).
        org.nivut.app.diag.DiagLog.firstEntry(
            when {
                intent == null -> "reinicio START_STICKY de la VPN"
                action == android.net.VpnService.SERVICE_INTERFACE -> "VPN siempre activa (sistema)"
                else -> "inicio de la VPN"
            }
        )
        if (intent == null && !org.nivut.app.receiver.BootReceiver.shouldVpnBeRunning(this)) {
            android.util.Log.i("NivutVPN", "START_STICKY restart ignored: no policy requires the VPN.")
            stopVpn()
            stopSelf()
            return START_NOT_STICKY
        }
        if (action == "STOP_VPN") {
            stopVpn()
            stopSelf()
            return START_NOT_STICKY
        } else if (action == "RELOAD_RULES") {
            // This used to be a RESTART_VPN: every time the administrator touched ONE DNS rule the whole tunnel
            // was torn down and brought up again. Rebuilding the tunnel to reload a Trie that is read from
            // memory on every query adds nothing, and pays the full price: a few seconds in which NO app can
            // resolve a domain, plus the risk of leaving the VPN network pointing at the old tunnel's route
            // table (see scheduleRestart).
            val isCurrentlyRunning = synchronized(lifecycleLock) { running && !destroyed }
            if (isCurrentlyRunning) {
                try {
                    org.nivut.app.NivutApplication.domainRuleManager.loadRules()
                    org.nivut.app.mdm.WhitelistManager(applicationContext).reload()
                    invalidatePerAppInternetCache()
                    refreshHotPolicyCache()
                    AdBlocker.loadAsync(applicationContext)
                    android.util.Log.i("NivutVPN", "DNS rules reloaded live (tunnel not rebuilt).")
                } catch (e: Exception) {
                    android.util.Log.w("NivutVPN", "Could not reload DNS rules: ${e.message}")
                }
            } else {
                startVpn()
            }
        } else if (action == "HEAL_VPN") {
            val isCurrentlyRunning = synchronized(lifecycleLock) { running && !destroyed }
            if (isCurrentlyRunning) {
                scheduleRestart(HEAL_SETTLE_MS, "self-repair for tunnel without traffic")
            } else {
                startVpn()
            }
        } else if (action == "RESTART_VPN") {
            val isCurrentlyRunning = synchronized(lifecycleLock) { running && !destroyed }
            if (isCurrentlyRunning) {
                scheduleRestart(RESTART_SETTLE_MS, "reinicio pedido explicitamente")
            } else {
                startVpn()
            }
        } else {
            startVpn()
        }
        return START_STICKY
    }

    private fun buildNotification(): android.app.Notification {
        val channelId = "nivut_vpn_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = android.app.NotificationChannel(
                channelId,
                getString(org.nivut.app.R.string.vpn_channel_name),
                android.app.NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(org.nivut.app.R.string.vpn_channel_desc)
                setShowBadge(false)
            }
            val manager = getSystemService(android.app.NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
        return androidx.core.app.NotificationCompat.Builder(this, channelId)
            .setContentTitle(getString(org.nivut.app.R.string.vpn_notif_title))
            .setContentText(getString(org.nivut.app.R.string.vpn_notif_text))
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
    }

    private fun startVpn() {
        synchronized(lifecycleLock) {
            if (destroyed || running) return
        }
        // A re-establishment with a wait is in progress: do not get ahead of it. See `restartPendingUntilMs`
        // and the long comment in `scheduleRestart`.
        val pendingUntil = restartPendingUntilMs
        if (pendingUntil != 0L && android.os.SystemClock.elapsedRealtime() < pendingUntil) {
            android.util.Log.i(
                "NivutVPN",
                "Start ignored: a re-establishment is in progress waiting for the " +
                    "release the old interface."
            )
            return
        }
        try {
            syncForegroundFromPolicy()

            // Reload DNS rules, whitelist, per-app block and adblocker from SharedPrefs when (re)starting the VPN
            try {
                org.nivut.app.NivutApplication.domainRuleManager.loadRules()
                org.nivut.app.mdm.WhitelistManager(applicationContext).reload()
                invalidatePerAppInternetCache()
                refreshHotPolicyCache()
                AdBlocker.loadAsync(applicationContext)
            } catch (e: Exception) {
                android.util.Log.w("NivutVPN", "Could not reload DNS rules: ${e.message}")
            }

            // Turn off private DNS so Android does not send encrypted queries over TCP 853 bypassing the VPN
            try {
                policyManager.disablePrivateDns()
            } catch (e: Exception) {
                e.printStackTrace()
            }

            // The upstream resolver is recomputed when the tunnel is established: the network may have changed
            // since last time, and keeping an old DNS is the fastest way to leave the device resolving nothing.
            NetworkForwarder.invalidateUpstreamCache()

            // Revalidate before calling establish in case onDestroy ran in parallel.
            synchronized(lifecycleLock) {
                if (destroyed || running) return
            }

            // It tries first with the large MTU and, IF AND ONLY IF the system rejects it, rebuilds the tunnel
            // with 1500. Without this retry, a device that did not accept the large MTU would return null from
            // establish and be left WITHOUT FILTER, much worse than losing a large DNS response.
            var establishedMtu = TUNNEL_MTU
            var establishedInterface = try {
                buildTunnel(TUNNEL_MTU).establish()
            } catch (e: Exception) {
                android.util.Log.w("NivutVPN", "establish() with MTU $TUNNEL_MTU threw: ${e.message}")
                null
            }
            if (establishedInterface == null) {
                android.util.Log.w(
                    "NivutVPN",
                    "The system did not accept the tunnel with MTU $TUNNEL_MTU; retrying with $TUNNEL_MTU_FALLBACK."
                )
                establishedMtu = TUNNEL_MTU_FALLBACK
                establishedInterface = try {
                    buildTunnel(TUNNEL_MTU_FALLBACK).establish()
                } catch (e: Exception) {
                    android.util.Log.w("NivutVPN", "establish() with MTU $TUNNEL_MTU_FALLBACK threw: ${e.message}")
                    null
                }
            }
            if (establishedInterface == null) {
                android.util.Log.e("NivutVPN", "Android did not authorize the VPN interface; filter not started.")
                org.nivut.app.diag.DiagLog.e("vpn", "Android did not authorize the VPN interface: the DNS filter did NOT start")
                // If the tunnel does not come up, protected boot would only find out when its 120 s ceiling
                // expires: two avoidable minutes without internet. Here we already know there will be no filter.
                try {
                    org.nivut.app.util.BootGate.release(applicationContext, "el sistema no autorizo el tunel")
                } catch (ignored: Exception) { }
                stopForegroundCompat()
                stopSelf()
                return
            }

            // ──────────────────────────────────────────────────────────────────
            // THE POOL THAT RESOLVES QUERIES
            //
            // SECOND CAUSE OF THE "WHOLE INTERNET GOES DOWN" SYMPTOM.
            //
            // This pool used to use `CallerRunsPolicy`: when the queue filled up, the query was run BY THE
            // CALLING THREAD, which is the only thread reading the tunnel. So under a burst (an app querying
            // thirty domains at once, or a slow network) the reader waited up to 3.5 s for a network answer and
            // STOPPED READING the tunnel. Meanwhile no query from any app entered the filter. It feeds itself:
            // the queue stays full, the reader stalls again, and the device stays "without internet".
            //
            // Now the reader NEVER blocks. Fixed pool of 8 threads with idle expiry (`allowCoreThreadTimeOut(true)`)
            // and a bounded queue with `DiscardPolicy`: the DNS client retries by protocol in ~1 s without
            // freezing the reader or keeping 8 fixed threads idle.
            // ──────────────────────────────────────────────────────────────────
            val newExecutor = java.util.concurrent.ThreadPoolExecutor(
                8, 8, 30L, java.util.concurrent.TimeUnit.SECONDS,
                java.util.concurrent.ArrayBlockingQueue(256),
                java.util.concurrent.ThreadPoolExecutor.DiscardPolicy()
            ).apply {
                allowCoreThreadTimeOut(true)
            }

            var abortedByLifecycle = false
            synchronized(lifecycleLock) {
                if (destroyed || running) {
                    abortedByLifecycle = true
                } else {
                    vpnInterface = establishedInterface
                    activeFullBlock = pendingFullBlock
                    dnsExecutor = newExecutor
                    activeMtu = establishedMtu
                    running = true
                    isTunnelRunning = true
                }
            }
            if (abortedByLifecycle) {
                try { newExecutor.shutdownNow() } catch (_: Exception) { }
                try { establishedInterface.close() } catch (_: Exception) { }
                return
            }

            val establishedPhysHandle = currentPhysicalNetworkHandle()
            if (establishedPhysHandle != 0L) {
                lastNetworkHandle = establishedPhysHandle
                firstDefaultNetworkSeen = true
            }
            restartHandler.removeCallbacks(trailingNetworkRestart)
            pendingNetworkHandle = 0L
            lastNetworkRestartAtMs = android.os.SystemClock.elapsedRealtime()
            Thread({ runFilterLoop(establishedInterface, newExecutor, establishedMtu) }, "NivutDnsFilter").start()
            android.util.Log.i("NivutVPN", "Servicio VPN iniciado exitosamente (MTU=$establishedMtu).")
            org.nivut.app.diag.DiagLog.i("vpn", "DNS tunnel established (MTU=$establishedMtu)")
        } catch (e: Exception) {
            android.util.Log.e("NivutVPN", "Error al iniciar VPN: ${e.message}")
            org.nivut.app.diag.DiagLog.e("vpn", "Error starting the VPN", e)
            try {
                org.nivut.app.util.BootGate.release(applicationContext, "error al iniciar la VPN")
            } catch (_: Exception) { }
            stopVpn()
            stopSelf()
        }
    }

    /**
     * Builds the split tunnel with the given MTU. Extracted into a function because it must be buildable
     * twice (see the MTU retry in startVpn): a `VpnService.Builder` cannot be reused after a failed
     * `establish`.
     */
    private fun buildTunnel(mtu: Int): Builder {
        val builder = Builder()
            .setSession(getString(org.nivut.app.R.string.vpn_session_name))
            .addAddress(TUNNEL_ADDR_V4, 32)
            .addDnsServer(TUNNEL_DNS_V4)
            .addRoute(TUNNEL_DNS_V4, 32) // Captura todas las consultas dirigidas al DNS virtual IPv4
            .addAddress(TUNNEL_ADDR_V6, 128)
            .addDnsServer(TUNNEL_DNS_V6)
            .addRoute(TUNNEL_DNS_V6, 128) // Captura todas las consultas dirigidas al DNS virtual IPv6
            .setBlocking(true)
            .setMtu(mtu)

        // Also capture queries aimed directly at known public resolvers (see the comment on the
        // KNOWN_PUBLIC_DNS_V4/V6 declaration above).
        KNOWN_PUBLIC_DNS_V4.forEach { dns ->
            try {
                builder.addRoute(dns, 32)
            } catch (e: Exception) {
                android.util.Log.w("NivutVPN", "Could not add public DNS route $dns: ${e.message}")
            }
        }
        KNOWN_PUBLIC_DNS_V6.forEach { dns ->
            try {
                builder.addRoute(dns, 128)
            } catch (e: Exception) {
                android.util.Log.w("NivutVPN", "Could not add public DNS route $dns: ${e.message}")
            }
        }

        // Exclude the Nivut app itself so its upstream DNS requests and the GitHub version check do not go
        // through the tunnel. This is also what makes `registerDefaultNetworkCallback` see the PHYSICAL
        // network and not ours.
        try {
            builder.addDisallowedApplication(packageName)
        } catch (e: Exception) {
            android.util.Log.w("NivutVPN", "Could not exclude the app itself from the VPN: ${e.message}")
        }

        // ── Internet split per profile (see mdm/InternetAccessPolicy.kt) ──
        //
        // Profiles 1/2: FULL tunnel (0.0.0.0/0 and ::/0). The reader drops everything that is not DNS and
        // DNS queries get a block, so covered apps are left without internet. Apps with internet (user
        // list, telephony, gms/gsf in Profile 2, Android Auto) are excluded from the tunnel and use the
        // physical network.
        // Grace: the usual DNS-only tunnel; only Android Auto is excluded.
        val plan = try {
            policyManager.getTunnelPlan()
        } catch (e: Exception) {
            android.util.Log.w("NivutVPN", "Could not compute the network plan: ${e.message}")
            null
        }
        if (plan != null && plan.fullBlock) {
            try {
                builder.addRoute("0.0.0.0", 0)
                builder.addRoute("::", 0)
            } catch (e: Exception) {
                android.util.Log.w("NivutVPN", "Could not add the full routes: ${e.message}")
            }
        }
        val exclusions = plan?.excludedPackages ?: ANDROID_AUTO_PACKAGES.toSet()
        for (pkg in exclusions) {
            if (pkg == packageName) continue
            try {
                builder.addDisallowedApplication(pkg)
            } catch (e: android.content.pm.PackageManager.NameNotFoundException) {
                // Not installed on this device: nothing to exclude.
            } catch (e: Exception) {
                android.util.Log.w("NivutVPN", "Could not exclude $pkg from the VPN: ${e.message}")
            }
        }
        pendingFullBlock = plan?.fullBlock == true

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                builder.setUnderlyingNetworks(null) // Usar las redes físicas activas del sistema (Wi-Fi / Móvil)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        return builder
    }

    private fun runFilterLoop(
        iface: ParcelFileDescriptor,
        executor: java.util.concurrent.ExecutorService,
        tunnelMtu: Int
    ) {
        var input: FileInputStream? = null
        var output: FileOutputStream? = null
        val maxResponseBytes = tunnelMtu - 48

        try {
            val stillActive = synchronized(lifecycleLock) {
                running && !destroyed && vpnInterface === iface && dnsExecutor === executor
            }
            if (!stillActive) return

            val tunnelInput = FileInputStream(iface.fileDescriptor)
            val tunnelOutput = FileOutputStream(iface.fileDescriptor)
            input = tunnelInput
            output = tunnelOutput
            val buffer = ByteArray(TUNNEL_MTU)

            // The tunnel is reading: only now is the filter real. Protected boot is told so it can lift the
            // preventive network block.
            org.nivut.app.util.BootGate.onFilterReady(applicationContext)

            // Health counters start from zero with EACH tunnel, and the grace clock starts here and not in
            // establish: what must be measured is "since this tunnel is reading", not "since the service
            // started". See the TUNNEL HEALTH block of the companion.
            tunnelPacketsIn.set(0L)
            tunnelDnsQueriesIn.set(0L)
            tunnelForwardedQueriesIn.set(0L)
            tunnelUpstreamResponsesOut.set(0L)
            tunnelBlockedResponsesOut.set(0L)
            tunnelResponsesOut.set(0L)
            windowStartAtMs = 0L
            tunnelReadyAtMs = android.os.SystemClock.elapsedRealtime()

            while (running && !destroyed && vpnInterface === iface) {
                val length = tunnelInput.read(buffer)
                if (length < 0) {
                    android.util.Log.i("NivutVPN", "TUN EOF received (length < 0), leaving the loop")
                    break
                }
                if (length == 0) {
                    try {
                        Thread.sleep(30) // Evitar ocupación inútil de CPU y salvar batería
                    } catch (e: InterruptedException) {
                        if (!running || destroyed) break
                    }
                    continue
                }

                // Counted BEFORE parsing, and ALL packets are counted, not only DNS: what this counter must prove is
                // that the system is routing traffic to the interface. If the number stays at zero, the problem is
                // not the filter but routing (see TUNNEL HEALTH).
                tunnelPacketsIn.incrementAndGet()

                if (VERBOSE) {
                    android.util.Log.i("NivutVPN", "TUN_READ: len=$length version=${(buffer[0].toInt() and 0xFF) shr 4}")
                }

                // Only decode UDP packets addressed to port 53 (DNS)
                val packet = IpPacketParser.parse(buffer, length)
                if (packet == null) {
                    if (VERBOSE) android.util.Log.i("NivutVPN", "TUN_READ: IpPacketParser.parse devolvio null")
                    continue
                }
                if (packet.protocol != IpPacketParser.PROTO_UDP || packet.destPort != 53) {
                    if (VERBOSE) {
                        android.util.Log.i("NivutVPN", "TUN_READ: No es UDP port 53 (proto=${packet.protocol} port=${packet.destPort})")
                    }
                    continue
                }
                tunnelDnsQueriesIn.incrementAndGet()

                if (!running || destroyed || executor.isShutdown) {
                    break
                }
                // If the pool is saturated, DiscardPolicy drops the query without blocking this thread; if it was
                // closed concurrently during teardown, discard without falling onto the reader thread.
                try {
                    executor.execute {
                        try {
                            handleDnsQuery(packet, tunnelOutput, maxResponseBytes)
                        } catch (e: Exception) {
                            android.util.Log.e("NivutVPN", "Error in async DNS query: ${e.message}")
                        }
                    }
                } catch (_: RejectedExecutionException) {
                    if (!running || destroyed || executor.isShutdown) break
                }
            }
        } catch (e: Exception) {
            if (running && !destroyed) {
                android.util.Log.e("NivutVPN", "Error in VPN filter loop: ${e.message}")
            }
        } finally {
            // If the thread ends unexpectedly, do not leave the service marked active. That way the watchdog
            // can start it again instead of keeping a notification with no real filter.
            val shouldStopService = synchronized(lifecycleLock) {
                if (vpnInterface === iface) {
                    running = false
                    isTunnelRunning = false
                    tunnelReadyAtMs = 0L
                    vpnInterface = null
                    dnsExecutor?.shutdownNow()
                    dnsExecutor = null
                    true
                } else {
                    false
                }
            }

            // THE CLOSE GOES AFTER THE IDENTITY CHECK, AND ONLY IF WE ARE STILL THE CURRENT TUNNEL.
            // `input`/`output` wrap the raw descriptor of `iface` without duplicating it. If this thread belongs
            // to an OLD tunnel (exactly what happens on a re-establishment), the `ParcelFileDescriptor` was
            // already closed by `stopVpn`, and the system may have reassigned that same descriptor number to
            // the NEW tunnel: closing it here would close the good tunnel. Not closing leaks nothing, because
            // the real descriptor is already closed and the two wrappers are left as garbage.
            if (shouldStopService) {
                try {
                    input?.close()
                    output?.close()
                } catch (e: Exception) {
                    android.util.Log.w("NivutVPN", "Error closing the VPN interface", e)
                }
                try {
                    iface.close()
                } catch (e: Exception) { }
                if (!destroyed && restartPendingUntilMs == 0L) {
                    stopForegroundCompat()
                    stopSelf()
                }
            }
        }
    }

    private fun handleDnsQuery(
        packet: IpPacketParser.ParsedPacket,
        output: FileOutputStream,
        maxResponseBytes: Int
    ) {
        // Profiles 1/2 (full tunnel): only queries from apps WITHOUT internet arrive here (allowed ones are
        // outside the tunnel). A block is answered instantly: there is no point resolving a name the app
        // will not be able to connect to.
        if (activeFullBlock) {
            NetworkForwarder.sendBlockedDnsResponse(packet, output)
            return
        }

        val queriedDomain = DnsPacketParser.extractQueriedDomain(packet.payload)?.lowercase()?.trimEnd('.')
        if (queriedDomain.isNullOrEmpty()) {
            // This was the ONLY filter path that failed OPEN: a query whose name could not be read was forwarded
            // unfiltered. The system resolver never builds such queries (no name, a compression pointer in the
            // question, or truncated); only an app crafting the packet by hand to evade the filter does. It is
            // answered as blocked, which is instant and leaves nobody waiting for a timeout.
            NetworkForwarder.sendBlockedDnsResponse(packet, output)
            return
        }

        if (!org.nivut.app.mdm.WhitelistManager.isLoaded()) {
            try {
                org.nivut.app.mdm.WhitelistManager(applicationContext).reload()
            } catch (e: Exception) { }
        }

        var logPackage = "desconocido"

        // Custom DNS rules: FORCE_BLOCK/FORCE_ALLOW beat any other policy (webview, adblock, gifs, etc.)
        // and are resolved right now. "Normal" BLOCK/ALLOW are NOT resolved here: they stay in
        // normalCustomRule and only apply further below, as a last resort, if no other policy already
        // decided something for this domain (see "otherPolicyDecided" below).
        val customRule = org.nivut.app.NivutApplication.domainRuleEngine.effectiveRule(queriedDomain)
        var normalCustomRule: org.nivut.app.dns.RuleType? = null
        when (customRule) {
            org.nivut.app.dns.RuleType.FORCE_BLOCK -> {
                android.util.Log.i("NivutVPN", "FORCED CUSTOM DNS BLOCK 0.0.0.0 domain=$queriedDomain app=$logPackage")
                org.nivut.app.NivutApplication.dnsActivityBuffer.record(queriedDomain, logPackage, org.nivut.app.dns.DnsAction.BLOCKED)
                NetworkForwarder.sendBlockedDnsResponse(packet, output)
                return
            }
            org.nivut.app.dns.RuleType.FORCE_ALLOW -> {
                android.util.Log.i("NivutVPN", "FORCED CUSTOM DNS ALLOW domain=$queriedDomain app=$logPackage")
                org.nivut.app.NivutApplication.dnsActivityBuffer.record(queriedDomain, logPackage, org.nivut.app.dns.DnsAction.ALLOWED)
                NetworkForwarder.forwardDnsQuery(packet, output, this, maxResponseBytes)
                return
            }
            else -> normalCustomRule = customRule
        }

        // Per-app internet block by domain for supported apps. Runs after FORCE_BLOCK/FORCE_ALLOW (to keep
        // the manual emergency exit) and before WhitelistCatalog.INFRASTRUCTURE (only for specific
        // telemetry subdomains).
        val activePerAppBlocked = activePerAppInternetBlocked()
        if (activePerAppBlocked.isNotEmpty()) {
            val matchedPerAppPkg = PerAppInternetBlockPolicy.matchedPackageForDomain(
                queriedDomain,
                activePerAppBlocked
            )
            if (matchedPerAppPkg != null) {
                android.util.Log.i(
                    "NivutVPN",
                    "🚫 BLOQUEADO INTERNET POR DOMINIOS ($matchedPerAppPkg): $queriedDomain (solicitante=$logPackage)"
                )
                org.nivut.app.NivutApplication.dnsActivityBuffer.record(
                    queriedDomain,
                    matchedPerAppPkg,
                    org.nivut.app.dns.DnsAction.BLOCKED
                )
                NetworkForwarder.sendBlockedDnsResponse(packet, output)
                return
            }
        }

        // Play Store open-without-images mode: must run BEFORE INFRASTRUCTURE (googleusercontent.com is
        // FORCE_ALLOW) and after custom FORCE_BLOCK/FORCE_ALLOW.
        if ((cachedPlayStoreNoImages || cachedSurgicalPlayActive) &&
            org.nivut.app.mdm.PlayStoreOpenModePolicy.isBlockedMediaDomain(queriedDomain)
        ) {
            android.util.Log.i("NivutVPN", "BLOCKED PLAY STORE MEDIA (no images): $queriedDomain")
            org.nivut.app.NivutApplication.dnsActivityBuffer.record(
                queriedDomain,
                logPackage,
                org.nivut.app.dns.DnsAction.BLOCKED
            )
            NetworkForwarder.sendBlockedDnsResponse(packet, output)
            return
        }

        // ─────────────────────────────────────────────────────────────────────
        // WHITELIST MODE. See mdm/WhitelistManager.kt.
        // ─────────────────────────────────────────────────────────────────────
        val whitelistDecision = org.nivut.app.mdm.WhitelistManager.decide(queriedDomain)
        val whitelistOn = org.nivut.app.mdm.WhitelistManager.isEnabledCached()
        val whitelistSimulating = org.nivut.app.mdm.WhitelistManager.isSimulationCached()

        if (whitelistDecision?.isBlockRule == true) {
            // Domain of a forbidden app, or a fixed block (Tenor, YouTube by API, DoH/proxy). Applies whether
            // the mode is on or off: forbidding an app must work by itself, without forcing the strict filter on
            // the whole device.
            android.util.Log.i("NivutVPN", "🚫 BLOQUEADO LISTA BLANCA dominio=$queriedDomain")
            org.nivut.app.NivutApplication.dnsActivityBuffer.record(queriedDomain, logPackage, org.nivut.app.dns.DnsAction.BLOCKED)
            NetworkForwarder.sendBlockedDnsResponse(packet, output)
            return
        }

        if (whitelistDecision == org.nivut.app.dns.RuleType.FORCE_ALLOW) {
            // Infrastructure: FCM, Play Store and its CDNs, captive portal, time, certificates, the admin
            // service itself. ALWAYS let through, with the mode on or off, because without this the device stops
            // being rescuable.
            org.nivut.app.NivutApplication.dnsActivityBuffer.record(queriedDomain, logPackage, org.nivut.app.dns.DnsAction.ALLOWED)
            NetworkForwarder.forwardDnsQuery(packet, output, this, maxResponseBytes)
            return
        }

        // 1. Global ad blocking (AdBlocker) if the option is enabled by the administrator
        if (cachedAdBlocking) {
            if (!AdBlocker.isReady) {
                AdBlocker.loadAsync(applicationContext)
            } else if (AdBlocker.isBlocked(queriedDomain)) {
                android.util.Log.i("NivutVPN", "BLOQUEADO ANUNCIO GLOBAL: $queriedDomain")
                org.nivut.app.NivutApplication.dnsActivityBuffer.record(queriedDomain, logPackage, org.nivut.app.dns.DnsAction.BLOCKED)
                NetworkForwarder.sendBlockedDnsResponse(packet, output)
                return
            }
        }

        // 2. Global GIF/Tenor blocking if the option is enabled by the administrator
        if (cachedGifsBlocked) {
            val labels = queriedDomain.split(".")
            val isTenorOrGiphy = GIF_TOKENS.any { token ->
                labels.any { label -> label == token || label.split("-").contains(token) }
            }
            if (isTenorOrGiphy) {
                android.util.Log.i("NivutVPN", "🚫 BLOQUEADO GIFS/STICKERS/TENOR: $queriedDomain")
                org.nivut.app.NivutApplication.dnsActivityBuffer.record(queriedDomain, logPackage, org.nivut.app.dns.DnsAction.BLOCKED)
                NetworkForwarder.sendBlockedDnsResponse(packet, output)
                return
            }
        }

        // 3. Google account settings/activity (switch ON by default, see mdm/GoogleAccountWebPolicy.kt).
        if (cachedGoogleAccountWebBlocked &&
            org.nivut.app.mdm.GoogleAccountWebPolicy.isBlockedHost(queriedDomain, cachedGoogleAccountStrict)
        ) {
            android.util.Log.i("NivutVPN", "🚫 BLOQUEADO CUENTA/ACTIVIDAD GOOGLE: $queriedDomain")
            org.nivut.app.NivutApplication.dnsActivityBuffer.record(queriedDomain, logPackage, org.nivut.app.dns.DnsAction.BLOCKED)
            NetworkForwarder.sendBlockedDnsResponse(packet, output)
            return
        }

        if (whitelistOn) {
            if (whitelistDecision == org.nivut.app.dns.RuleType.ALLOW) {
                if (!whitelistSimulating) {
                    // Domain of an allowed app (that did not fall into ads, GIFs or Google account)
                    org.nivut.app.NivutApplication.dnsActivityBuffer.record(queriedDomain, logPackage, org.nivut.app.dns.DnsAction.ALLOWED)
                    NetworkForwarder.forwardDnsQuery(packet, output, this, maxResponseBytes)
                    return
                }
                // In simulation mode we do NOT short-circuit ALLOW: we continue to apply WebViewPolicy and normal
                // DNS rules exactly as without a whitelist.
            } else {
                // It is on no list. This is where the mode does its job.
                org.nivut.app.mdm.WhitelistManager.recordAudit(queriedDomain)
                if (whitelistSimulating) {
                    if (VERBOSE) {
                        android.util.Log.d("NivutVPN", "WHITELIST (simulation) would have blocked: $queriedDomain")
                    }
                } else {
                    android.util.Log.i("NivutVPN", "WHITELIST BLOCK (not listed) domain=$queriedDomain app=$logPackage")
                    org.nivut.app.NivutApplication.dnsActivityBuffer.record(queriedDomain, logPackage, org.nivut.app.dns.DnsAction.BLOCKED)
                    NetworkForwarder.sendBlockedDnsResponse(packet, output)
                    return
                }
            }
        }

        // Resolve the socket's owner UID and package only here, right before evaluating WebViewBlockManager:
        // it avoids up to four syscalls per query for all the global branches above. Any UID < 10000 belongs
        // to netd/system (not an app).
        var ownerUid = android.os.Process.INVALID_UID
        if (needsUidLookup()) {
            ownerUid = resolveOwnerUid(packet)
            if (ownerUid != android.os.Process.INVALID_UID && ownerUid >= 10000) {
                val packageName = packageManager.getPackagesForUid(ownerUid)?.firstOrNull()
                if (packageName != null) {
                    logPackage = packageName
                }
            }
        }

        var isBlocked = false
        // Marks whether some specific policy (not the "normal" DNS rules) already made a real decision for
        // this domain. A normal (non-forced) BLOCK/ALLOW rule only applies further below while this is still
        // false: the "does not override anything else" mode, unlike FORCE_BLOCK/FORCE_ALLOW, which were
        // resolved above.
        var otherPolicyDecided = false

        if (logPackage != "desconocido") {
            if (WebViewBlockManager.isBlocked(this, logPackage)) {
                // Once the WebView block is active for this app, it governs ALL its domains (allowed or not): it
                // counts as its own decision even if the specific result is "allow".
                otherPolicyDecided = true
                val coreDomains = WebViewPolicy.getCoreDomainsFor(logPackage)
                if (coreDomains != null) {
                    // Whitelist estricta para apps conocidas (ej. Waze)
                    val isCore = coreDomains.any { queriedDomain == it || queriedDomain.endsWith(".$it") }
                    isBlocked = !isCore
                } else {
                    // Dynamic auto-whitelist based on packageName + common infrastructure for any generic app, also
                    // requiring the host not to be in the global blacklist (avoids bypass in embedded WebViews).
                    val isAllowed = !WebViewPolicy.isGloballyBlacklisted(queriedDomain) &&
                        WebViewPolicy.isDomainAllowedForGenericApp(logPackage, queriedDomain)
                    isBlocked = !isAllowed
                }
            } else if (WebViewPolicy.isGloballyBlacklisted(queriedDomain)) {
                isBlocked = true
                otherPolicyDecided = true
            }
            // THERE USED TO BE A BRANCH FOR `com.android.captiveportallogin` AND IT WAS REMOVED. DO NOT PUT IT
            // BACK: it was not badly written, it CANNOT WORK. `CaptivePortalLoginActivity` calls
            // `bindProcessToNetwork` (and `setDelegateUid` in Custom Tabs mode), pinning its traffic to the
            // physical network and bypassing the VPN by Android's design: not one of its queries reaches this
            // tunnel. On top of that, queries leave through `netd`, so the branch had two independent reasons
            // never to run. What can be done is in `mdm/CaptivePortalPolicy.kt` and is all layer 3.
        } else {
            // Fallback: if the socket UID could not be obtained (thread race / netd), apply the global blacklist
            isBlocked = WebViewPolicy.isGloballyBlacklisted(queriedDomain)
            if (isBlocked) otherPolicyDecided = true
            logPackage = "fallback-global"
        }

        // "Normal" (non-forced) DNS rules: only come into play if no other policy above already decided
        // something for this domain.
        if (!otherPolicyDecided && normalCustomRule != null) {
            isBlocked = (normalCustomRule == org.nivut.app.dns.RuleType.BLOCK)
            android.util.Log.i("NivutVPN", "Normal DNS rule applied (no other active policy) domain=$queriedDomain rule=$normalCustomRule")
        }

        // Record in the activity buffer
        org.nivut.app.NivutApplication.dnsActivityBuffer.record(
            queriedDomain,
            logPackage,
            if (isBlocked) org.nivut.app.dns.DnsAction.BLOCKED
            else org.nivut.app.dns.DnsAction.ALLOWED
        )

        if (VERBOSE) {
            android.util.Log.d(
                "NivutVPN",
                "pkg=$logPackage uid=$ownerUid dominio=$queriedDomain bloqueado=$isBlocked"
            )
        }

        if (isBlocked) {
            // Return a 0.0.0.0 response immediately to the app (0 ms) so the WebView/socket fails right away
            if (VERBOSE) {
                android.util.Log.i("NivutVPN", "VPN BLOCK 0.0.0.0 domain=$queriedDomain app=$logPackage")
            }
            NetworkForwarder.sendBlockedDnsResponse(packet, output)
        } else {
            NetworkForwarder.forwardDnsQuery(packet, output, this, maxResponseBytes)
        }
    }

    /**
     * Is there any rule that depends on knowing WHICH APP made the query?
     *
     * If not, `resolveOwnerUid` is skipped entirely. That method makes up to four
     * `getConnectionOwnerUid` calls (system calls) per query, on threads that must answer fast. With
     * no per-app rules the result changes no decision: the global branch applies anyway. The value is
     * recomputed every 10 s at most.
     */
    private fun needsUidLookup(): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        val curEpoch = installedAppsEpoch.get()
        if (needsUidLookupAt != 0L && needsUidLookupEpoch == curEpoch && now - needsUidLookupAt < 10_000L) {
            return needsUidLookup
        }
        val fresh = try {
            WebViewBlockManager.getBlockedPackages(applicationContext)
                .any { isPackageInstalled(it) }
        } catch (e: Exception) {
            true // ante la duda, resolver: es más lento pero no cambia el resultado
        }
        needsUidLookup = fresh
        needsUidLookupEpoch = curEpoch
        needsUidLookupAt = now
        return fresh
    }

    /**
     * Resolves the UID of the UDP socket by matching the source port. It uses the wildcard address of
     * the corresponding family ("0.0.0.0" on IPv4 or "::" on IPv6) since local DNS UDP sockets are
     * usually not connected to a specific IP.
     */
    private fun resolveOwnerUid(packet: IpPacketParser.ParsedPacket): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return android.os.Process.INVALID_UID
        }
        val destAddr = InetSocketAddress(packet.destIp, packet.destPort)
        val wildcardIp = if (packet.isIpv6) WILDCARD_V6 else WILDCARD_V4

        // Local address candidates for the socket lookup
        val localCandidates = listOf(
            InetSocketAddress(wildcardIp, packet.sourcePort),
            InetSocketAddress(packet.sourceIp, packet.sourcePort)
        )

        // Two attempts, WITHOUT sleeping in between.
        //
        // There used to be a `Thread.sleep(15)` between the two attempts "to let the kernel update the
        // table". The problem is where it ran: in the pool threads that resolve DNS, which are few. Sleeping
        // 15 ms per failed query capped the device at about 130 queries per second at best, and it was what
        // filled the queue and triggered the reader's brake (see the pool comment in startVpn). The four
        // system calls the loop itself makes already take longer than that wait, so the second attempt still
        // arrives "late" anyway, but without stalling anyone.
        repeat(2) {
            for (local in localCandidates) {
                try {
                    val uid = connectivityManager.getConnectionOwnerUid(
                        OsConstants.IPPROTO_UDP,
                        local,
                        destAddr
                    )
                    if (uid != android.os.Process.INVALID_UID) {
                        return uid
                    }
                } catch (e: Exception) {
                    // Ignore failures of local network calls
                }
            }
        }
        return android.os.Process.INVALID_UID
    }

    /**
     * RE-ESTABLISH THE TUNNEL WITH A WAIT IN BETWEEN.
     *
     * THIS FIXES THE ROOT CAUSE OF "THE INTERNET SOMETIMES GOES DOWN". If someone "simplifies" this back
     * to `stopVpn; startVpn`, the bug comes back. It is worth reading the full why, because it is
     * not obvious.
     *
     * WHAT HAPPENED. `stopVpn` closes the tunnel descriptor, and from there the system destroys `tun0`
     * ASYNCHRONOUSLY. `startVpn` called `establish` on the next line, so the new tunnel was created
     * while the old one was still dying. Android numbers each network's route table as
     * `1000 + interface index`, and that index changes with every new `tun0`: the system computed the
     * table number at one moment and attached the interface at another. Measured on a real device
     * (Android 16):
     *
     *     58: tun0            <- the live interface has index 58, i.e. table 1058
     *     13000: ... uidrange 0-10222  lookup 1057   <- the rules point to 1057
     *     (table 1057 does not appear once in `ip route show table all`)
     *
     * So ALL apps on the device end up on the VPN network, look for a route in an empty table, fall
     * through to Wi-Fi, and the query to the virtual DNS leaves through `wlan0` to the home router, which
     * drops it because it is an IP that does not exist on its LAN. Twelve to eighteen seconds of timeout,
     * every query, every app. Ping and TCP by direct IP keep working fine (the default route is
     * untouched) and Nivut does not notice either, because it is excluded from the tunnel.
     *
     * WHY THIS EXPLAINS THE DETAIL NOBODY COULD EXPLAIN. The owner reported from day one that "it comes
     * back by turning the VPN off and on". By hand, seconds pass between the two: the old interface
     * finishes leaving, the new one is created, and the two numbers match. That is why it always worked
     * and could never be reproduced on demand: it is a race.
     *
     * WHAT IS DONE NOW. The tunnel is brought down, the system is left to finish releasing the
     * interface, and ONLY THEN is the new one brought up. The wait is seconds and happens only on a
     * network change, a revocation or a repair: it costs no battery.
     *
     * `keepForeground` exists so the foreground notification is not dropped during the wait. Without it
     * the process is a plain service for a few seconds and the system may demote it at the worst time.
     */
    private fun scheduleRestart(settleMs: Long, reason: String) {
        if (destroyed) return
        android.util.Log.i(
            "NivutVPN",
            "Re-establishing tunnel ($reason). Waiting $settleMs ms for the system to " +
                "release the old interface before creating the new one."
        )
        org.nivut.app.diag.DiagLog.i("vpn", "Re-establishing tunnel ($reason)")
        restartHandler.removeCallbacks(trailingNetworkRestart)
        pendingNetworkHandle = 0L
        restartPendingUntilMs = android.os.SystemClock.elapsedRealtime() + settleMs
        restartHandler.removeCallbacks(pendingStart)
        stopVpn(keepForeground = true)
        if (!destroyed) {
            restartHandler.postDelayed(pendingStart, settleMs)
        } else {
            restartPendingUntilMs = 0L
        }
    }

    private fun stopVpn(keepForeground: Boolean = false) {
        val interfaceToClose: ParcelFileDescriptor?
        val executorToStop: java.util.concurrent.ExecutorService?
        synchronized(lifecycleLock) {
            running = false
            isTunnelRunning = false
            tunnelReadyAtMs = 0L
            executorToStop = dnsExecutor
            dnsExecutor = null
            interfaceToClose = vpnInterface
            vpnInterface = null
        }
        try {
            executorToStop?.shutdownNow()
        } catch (e: Exception) {
            android.util.Log.w("NivutVPN", "Error cerrando ejecutor DNS", e)
        }
        try {
            interfaceToClose?.close()
        } catch (e: Exception) {
            android.util.Log.w("NivutVPN", "Error cerrando interfaz VPN", e)
        }
        if (!keepForeground) {
            promotedByFallback = false
            stopForegroundCompat()
        }
        android.util.Log.i("NivutVPN", "Servicio VPN detenido.")
    }

    /**
     * Registers a monitor of the default physical network to re-establish the VPN tunnel on
     * connectivity changes (Wi-Fi <-> mobile data, reconnection after a drop, etc.). It relies on this
     * same app already excluding itself from its own tunnel (see addDisallowedApplication in
     * startVpn), so its "default network" reflects the real physical network and not its own VPN.
     *
     * Reason: a network change can leave the TUN interface "alive" but effectively dead (it stops routing
     * traffic) without throwing any exception inside runFilterLoop, so the external Watchdog (which
     * only checks the service is up) does not detect it. Re-establishing the VPN proactively on every
     * network change closes that gap.
     */
    private fun registerNetworkWatcher() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        try {
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val caps = try {
                        connectivityManager.getNetworkCapabilities(network)
                    } catch (_: Exception) {
                        null
                    }
                    if (caps == null || caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                        return
                    }

                    // The upstream resolver is ALWAYS recomputed: it is cheap and prevents talking to the DNS of a
                    // network that no longer exists.
                    NetworkForwarder.invalidateUpstreamCache()

                    // Re-establishing the tunnel, on the other hand, only if the network is a DIFFERENT one.
                    //
                    // `onAvailable` does not mean "you changed network": the system also calls it when revalidating the
                    // same network, regaining signal, or changing cell. Each of those calls used to tear the tunnel down
                    // and bring it up again, and during that gap no app could resolve a domain: for the user, "the
                    // internet cut out for a while".
                    val handle = try {
                        network.networkHandle
                    } catch (e: Exception) {
                        0L
                    }
                    if (handle == 0L) return
                    if (handle == lastNetworkHandle) {
                        if (pendingNetworkHandle != 0L) {
                            restartHandler.removeCallbacks(trailingNetworkRestart)
                            pendingNetworkHandle = 0L
                        }
                        if (VERBOSE) android.util.Log.i("NivutVPN", "onAvailable for the same network; tunnel not re-established.")
                        return
                    }
                    // The FIRST notification after registering the callback is not a network change: Android always
                    // sends it, with the current default network, which is the same one the tunnel is coming up on (or
                    // already came up on). Before, if it arrived with the tunnel already up (happens on slow devices),
                    // it triggered a re-establishment on EVERY service start: 2-3 s with the tunnel down, i.e.
                    // unfiltered DNS, plus the risk of the route table race. It is just noted.
                    if (!firstDefaultNetworkSeen) {
                        firstDefaultNetworkSeen = true
                        lastNetworkHandle = handle
                        return
                    }
                    if (!isEligiblePhysicalNetworkChange(
                            hasCaps = true,
                            isVpnTransport = false,
                            handle = handle,
                            lastHandle = lastNetworkHandle
                        )
                    ) {
                        return
                    }
                    android.util.Log.i("NivutVPN", "Default physical network changed; re-establishing VPN tunnel.")
                    // The handle is noted ONLY if the re-establishment actually happened or was scheduled.
                    // This callback runs on the ConnectivityThread (a thread WITH a Looper): an exception here killed
                    // the process. See util/CrashNetPolicy.kt.
                    val reestablecido = try {
                        restartVpn(handle)
                    } catch (t: Throwable) {
                        org.nivut.app.util.Safe.report("vpn.onAvailable", t)
                        false
                    }
                    if (reestablecido) {
                        lastNetworkHandle = handle
                    }
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: android.net.NetworkCapabilities) {
                    if (networkCapabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) return
                    val handle = try { network.networkHandle } catch (_: Exception) { 0L }
                    val isValidated = networkCapabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    if (handle != 0L) {
                        val prev = validatedByNetworkHandle.put(handle, isValidated)
                        if (prev != isValidated) {
                            NetworkForwarder.invalidateUpstreamCache()
                        }
                    } else if (isValidated) {
                        NetworkForwarder.invalidateUpstreamCache()
                    }
                }

                override fun onLinkPropertiesChanged(network: Network, lp: android.net.LinkProperties) {
                    if (isVpnOrUnknownNetwork(network)) return
                    // A network's DNS servers change without the network changing. There is no need to rebuild the
                    // tunnel: it is enough to pick the resolver again.
                    NetworkForwarder.invalidateUpstreamCache()
                }

                override fun onLost(network: Network) {
                    // On losing the network, the cached resolver stops being valid. lastNetworkHandle is not cleared so
                    // a spurious onLost/onAvailable of the same network (same handle) during establish does not
                    // simulate a network change in a loop.
                    val lostHandle = try { network.networkHandle } catch (e: Exception) { 0L }
                    if (lostHandle != 0L) validatedByNetworkHandle.remove(lostHandle)
                    if (lostHandle == 0L || lostHandle == lastNetworkHandle) {
                        NetworkForwarder.invalidateUpstreamCache()
                    }
                    if (lostHandle != 0L && lostHandle == pendingNetworkHandle) {
                        restartHandler.removeCallbacks(trailingNetworkRestart)
                        pendingNetworkHandle = 0L
                    }
                }
            }
            connectivityManager.registerDefaultNetworkCallback(callback)
            networkCallback = callback
        } catch (e: Exception) {
            android.util.Log.w("NivutVPN", "Could not register the network monitor: ${e.message}")
        }
    }

    private fun unregisterNetworkWatcher() {
        try {
            networkCallback?.let { connectivityManager.unregisterNetworkCallback(it) }
        } catch (e: Exception) {
            // Ignored: it can fail if it was never registered correctly.
        }
        networkCallback = null
    }

    /**
     * Re-establishes the tunnel without depending on the external Watchdog noticing. It has an 8 s
     * debounce with a trailing-edge restart so the last network change in a fast burst is not lost
     * (Wi-Fi <-> mobile data).
     */
    private fun restartVpn(newNetworkHandle: Long): Boolean {
        if (newNetworkHandle == 0L || newNetworkHandle == lastNetworkHandle) return false
        val isCurrentlyRunning = synchronized(lifecycleLock) { running && !destroyed }
        if (!isCurrentlyRunning) {
            if (restartPendingUntilMs > android.os.SystemClock.elapsedRealtime() && newNetworkHandle != 0L) {
                lastNetworkHandle = newNetworkHandle
            }
            return false // La VPN no esta activa; no reiniciar por cuenta propia.
        }

        val now = android.os.SystemClock.elapsedRealtime()
        val elapsed = now - lastNetworkRestartAtMs
        if (elapsed < NETWORK_RESTART_DEBOUNCE_MS) {
            val remainingMs = (NETWORK_RESTART_DEBOUNCE_MS - elapsed).coerceAtLeast(250L)
            pendingNetworkHandle = newNetworkHandle
            restartHandler.removeCallbacks(trailingNetworkRestart)
            if (!destroyed) {
                restartHandler.postDelayed(trailingNetworkRestart, remainingMs)
            }
            return false
        }
        restartHandler.removeCallbacks(trailingNetworkRestart)
        pendingNetworkHandle = 0L
        lastNetworkRestartAtMs = now

        // There used to be a `stopVpn; startVpn` pair here. That pair was the root cause of "the
        // internet goes down": see the long comment in scheduleRestart.
        val transport = describePhysicalTransport(newNetworkHandle)
        val reason = if (transport != null) "cambio de conectividad ($transport)" else "cambio de conectividad"
        scheduleRestart(RESTART_SETTLE_MS, reason)
        return true
    }

    /**
     * Android invokes this when it revokes the app's VPN permission (another VPN takes over, or the
     * system forces a disconnect). The default implementation only stops the service; here it retries
     * to re-establish right away if active policies still require the VPN.
     */
    override fun onRevoke() {
        if (destroyed || !org.nivut.app.receiver.BootReceiver.shouldVpnBeRunning(this)) {
            android.util.Log.i("NivutVPN", "onRevoke(): no active policies (or destroyed); stopping VPN without retrying.")
            org.nivut.app.diag.DiagLog.i("vpn", "VPN revoked with no active policies; stopping")
            stopVpn()
            stopSelf()
            return
        }
        // The `stopVpn; startVpn` pair was here too. And this is the WORST of the three cases to do it
        // that way, because `onRevoke` means the system is already dismantling the interface by itself:
        // creating the new one on top collides with its own teardown. See scheduleRestart.
        android.util.Log.w("NivutVPN", "onRevoke(): the VPN was revoked externally. Re-establishing.")
        org.nivut.app.diag.DiagLog.w("vpn", "The VPN was revoked externally (another VPN or the system); retrying")
        scheduleRestart(RESTART_SETTLE_MS, "the VPN was revoked externally")
    }

    override fun onDestroy() {
        destroyed = true
        if (instance === this) instance = null
        org.nivut.app.diag.DiagLog.i("vpn", "Servicio VPN destruido (onDestroy)")
        restartHandler.removeCallbacksAndMessages(null)
        pendingNetworkHandle = 0L
        restartPendingUntilMs = 0L
        validatedByNetworkHandle.clear()
        if (hotPrefsListenerRegistered) {
            try { mdmPrefs.unregisterOnSharedPreferenceChangeListener(hotPrefsListener) } catch (_: Exception) { }
            hotPrefsListenerRegistered = false
        }
        unregisterNetworkWatcher()
        stopVpn()
        super.onDestroy()
    }
}

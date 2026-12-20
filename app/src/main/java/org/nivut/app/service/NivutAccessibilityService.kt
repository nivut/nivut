package org.nivut.app.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import org.nivut.app.dns.DomainRuleManager
import org.nivut.app.dns.DomainRuleTrie
import org.nivut.app.mdm.AccessibilityBouncePolicy
import org.nivut.app.mdm.CaptivePortalPolicy
import org.nivut.app.mdm.EmbeddedBrowserDetector
import org.nivut.app.mdm.EmbeddedBrowserDetector.esBloqueable
import org.nivut.app.mdm.GoogleAccountWebPolicy
import org.nivut.app.mdm.Layer3Audit
import org.nivut.app.mdm.PhotoPickerPolicy
import org.nivut.app.mdm.PolicyManager
import org.nivut.app.mdm.WebViewBlockManager
import org.nivut.app.mdm.UpdateStepLog
import org.nivut.app.util.PrefsHelper
import org.nivut.app.util.UpdateFlowManager
import org.nivut.app.util.PlayButtonFinder
import org.nivut.app.util.PlayStoreSurgicalManager
import org.nivut.app.util.PlayUpdateSessionWatcher
import org.nivut.app.mdm.PlayStoreSurgicalPolicy
import org.nivut.app.util.SurgicalText

/**
 * Layer 3: accessibility service.
 *
 * PERFORMANCE WARNING FOR ANYONE EDITING THIS FILE
 * `onAccessibilityEvent` runs ON THE MAIN THREAD and the system calls it up to ~10 times
 * per second (notificationTimeout = 100 ms) while the user uses the phone. Anything added
 * to the direct event path is paid ten times a second with the screen on. House rules:
 *
 *   - No allocation on the hot path: no PolicyManager, no getSystemService, no string
 *     concatenation for logs. Cache everything in fields.
 *   - No PackageManager queries per event. Cache them with a TTL.
 *   - Every node-tree walk has a depth limit AND a node limit.
 *   - Diagnostic logs go behind `if (VERBOSE)`. VERBOSE is a `false` constant, so R8
 *     removes the whole block in release builds.
 *   - The configuration snapshot is read once per burst from SharedPreferences, not per event.
 */
class NivutAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile var instance: NivutAccessibilityService? = null
        private const val TAG = "Nivut_WV"

        fun onTempInstallWindowClosed() {
            val svc = instance ?: return
            svc.cachedFlags = null
            svc.mainHandler.post {
                org.nivut.app.util.Safe.guard("a11y.tempInstallClosed") {
                    val f = svc.flags()
                    val playWin = svc.findWindowRootForPackages(setOf(PKG_PLAY_STORE))
                    val playVisible = if (playWin != null) {
                        playWin.first.recycle()
                        true
                    } else {
                        false
                    }
                    val topPkg = svc.getOriginApp()
                    val allowFallbackTop = !playVisible && svc.hasNoInteractiveWindows() && topPkg == PKG_PLAY_STORE
                    if (!f.suspended && !f.playUpdateActive &&
                        !org.nivut.app.util.PlayStoreSurgicalManager.shouldMonitorOverlay(svc.applicationContext) &&
                        (playVisible || allowFallbackTop) &&
                        (f.playStoreAccessibilityBlocked || f.playStoreOpenNoImagesEffective || svc.policyManager.isPlayStoreAppBlocked())
                    ) {
                        Log.i(TAG, "🔒 Temporary window closed with Play Store open: redirecting")
                        if (org.nivut.app.mdm.PlayStoreManager.isOpen(svc.applicationContext)) {
                            org.nivut.app.util.PlayStoreSurgicalManager.bringStoreToFront(svc.applicationContext)
                        } else {
                            svc.performGlobalAction(GLOBAL_ACTION_HOME)
                        }
                    }
                }
            }
        }

        fun onPlayStoreOpenModeDisabled() {
            val svc = instance ?: return
            svc.cachedFlags = null
            svc.mainHandler.post {
                org.nivut.app.util.Safe.guard("a11y.playStoreOpenModeDisabled") {
                    val f = svc.flags()
                    val allowPlayTemp = f.tempInstallActive &&
                        org.nivut.app.mdm.TempInstallWindowManager.isActive(svc.applicationContext)
                    val playWin = svc.findWindowRootForPackages(setOf(PKG_PLAY_STORE))
                    val playVisible = if (playWin != null) {
                        playWin.first.recycle()
                        true
                    } else {
                        false
                    }
                    val topPkg = svc.getOriginApp()
                    val allowFallbackTop = !playVisible && svc.hasNoInteractiveWindows() && topPkg == PKG_PLAY_STORE
                    if (!f.suspended && !f.playUpdateActive && !allowPlayTemp &&
                        !org.nivut.app.util.PlayStoreSurgicalManager.shouldMonitorOverlay(svc.applicationContext) &&
                        (playVisible || allowFallbackTop) &&
                        (f.playStoreAccessibilityBlocked || f.playStoreOpenNoImagesEffective || svc.policyManager.isPlayStoreAppBlocked())
                    ) {
                        Log.i(TAG, "🔒 Play Store mode turned off with Play Store open: redirecting")
                        if (org.nivut.app.mdm.PlayStoreManager.isOpen(svc.applicationContext)) {
                            org.nivut.app.util.PlayStoreSurgicalManager.bringStoreToFront(svc.applicationContext)
                        } else {
                            svc.performGlobalAction(GLOBAL_ACTION_HOME)
                        }
                    }
                }
            }
        }

        /**
         * Hot-path diagnostic logs. Keep `false` for production. Being `const`, the Kotlin
         * compiler and R8 remove the `if (VERBOSE) { ... }` blocks entirely, branch and string included.
         * (The project has `buildConfig = false`, so BuildConfig.DEBUG is not used.)
         */
        private const val VERBOSE = false

        private const val SETTINGS_PKG = "com.android.settings"
        private const val NIVUT_PKG = "org.nivut.app"
        private const val DEBOUNCE_MS = 300L
        /**
         * Debounce for RE-SCANNING the tree while scrolling in captive portals. With
         * `translateRegions` the boxes shift by the event's own delta; this debounce sets how
         * often the tree is walked to adjust them.
         */
        private const val IMAGE_SCROLL_DEBOUNCE_MS = 90L
        private const val PKG_WHATSAPP = "com.whatsapp"
        private const val PKG_WHATSAPP_BUSINESS = "com.whatsapp.w4b"
        // Best-effort video-viewer detection for the WhatsApp video/GIF switch. These id/class
        // substrings are what WhatsApp has used for its in-app player; they are obfuscated and change
        // between versions, so THEY MUST BE VERIFIED / TUNED ON A REAL DEVICE. Kept intentionally
        // specific (no lone "seek"/"player") so a photo is never bounced by mistake.
        private const val WA_VIDEO_MAX_DEPTH = 25
        private val WA_VIDEO_ID_HINTS = listOf(
            "video_player", "exoplayer", "exo_", "playback_", "video_controls", "player_controls"
        )
        private val WA_VIDEO_CLASS_HINTS = listOf("exoplayer", "videoview", "playerview")
        private const val PKG_PLAY_STORE = "com.android.vending"
        private const val PKG_HTML_VIEWER = "com.android.htmlviewer"
        private const val PLAY_UPDATE_DEBOUNCE_MS = 250L

        /** Lifetime of the "which packages are browsers" cache. */
        private const val BROWSER_CACHE_TTL_MS = 10 * 60 * 1000L

        /** Lifetime of the flags snapshot, as a safety net besides the listener. */
        private const val FLAGS_MAX_AGE_MS = 3_000L

        /** Safety limits for any accessibility tree walk. */
        private const val MAX_TREE_DEPTH = 40
        private const val MAX_NODES_PER_SCAN = 2_500

        /** Minimum between WebView re-scans caused by CONTENT_CHANGED in the same package. */
        private const val WEBVIEW_CONTENT_SCAN_MIN_MS = 1_200L

        /** Minimum between marker scans on CONTENT_CHANGED bursts. */
        private const val DIALER_SCAN_MIN_MS = 500L

        /**
         * Debounce for the structural embedded-browser detector.
         *
         * Deliberately high. The detector walks the view tree, and it only runs on window changes:
         * a user does not open a new embedded browser every second and a half.
         */
        private const val IAB_REARM_MS = 900L
        private const val IAB_CUSTOM_TAB_CONTENT_THROTTLE_MS = 700L
        private const val IAB_FRAGMENT_CONTENT_THROTTLE_MS = 3_000L

        /**
         * Maximum native strings each portrait kind gathers (ids, editables, descriptions). Since
         * `walkIab` no longer descends into the WebView DOM for these lists, 80 native views are
         * plenty without truncating bottom bars.
         */
        private const val MAX_IAB_STRINGS = 80
        private const val MAX_WEBVIEW_FRAMELESS_TEXTS = 60
        private const val MAX_WEBVIEW_FRAMELESS_NODES = 120
        private const val MAX_WEBVIEW_FRAMELESS_DEPTH = 14
        private const val MAX_WEBVIEW_FRAMELESS_TEXT_LEN = 110

        /** Pause after having to force HOME from the Accessibility menu in Settings. */
        private const val ACC_BOUNCE_BACKOFF_MS = 3_000L

        // ── Play Store update flow ──
        /** Minimum between two Play Store relaunches if the user goes to another app. */
        private const val STORE_RELAUNCH_MIN_MS = 1_500L
        /** Minimum between two automatic clicks, to avoid chaining taps on the same screen. */
        private const val UPDATE_CLICK_COOLDOWN_MS = 1_500L
        /** With "Open" on screen and nothing done, the app is considered up to date after this. */
        private const val UPDATE_UP_TO_DATE_GRACE_MS = 3_000L
        /** After this long without clicking or seeing progress, abort and uncover the screen. */
        private const val UPDATE_STALL_MS = 75_000L
        /** How often the flow looks at the screen again, independent of events. */
        private const val UPDATE_TICK_MS = 700L
        /** How long to wait after pressing a candidate before trying the next one. */
        private const val CANDIDATE_WAIT_MS = 2_500L
        /** How many different candidates are tried before giving up. */
        private const val MAX_CANDIDATES = 6
        /** Maximum pop-ups/sheets (e.g. AI assistant, Play Points) dismissed per session. */
        private const val MAX_DISMISSALS = 3
        /** How many parents are climbed at most looking for who accepts the click. */
        private const val CLICK_PARENT_DEPTH = 6

        // ── Slow, small-screen devices ──
        //
        // These numbers used to be calibrated for a normal phone. Low-end devices (very little
        // RAM, a 480x640 screen) are much slower to draw the store page.

        /**
         * How long to wait for the Play Store page to FINISH DRAWING before drawing conclusions.
         *
         * The Play Store window exists as soon as the Activity starts, while the page is still
         * blank; on a slow device the page takes 4 to 8 s to have buttons. Concluding "there is
         * no button" on a screen that has not drawn any yet would close with a false "the app is
         * already up to date".
         *
         * Two conditions must both hold: this time has passed AND the page has drawn content
         * (`Result.rendered`).
         */
        private const val UPDATE_CARD_RENDER_MS = 9_000L

        /**
         * Hard limit for waiting for the page to draw. If this has passed and the screen is still
         * empty, slowness is not the problem: Play Store is not showing the page (no network, no
         * account, or the page does not exist).
         */
        private const val UPDATE_CARD_GIVEUP_MS = 30_000L

        /**
         * How long a download may stay without advancing a single percentage point before being
         * considered stuck. Covers "Play Store left the download waiting for Wi-Fi" and "no
         * space and the system aborted the session". The loop used to exit through a `return`
         * placed BEFORE the stall brake, so the only exit was the 10-minute watchdog.
         */
        private const val DOWNLOAD_STALL_MS = 150_000L

        /**
         * On a small screen the button row can sit below the visible edge, and Android does not
         * put undrawn nodes in the accessibility tree: the "Update" button simply does not exist
         * for us. When the page is drawn and no candidate shows up, scroll down a little before
         * giving up. Low limit on purpose: scrolling too far reaches the "similar apps"
         * carousels.
         */
        private const val MAX_UPDATE_SCROLLS = 3
        private const val SCROLL_COOLDOWN_MS = 1_200L

        /**
         * How long Google Play may keep the download "queued" (a bar in the button row that does
         * NOT advance, with no install session) before closing with that reason. Any progress bar
         * on screen used to read as "downloading" and the only exit was the 10-minute watchdog.
         * A bar WITH a value that advances restarts the count: it is a real download (Play Store
         * versions that download before opening the session).
         */
        private const val QUEUED_STALL_MS = 240_000L

        /**
         * How long "Waiting for Wi-Fi / waiting for network" must be SUSTAINED during the download
         * before closing with that reason. A network change makes that label flicker on a download
         * that continues by itself; closing on the first frame would cut it.
         */
        private const val WAITING_NETWORK_CONFIRM_MS = 10_000L

        // Packages acting as system WebView renderers
        private val WEBVIEW_PROVIDER_PACKAGES = setOf(
            "com.google.android.webview",
            "com.android.webview",
            "com.android.chrome",
            "com.google.android.apps.chrome"
        )

        // Paquetes de navegadores conocidos
        private val KNOWN_BROWSER_PACKAGES = setOf(
            "com.android.chrome",
            "com.chrome.beta",
            "org.mozilla.firefox",
            "org.mozilla.focus",
            "com.opera.browser",
            "com.opera.mini.native",
            "com.microsoft.emmx",
            "com.sec.android.app.sbrowser",
            "com.brave.browser",
            "com.duckduckgo.mobile.android",
            "com.android.browser",
            "com.UCMobile.intl",
            "com.kiwibrowser.browser",
            "com.android.htmlviewer",
            "com.google.android.googlequicksearchbox" // App de Google / Asistente / Lens (Punto 1)
        )

    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastCheckedAt = 0L
    /** Last reposition of image boxes caused by scrolling (elapsedRealtime). */
    private var lastImageScrollAt = 0L

    private val whatsappScanRunnable = Runnable {
        // Main thread: an exception here used to kill the process while the service was bound.
        org.nivut.app.util.Safe.guard("a11y.whatsappScan") {
            val f = flags()
            if (f.waStatus || f.waChannels) {
                scanWhatsAppTree(f.waStatus, f.waChannels, lastWaPkgName, lastWaWindowClassName)
            }
        }
    }

    // Active package stack: [0] = the most recent one that is NOT a browser/webview provider
    private val appPackageStack = ArrayDeque<String>(5)

    // True when the most recent window with a state change was Nivut itself
    // (e.g. GoogleVerificationActivity). Avoids attributing WEBVIEW_PROVIDER_PACKAGES events
    // to a previously blocked app left in appPackageStack.
    @Volatile private var nivutInForeground = false

    // Separate debounce guards per function. A single shared guard meant an ongoing WhatsApp
    // block silently lost a WebView block happening in those 700 ms.
    @Volatile private var webViewBlockInProgress = false
    @Volatile private var waBlockInProgress = false

    // App update overlay and image covering in captive portals
    lateinit var overlayManager: BlockOverlayManager

    // ──────────────────────────────────────────────
    // Cached system services
    //
    // getSystemService is not free: it does a name lookup and, the first time, a call to the
    // ServiceManager. It used to be called on every event.
    // ──────────────────────────────────────────────
    private val powerManager: PowerManager by lazy {
        getSystemService(Context.POWER_SERVICE) as PowerManager
    }

    /**
     * Single PolicyManager instance. A new one (`PolicyManager(applicationContext)`) used to
     * be built on EVERY event and scan runnable, up to four per event. Its constructor resolves
     * the DevicePolicyManager and builds a ComponentName, so dozens of objects per second went
     * to the garbage collector.
     *
     * Caching the instance does NOT freeze the configuration: PolicyManager reads
     * SharedPreferences in each getter, so it still sees changes immediately.
     */
    private val policyManager: PolicyManager by lazy { PolicyManager(applicationContext) }

    private val mdmPrefs: SharedPreferences by lazy { PrefsHelper.getMdmPrefs(applicationContext) }

    // ──────────────────────────────────────────────
    // Configuration snapshot
    //
    // Each event used to read 3 to 8 booleans from SharedPreferences. They are now read once
    // and stored; the snapshot is invalidated when something writes to the prefs (listener)
    // and, as a precaution, re-read if older than FLAGS_MAX_AGE_MS.
    // ──────────────────────────────────────────────
    private class Flags(
        val suspended: Boolean,
        val waStatus: Boolean,
        val waChannels: Boolean,
        /** Best-effort bounce of WhatsApp's in-app video viewer (the video/GIF switch). */
        val waVideoBlock: Boolean,
        val settingsEvasion: Boolean,
        val playStoreAccessibilityBlocked: Boolean,
        val updateInProgress: Boolean,
        val updatingPkg: String?,
        /**
         * Update-flow route. Everything this service does for an update (cover the screen, drive
         * Play Store, relaunch it, keep it open, not follow scroll) is ONLY for the Google Play
         * route. The Nivut store route is silent: the user keeps using the phone and the filters
         * must keep working.
         */
        val updateRoute: String,
        /** Bounce the user if they enter the Accessibility menu in Settings. */
        val accSettingsBounce: Boolean,
        /** Bounce the Google account web screens (history, activity). */
        val googleAccountWeb: Boolean,
        /** Strict mode: also bounces the whole "Manage your Google account" screen. */
        val googleAccountStrict: Boolean,
        /** Bounce the contact photo picker / Google Illustrations / Google Photos. */
        val contactPhotoPicker: Boolean,
        val geminiMessages: Boolean,
        /** Watch the "Sign in to the network" window (captive portal). */
        val captivePortalGuard: Boolean,
        /** Cover the images IN that window. Can be turned off without turning off the guard. */
        val captivePortalCoverImages: Boolean,
        /** Structural detector of embedded browsers. */
        val iabFinder: Boolean,
        /** The detector only records and does not block. Applied as false in operating profiles. */
        val iabSimulation: Boolean,
        /** Modo global del detector IAB (`standard` o `strict`). */
        val iabMode: String,
        /** Custom per-domain DNS rules to evaluate URLs visible in IAB / Custom Tabs. */
        val dnsAllowedDomains: Set<String>,
        val dnsBlockedDomains: Set<String>,
        val dnsRuleTrie: DomainRuleTrie,
        /** Block system or per-app language change (Android 13+). */
        val localeChangeBlocked: Boolean,
        /** Ventana temporal para permitir instalar apps y abrir Play Store. */
        val tempInstallActive: Boolean,
        /** Play Store open without images mode (authorized apps only). */
        val playStoreOpenNoImagesEffective: Boolean,
        val takenAt: Long
    ) {
        /** Is a GOOGLE PLAY update flow in progress? */
        val playUpdateActive: Boolean
            get() = updateInProgress && !updatingPkg.isNullOrBlank() &&
                updateRoute == UpdateFlowManager.ROUTE_PLAY_STORE
    }

    @Volatile private var cachedFlags: Flags? = null

    // Kept as a field because SharedPreferences holds listeners with weak references: if we do
    // not retain it, the collector takes it and we stop hearing about configuration changes.
    private val prefsListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> cachedFlags = null }

    private fun flags(): Flags {
        val cached = cachedFlags
        if (cached != null && SystemClock.elapsedRealtime() - cached.takenAt < FLAGS_MAX_AGE_MS) {
            return cached
        }
        val p = mdmPrefs
        val (dnsAllowed, dnsBlocked) = DomainRuleManager.splitRulesFromPrefs(p)
        val dnsTrie = DomainRuleManager.buildRuleTrieFromPrefs(p)
        val fresh = Flags(
            suspended = policyManager.isNivutSuspended(),
            waStatus = policyManager.isWhatsAppBlockStatusEnabled(),
            waChannels = policyManager.isWhatsAppBlockChannelsEnabled(),
            waVideoBlock = policyManager.isWhatsAppBlockVideoGifEnabled(),
            settingsEvasion = p.getBoolean("settings_evasion_enabled", false),
            playStoreAccessibilityBlocked = policyManager.isPlayStoreAccessibilityBlocked(),
            updateInProgress = p.getBoolean("mdm_install_in_progress", false),
            updatingPkg = p.getString("updating_package", null),
            // Absent = Google Play: that is what a flow from an earlier version leaves.
            updateRoute = p.getString(UpdateFlowManager.KEY_ROUTE, UpdateFlowManager.ROUTE_PLAY_STORE)
                ?: UpdateFlowManager.ROUTE_PLAY_STORE,
            accSettingsBounce = p.getBoolean("acc_protect_bounce_settings", false),
            // On by default: see the PolicyManager comment on why this switch is the exception to
            // "everything off from the factory".
            googleAccountWeb = p.getBoolean("block_google_account_web", true),
            // NORMAL by default: strict mode bounces the whole account screen and left the owner
            // unable to manage it (see GoogleAccountWebPolicy).
            googleAccountStrict = GoogleAccountWebPolicy.isStrict(
                p.getString(GoogleAccountWebPolicy.KEY_MODE, GoogleAccountWebPolicy.MODE_NORMAL)
            ),
            contactPhotoPicker = p.getBoolean("block_contact_photo_picker", true),
            geminiMessages = p.getBoolean("block_gemini_messages", true),
            captivePortalGuard = p.getBoolean(CaptivePortalPolicy.KEY_ENABLED, true),
            // On by default, like the guard. It is the escape valve: if a real portal becomes unusable
            // with images covered, the administrator turns off ONLY this and the rest of the guard stays.
            captivePortalCoverImages = p.getBoolean(CaptivePortalPolicy.KEY_COVER_IMAGES, true),
            // OFF by default, and in SIMULATION by default. The two defaults are deliberate and go in
            // different directions: turning the detector on must not be enough for it to start
            // blocking. A structural detector's false positive breaks an app and nobody knows why.
            iabFinder = p.getBoolean(EmbeddedBrowserDetector.KEY_ENABLED, false),
            iabSimulation = p.getBoolean(EmbeddedBrowserDetector.KEY_SIMULATION, true),
            iabMode = EmbeddedBrowserDetector.normalizeGlobalMode(
                p.getString(EmbeddedBrowserDetector.KEY_MODE, EmbeddedBrowserDetector.MODE_STANDARD)
            ),
            dnsAllowedDomains = dnsAllowed,
            dnsBlockedDomains = dnsBlocked,
            dnsRuleTrie = dnsTrie,
            localeChangeBlocked = policyManager.isLocaleChangeBlocked(),
            tempInstallActive = p.getBoolean(org.nivut.app.mdm.TempInstallWindowManager.KEY_ACTIVE, false),
            playStoreOpenNoImagesEffective = policyManager.isPlayStoreOpenNoImagesEffective(),
            takenAt = SystemClock.elapsedRealtime()
        )
        cachedFlags = fresh
        return fresh
    }

    /**
     * BEST-EFFORT bounce of WhatsApp's in-app video viewer (part of the video/GIF switch). MUST BE
     * VERIFIED / TUNED ON A REAL DEVICE: WhatsApp shows photos AND videos in the same MediaView, and
     * its view ids are obfuscated and change between versions. To honour "never touch photos", this
     * bounces ONLY when it positively finds a video-player node ([treeHasVideoPlayerNode]); when in
     * doubt it does nothing.
     */
    private fun handleWhatsAppVideoBounce() {
        val root = try { rootInActiveWindow } catch (_: Throwable) { null } ?: return
        if (treeHasVideoPlayerNode(root, 0)) {
            performGlobalAction(GLOBAL_ACTION_BACK)
        }
    }

    /**
     * Bounded DFS for a node that strongly indicates a VIDEO player (not a photo). Deliberately
     * conservative: generic controls like a lone SeekBar are ignored, to avoid closing a photo.
     */
    private fun treeHasVideoPlayerNode(node: AccessibilityNodeInfo?, depth: Int): Boolean {
        if (node == null || depth > WA_VIDEO_MAX_DEPTH) return false
        val id = try { node.viewIdResourceName?.lowercase() } catch (_: Throwable) { null }
        if (id != null && WA_VIDEO_ID_HINTS.any { id.contains(it) }) return true
        val cls = try { node.className?.toString()?.lowercase() } catch (_: Throwable) { null }
        if (cls != null && WA_VIDEO_CLASS_HINTS.any { cls.contains(it) }) return true
        val n = try { node.childCount } catch (_: Throwable) { 0 }
        for (i in 0 until n) {
            val child = try { node.getChild(i) } catch (_: Throwable) { null }
            if (treeHasVideoPlayerNode(child, depth + 1)) return true
        }
        return false
    }

    // ──────────────────────────────────────────────
    // Package classification cache
    //
    // isBrowserPackage used to run packageManager.queryIntentActivities(MATCH_ALL), an IPC
    // call that enumerates ALL activities able to open https on the device, for each unknown
    // package, and it was called from trackPackage, i.e. ON EVERY ACCESSIBILITY EVENT. It was
    // by far the service's biggest CPU consumer. Now it is queried once every
    // BROWSER_CACHE_TTL_MS and the whole set is kept; the per-event check is an O(1) lookup.
    // ──────────────────────────────────────────────
    @Volatile private var browserPkgCache: Set<String> = emptySet()
    private var browserPkgCacheAt = 0L

    private val sysInputCache = HashMap<String, Boolean>(32)

    private fun browserPackages(): Set<String> {
        val now = SystemClock.elapsedRealtime()
        if (browserPkgCacheAt != 0L && now - browserPkgCacheAt < BROWSER_CACHE_TTL_MS) {
            return browserPkgCache
        }
        val resolved = try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com"))
            val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.queryIntentActivities(
                    intent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL)
            }
            list.mapTo(HashSet()) { it.activityInfo.packageName }
        } catch (e: Exception) {
            emptySet<String>()
        }
        browserPkgCache = resolved
        browserPkgCacheAt = now
        return resolved
    }

    private fun isBrowserPackage(packageName: String): Boolean {
        if (KNOWN_BROWSER_PACKAGES.contains(packageName)) return true
        return browserPackages().contains(packageName)
    }

    private val updateTickRunnable = object : Runnable {
        override fun run() {
            // Main thread: an exception here used to kill the process while the service was bound.
            org.nivut.app.util.Safe.guard("a11y.updateTick") {
                val ctx = applicationContext
                val pkg = UpdateFlowManager.currentPackage(ctx)
                // Only the Google Play route has a loop; the Nivut store route does not touch the screen.
                if (pkg.isNullOrBlank() || !UpdateFlowManager.isPlayStoreFlowRunning(ctx)) {
                    return   // not re-queued: the flow ended (or it is not Google Play)
                }
                try {
                    scanAndAct(pkg)
                } catch (e: Exception) {
                    Log.w(TAG, "update tick: ${e.message}")
                }
                mainHandler.postDelayed(this, UPDATE_TICK_MS)
            }
        }
    }

    /** La llama UpdateFlowManager.start. */
    fun startUpdateTicker() {
        mainHandler.removeCallbacks(updateTickRunnable)
        mainHandler.post(updateTickRunnable)
    }

    /** Called by UpdateFlowManager.finish. It must be on ALL exit paths. */
    fun stopUpdateTicker() {
        mainHandler.removeCallbacks(updateTickRunnable)
    }

    // ── Google Play surgical window ────────────────────────────
    private var lastSurgicalEvalAt: Long = 0L
    private var lastSurgicalRelaunchAt: Long = 0L
    private var surgicalProgressSeenSince: Long = 0L
    private var surgicalFallbackShownAt: Long = 0L
    private var surgicalEscapeAttempts: Int = 0
    private var surgicalScrollFailures: Int = 0

    private val surgicalTickRunnable = object : Runnable {
        override fun run() {
            org.nivut.app.util.Safe.guard("a11y.surgicalTick") {
                val ctx = applicationContext
                PlayStoreSurgicalManager.healStaleSession(ctx)
                if (!PlayStoreSurgicalManager.shouldMonitorOverlay(ctx)) {
                    stopSurgicalTicker()
                    return@guard
                }
                if (UpdateFlowManager.isKeyguardLocked(ctx)) {
                    PlayStoreSurgicalManager.onKeyguardOrScreenOff(ctx)
                    stopSurgicalTicker()
                    return@guard
                }
                evaluateSurgicalPlayStoreScreen(fromTicker = true)
                if (PlayStoreSurgicalManager.shouldMonitorOverlay(ctx)) {
                    mainHandler.postDelayed(this, 650L)
                }
            }
        }
    }

    fun showSurgicalLoading(appLabel: String, onReturnToStore: () -> Unit) {
        if (!::overlayManager.isInitialized) return
        val sub = SurgicalText.t(this, SurgicalText.Key.SURGICAL_LOADING, appLabel)
        val back = SurgicalText.t(this, SurgicalText.Key.SURGICAL_RETURN_STORE)
        surgicalProgressSeenSince = 0L
        surgicalFallbackShownAt = 0L
        surgicalEscapeAttempts = 0
        surgicalScrollFailures = 0
        setScrollEventsEnabled(true)
        overlayManager.showSurgicalLoading(appLabel, sub, back, onReturnToStore)
        mainHandler.removeCallbacks(surgicalTickRunnable)
        mainHandler.postDelayed(surgicalTickRunnable, 650L)
    }

    fun hideSurgicalOverlay() {
        stopSurgicalTicker()
        if (::overlayManager.isInitialized) {
            overlayManager.hideSurgicalOverlay()
        }
        if (captiveOpenedAt == 0L || !flags().captivePortalCoverImages) {
            setScrollEventsEnabled(false)
        }
    }

    private fun stopSurgicalTicker() {
        mainHandler.removeCallbacks(surgicalTickRunnable)
        surgicalProgressSeenSince = 0L
        surgicalFallbackShownAt = 0L
    }

    private fun realScreenHeightPx(): Int {
        return try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                wm.maximumWindowMetrics.bounds.height()
            } else {
                val pt = android.graphics.Point()
                @Suppress("DEPRECATION")
                wm.defaultDisplay?.getRealSize(pt)
                if (pt.y > 0) pt.y else resources.displayMetrics.heightPixels
            }
        } catch (_: Exception) {
            resources.displayMetrics.heightPixels
        }
    }

    // ──────────────────────────────────────────────
    // Service configuration
    // ──────────────────────────────────────────────
    override fun onServiceConnected() {
        // Records who started this process, if it was the accessibility binding.
        org.nivut.app.diag.DiagLog.firstEntry("enlace de accesibilidad")
        // Trace that the service was bound.
        org.nivut.app.diag.DiagLog.i("a11y", "Accessibility service connected")
        // STARTUP RACE. On unlock, Android binds this service BEFORE sending ACTION_USER_UNLOCKED:
        // if the process was born while the device was locked, the full initialization (WorkManager,
        // language, receivers...) has not run yet at this point. It is completed here. See
        // NivutApplication.ensureUnlockedInit.
        org.nivut.app.NivutApplication.ensureUnlockedInit(this, "servicio de accesibilidad conectado")
        connectServiceWithRetry(1)
    }

    /**
     * Safety net for the connection. An exception in `onServiceConnected` used to kill the
     * process right when Android had just bound the service: the exact recipe for a zombie.
     * Now it is logged and retried (3 attempts, every 3 s); until it completes,
     * `onAccessibilityEvent` returns early because `overlayManager` does not exist.
     */
    private fun connectServiceWithRetry(intento: Int) {
        try {
            connectService()
        } catch (t: Throwable) {
            org.nivut.app.util.Safe.report("a11y.onServiceConnected (intento $intento)", t)
            if (intento < 3) {
                mainHandler.postDelayed({
                    org.nivut.app.util.Safe.guard("a11y.connectRetry") {
                        connectServiceWithRetry(intento + 1)
                    }
                }, 3_000L)
            }
        }
    }

    private var keyguardReceiverRegistered = false
    private var lastObservedKeyguardLocked: Boolean? = null
    @Volatile private var cachedScreenInteractive = true
    @Volatile private var scrollEventsEnabled = false

    private fun setScrollEventsEnabled(enabled: Boolean) {
        if (scrollEventsEnabled == enabled) return
        scrollEventsEnabled = enabled
        try {
            val info = serviceInfo ?: return
            info.eventTypes = if (enabled) {
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                    AccessibilityEvent.TYPE_VIEW_SELECTED or
                    AccessibilityEvent.TYPE_VIEW_SCROLLED
            } else {
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                    AccessibilityEvent.TYPE_VIEW_SELECTED
            }
            serviceInfo = info
        } catch (e: Exception) {
            if (VERBOSE) Log.w(TAG, "Could not update scroll eventTypes scroll=$enabled: ${e.message}")
        }
    }

    private val keyguardReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            org.nivut.app.util.Safe.guard("a11y.keyguardReceiver") {
                UpdateFlowManager.invalidateKeyguardCache()
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        cachedScreenInteractive = false
                        PlayStoreSurgicalManager.onKeyguardOrScreenOff(applicationContext)
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        cachedScreenInteractive = true
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        cachedScreenInteractive = true
                        lastObservedKeyguardLocked = false
                        val ctx = applicationContext
                        if (UpdateFlowManager.isPlayStoreFlowRunning(ctx)) {
                            val pkg = UpdateFlowManager.currentPackage(ctx)
                            if (!pkg.isNullOrBlank()) {
                                mainHandler.post {
                                    org.nivut.app.util.Safe.guard("a11y.userPresentTick") {
                                        if (UpdateFlowManager.isPlayStoreFlowRunning(ctx)) {
                                            scanAndAct(pkg)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun connectService() {
        // Nivut purged: the device was released and the app is about to be uninstalled. Nothing is
        // started and the service removes itself from the active list. The flag is set by
        // DeviceRelease/EmergencyActivity (nivut_purged).
        if (PrefsHelper.getMdmPrefs(this).getBoolean("nivut_purged", false)) {
            try { disableSelf() } catch (_: Exception) {}
            return
        }
        // Configure the accessibility service capabilities.
        // TYPE_VIEW_SCROLLED is only enabled dynamically while a captive portal is open with image
        // covering active (avoids hundreds of scroll events per minute).
        scrollEventsEnabled = false
        val info = serviceInfo ?: AccessibilityServiceInfo()
        info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                          AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                          AccessibilityEvent.TYPE_VIEW_SELECTED
        info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
        info.flags = info.flags or
                     AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                     AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                     AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        info.notificationTimeout = 100
        serviceInfo = info

        cachedScreenInteractive = try { powerManager.isInteractive } catch (_: Exception) { true }

        // IMPORTANT: overlayManager is initialized BEFORE publishing `instance`. PackageReceiver
        // does `instance?.overlayManager`, and publishing `instance` first left a real window in
        // which that access blew up with UninitializedPropertyAccessException.
        overlayManager = BlockOverlayManager(this)

        mdmPrefs.registerOnSharedPreferenceChangeListener(prefsListener)
        cachedFlags = null

        if (!keyguardReceiverRegistered) {
            try {
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_USER_PRESENT)
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    registerReceiver(keyguardReceiver, filter, Context.RECEIVER_EXPORTED)
                } else {
                    registerReceiver(keyguardReceiver, filter)
                }
                keyguardReceiverRegistered = true
            } catch (e: Exception) {
                Log.w(TAG, "Could not register keyguard receiver: ${e.message}")
            }
        }

        val p = PrefsHelper.getMdmPrefs(this)
        if (!p.contains("accessibility_protection_enabled")) {
            p.edit().putBoolean("accessibility_protection_enabled", true).apply()
            try { policyManager.applyAccessibilityProtection(true) } catch (e: Exception) { }
        }

        instance = this

        // Resolve now the signals that depend on the device and language (the Accessibility screen
        // component and its localized title). See refreshAccessibilitySignals.
        try { refreshAccessibilitySignals(force = true) } catch (e: Exception) { }

        // INSTANT, accurate notice that accessibility is back.
        //
        // This is the exact moment the service starts working, so there is no need to wait for any
        // cycle to discover it or to go through the debounce: reconcile right here and apps are
        // released immediately. Together with the onDestroy notice and the Watchdog's
        // ContentObserver, the periodic cycle stays as a safety net, not the main mechanism.
        try {
            org.nivut.app.util.AccessibilityEnforcer.reconcileNow(applicationContext)
            org.nivut.app.util.BootGate.tick(applicationContext)
        } catch (e: Exception) {
            Log.w(TAG, "Reconciliation on connect: ${e.message}")
        }

        // If the service re-binds IN THE MIDDLE of an update (the system often kills and recreates
        // accessibility services, especially on low-RAM devices), the flow's ticker was cut together
        // with the old instance and nobody restarts it: the flow stayed marked "in progress" with
        // Play Store uncovered and installation enabled, but with NO screen and nobody to take it to
        // a close with a reason. On Android 12+ not even the watchdog alarm rescued it. Re-arm the
        // ticker and the session watcher and redraw the overlay so the flow resumes and ends by
        // saying how it went.
        try {
            val ctx = applicationContext
            if (org.nivut.app.util.UpdateFlowManager.isPlayStoreFlowRunning(ctx)) {
                val pkg = org.nivut.app.util.UpdateFlowManager.currentPackage(ctx)
                if (!pkg.isNullOrBlank()) {
                    org.nivut.app.util.UpdateFlowManager.showOverlay(
                        ctx, pkg,
                        org.nivut.app.util.UpdateFlowManager.currentStage(ctx)
                    )
                    org.nivut.app.util.UpdateFlowManager.ensureSessionWatcherStarted(ctx, pkg)
                    startUpdateTicker()
                    Log.i(TAG, "Update flow in progress on reconnect: ticker and watcher re-armed for $pkg")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not re-arm the update flow on reconnect: ${e.message}")
        }

        Log.i(TAG, "✅ NivutAccessibilityService conectado (Programmatic config + XML capabilities)")
    }

    // ──────────────────────────────────────────────
    // Main event
    //
    // Deliberate order: first what discards the event at the lowest cost, then the expensive
    // part. Each early `return` saves work ten times a second.
    // ──────────────────────────────────────────────
    /**
     * SAFETY NET. This method runs on the process MAIN THREAD and the body is ~320 lines without
     * a general `try`. Any exception (recycled node, null preference, inconsistent state) does not
     * break one event: it KILLS THE PROCESS, and if the process dies with this service bound,
     * Android leaves it in `mCrashedServices` ("On" in Settings but not bound) until the app is
     * updated or someone toggles the switch. Losing an event is cheap; losing the device's
     * accessibility is not. It wraps the body on purpose: no logic line was touched, only
     * renamed (`handleAccessibilityEvent`).
     */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        try {
            handleAccessibilityEvent(event)
        } catch (t: Throwable) {
            try {
                org.nivut.app.diag.DiagLog.e(
                    "a11y", "Exception in onAccessibilityEvent (caught so the process is not killed)", t
                )
            } catch (_: Throwable) { }
        }
    }

    private fun handleAccessibilityEvent(event: AccessibilityEvent?) {
        if (!::overlayManager.isInitialized) return
        val ev = event ?: return
        val packageName = ev.packageName?.toString() ?: return

        // Event-type filter moved up front: an integer comparison that discards the event before
        // touching SharedPreferences or the PackageManager.
        val eventType = ev.eventType
        if (eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            eventType != AccessibilityEvent.TYPE_VIEW_SELECTED &&
            eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED) return

        // Ignore our own app (clearing the captive portal session if we leave toward Nivut/Launcher)
        if (packageName == NIVUT_PKG) {
            if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                nivutInForeground = true
                originClearedByLauncher = true
                clearActiveCustomTabWatch()
                cancelIabRetries()
                if (PlayStoreSurgicalManager.shouldMonitorOverlay(applicationContext) &&
                    PlayStoreSurgicalManager.getPhase(applicationContext) != PlayStoreSurgicalPolicy.Phase.LAUNCHING
                ) {
                    PlayStoreSurgicalManager.cancel(applicationContext, returnToStore = false)
                }
            }
            if (captiveOpenedAt != 0L &&
                eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED &&
                !hasActiveCaptivePortalWindow()
            ) {
                finishCaptivePortalSession()
            }
            return
        }

        // Nivut purged: the device was released and the app is about to be uninstalled. The service
        // does not block, bounce or draw anything, and turns itself off (disableSelf) so it is not
        // left half working if the uninstall is delayed. Placed after the cheap event-type filter,
        // and read directly (not through the flag cache) because it is a terminal state: it must not
        // wait for the cache to expire.
        if (mdmPrefs.getBoolean("nivut_purged", false)) {
            if (captiveOpenedAt != 0L) finishCaptivePortalSession()
            clearActiveCustomTabWatch()
            cancelIabRetries()
            try {
                if (overlayManager.isBlockingMessageVisible()) overlayManager.hideBlockingMessageOverlay()
                overlayManager.clearAll()
            } catch (_: Exception) {}
            try { disableSelf() } catch (_: Exception) {}
            return
        }

        val f = flags()

        // ──────────────────────────────────────────────
        // Nivut SUSPENDED
        //
        // The administrator lifted all restrictions on purpose ("as if Nivut were not there" mode).
        // While suspended, this service does not block, bounce, automate or draw anything: it only
        // makes sure no black window of its own from before the suspension stays on screen.
        // ──────────────────────────────────────────────
        if (f.suspended) {
            if (captiveOpenedAt != 0L) finishCaptivePortalSession()
            clearActiveCustomTabWatch()
            cancelIabRetries()
            if (overlayManager.isBlockingMessageVisible()) {
                overlayManager.hideBlockingMessageOverlay()
            }
            if (overlayManager.hasRegions("")) {
                overlayManager.clearAll()
            }
            return
        }

        // Blocking and automation during app updates (UPDATE_APP)
        // NOTE: this check goes BEFORE the screen-off check, because UPDATE_APP can arrive with the
        // screen off and we need to process the events.
        val updatingPkg = f.updatingPkg
        if (f.playUpdateActive && !updatingPkg.isNullOrBlank()) {
            // With the lock screen up, we do not force the screen on (it would stay on in a pocket until
            // the watchdog) nor relaunch Play Store (it would open behind the keyguard, unseen). The flow
            // waits for the unlock: see scanAndAct.
            if (lastObservedKeyguardLocked == true && packageName != "com.android.systemui") {
                UpdateFlowManager.invalidateKeyguardCache()
            }
            val bloqueado = UpdateFlowManager.isKeyguardLocked(applicationContext)
            if (lastObservedKeyguardLocked != bloqueado) {
                lastObservedKeyguardLocked = bloqueado
                if (!bloqueado) {
                    UpdateFlowManager.invalidateKeyguardCache()
                }
            }
            // Make sure the screen is on during the update
            if (!bloqueado) ensureScreenOnForUpdate()
            if (packageName == PKG_PLAY_STORE) {
                handlePlayStoreAutoUpdate(ev, updatingPkg)
                return
            } else if (packageName != "com.google.android.gms" &&
                packageName != "com.google.android.packageinstaller" &&
                packageName != "com.android.packageinstaller" &&
                packageName != "com.android.systemui") {
                // The update continues but another app is in front.
                //
                // 1. The overlay is drawn HERE too. It used to be drawn only inside
                //    handlePlayStoreAutoUpdate, i.e. only when the event came from Play Store: if the user
                //    went to another app they saw it uncovered.
                //
                // 2. Play Store relaunch is limited to one every STORE_RELAUNCH_MIN_MS. It used to relaunch
                //    on EVERY event (up to ten per second) with FLAG_ACTIVITY_CLEAR_TASK, so the Play Store
                //    task was destroyed and recreated nonstop and the download never started. Now openStore
                //    uses only NEW_TASK, which brings the existing task to the front instead of recreating it.
                UpdateFlowManager.showOverlay(
                    applicationContext,
                    updatingPkg,
                    UpdateFlowManager.currentStage(applicationContext)
                )
                // Same gate as the loop (relaunchStoreIfDue): quick if Google Play was being seen, more and
                // more spaced if it fails to appear. The reason says what showed up, without assuming it was
                // the user: on one device it was Play Store's own system dialog closing.
                if (!bloqueado) {
                    relaunchStoreIfDue(
                        applicationContext, updatingPkg, SystemClock.elapsedRealtime(),
                        "in front appeared ${frenteTexto(applicationContext, packageName, false)}"
                    )
                }
                return
            }
        }

        // Make sure it does not use battery while the screen is off.
        // This goes AFTER the UPDATE_APP check, which does need to work with the screen off.
        if (!cachedScreenInteractive) {
            return
        }

        // ── Google Play surgical window (user chose Play, or fallback) ──
        if (!f.playUpdateActive && PlayStoreSurgicalManager.isActive(applicationContext)) {
            if (UpdateFlowManager.isKeyguardLocked(applicationContext)) {
                PlayStoreSurgicalManager.onKeyguardOrScreenOff(applicationContext)
                return
            }
            if (PlayStoreSurgicalManager.shouldMonitorOverlay(applicationContext)) {
                if (eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
                    if (packageName == PKG_PLAY_STORE) {
                        lastSurgicalEvalAt = 0L
                        evaluateSurgicalPlayStoreScreen(fromTicker = false)
                    }
                    return
                }
                if (packageName == PKG_PLAY_STORE ||
                    packageName == "com.google.android.gms" ||
                    packageName == "com.google.android.gsf.login"
                ) {
                    evaluateSurgicalPlayStoreScreen(fromTicker = false)
                    return
                } else if (PlayStoreSurgicalManager.getPhase(applicationContext) == PlayStoreSurgicalPolicy.Phase.PASS_THROUGH_AUTH &&
                    isBrowserPackage(packageName)
                ) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    return
                } else if (PlayStoreSurgicalManager.getPhase(applicationContext) != PlayStoreSurgicalPolicy.Phase.LAUNCHING &&
                    isLauncherPackage(packageName) &&
                    eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                ) {
                    PlayStoreSurgicalManager.cancel(applicationContext, returnToStore = false)
                    return
                } else if (packageName != NIVUT_PKG &&
                    packageName != "com.android.systemui" &&
                    packageName != "com.google.android.packageinstaller" &&
                    packageName != "com.android.packageinstaller" &&
                    !isSystemOrInputPackage(packageName)
                ) {
                    val nowEl = SystemClock.elapsedRealtime()
                    if (nowEl - lastSurgicalRelaunchAt >= 1800L) {
                        lastSurgicalRelaunchAt = nowEl
                        PlayStoreSurgicalManager.relaunchListing(applicationContext)
                    }
                    return
                }
            }
        }

        // ── Scroll: keep image boxes glued to the content ──
        // TYPE_VIEW_SCROLLED is emitted very many times during a scroll and does not trigger the
        // other blocks (WhatsApp/payments/WebView/Settings), so it is handled separately and
        // cheaply. Details in handleScrollEvent.
        if (eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            // Scrolling inside the captive portal window is a SIGN OF LIFE (the user is reading the Wi-Fi
            // terms). This `return` used to exit before reaching the portal code, which only counted
            // CONTENT_CHANGED, so the window could be closed while the user was mid-read. It is a package
            // comparison: free on the hot path.
            if (f.captivePortalGuard && captiveOpenedAt != 0L &&
                (CaptivePortalPolicy.isCaptivePortalWindow(packageName, null) ||
                    (captivePortalPkg != null && packageName == captivePortalPkg))
            ) {
                captiveLastActivityAt = SystemClock.elapsedRealtime()
            }
            handleScrollEvent(ev, packageName, f)
            return
        }

        // Block Google Play Store through accessibility outside the update flow and outside the
        // temporary install window.
        // (The Nivut store route does not open Play Store, so it does not exempt it; free Play Store
        // stays closed even with playStoreOpenNoImagesEffective, redirecting to the Nivut store or
        // Home except inside a surgical window.)
        val allowPlayTemp = f.tempInstallActive &&
            org.nivut.app.mdm.TempInstallWindowManager.isActive(applicationContext)
        val allowSurgicalMonitor = PlayStoreSurgicalManager.shouldMonitorOverlay(applicationContext)
        val surgicalHandedOff = PlayStoreSurgicalManager.isHandedOff(applicationContext)
        val restrictDirectPlay = f.playStoreAccessibilityBlocked ||
            f.playStoreOpenNoImagesEffective ||
            surgicalHandedOff
        if (!f.playUpdateActive && !allowPlayTemp && !allowSurgicalMonitor && restrictDirectPlay) {
            if (packageName == PKG_PLAY_STORE) {
                if (UpdateFlowManager.isFinishingNoticeActive()) {
                    return
                }
                Log.w(TAG, "🚫 Accessibility block of Google Play Store active. Blocking and redirecting...")
                Layer3Audit.anotar(
                    applicationContext, "play-store", packageName, null,
                    "Play Store accessibility block active", true
                )
                overlayManager.hideBlockingMessageOverlay()
                overlayManager.hideSurgicalOverlay()
                if (surgicalHandedOff || org.nivut.app.mdm.PlayStoreManager.isOpen(applicationContext)) {
                    PlayStoreSurgicalManager.bringStoreToFront(applicationContext)
                } else {
                    performGlobalAction(GLOBAL_ACTION_HOME)
                }
                // With a silent install in progress (the store, or the store route of an update) restrictions
                // are NOT re-imposed: it would cut the install halfway. Whoever opened that window closes it.
                if (!f.updateInProgress && !PlayStoreSurgicalManager.isActive(applicationContext)) {
                    policyManager.restoreInstallRestrictions()
                }
                return
            } else if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                !UpdateFlowManager.isFinishingNoticeActive()
            ) {
                val splitPlay = findWindowRootForPackages(
                    setOf(PKG_PLAY_STORE),
                    allowActiveFallback = false,
                    requireMultiAppWindow = true
                )
                if (splitPlay != null) {
                    splitPlay.first.recycle()
                    Log.w(TAG, "🚫 Play Store open in multi-window. Blocking and returning to Home...")
                    Layer3Audit.anotar(
                        applicationContext, "play-store", PKG_PLAY_STORE, null,
                        "Play Store block in multi-window", true
                    )
                    overlayManager.hideBlockingMessageOverlay()
                    overlayManager.hideSurgicalOverlay()
                    performGlobalAction(GLOBAL_ACTION_HOME)
                    if (!f.updateInProgress && !PlayStoreSurgicalManager.isActive(applicationContext)) {
                        policyManager.restoreInstallRestrictions()
                    }
                    return
                }
            }
        }

        // ── Update the real-apps package stack ──
        if (packageName == "com.android.systemui" &&
            eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        ) {
            val sysCls = ev.className?.toString()?.lowercase() ?: ""
            if (sysCls.contains("notification") || sysCls.contains("shade")) {
                originClearedByLauncher = true
            }
        }
        trackPackage(packageName)
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            !WEBVIEW_PROVIDER_PACKAGES.contains(packageName) &&
            !isSystemOrInputPackage(packageName)
        ) {
            nivutInForeground = false
        }

        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            !AccessibilityBouncePolicy.isTransientWindowPackage(packageName)
        ) {
            val evCls = ev.className?.toString()
            if (packageName != PKG_WHATSAPP && packageName != PKG_WHATSAPP_BUSINESS) {
                lastWaWindowClassName = null
                mainHandler.removeCallbacks(whatsappScanRunnable)
            }
            lastPhotoEventPkg = packageName
            lastPhotoEventCls = evCls
            lastGAccWindowPkg = packageName
            lastGAccWindowCls = evCls
            lastLegalEventPkg = packageName
            lastLegalEventCls = evCls
        }

        // ── Block WhatsApp Status and Channels ──
        if ((f.waStatus || f.waChannels) &&
            (packageName == PKG_WHATSAPP || packageName == PKG_WHATSAPP_BUSINESS)) {
            handleWhatsAppBlocking(eventType, ev, packageName, f.waStatus, f.waChannels)
        }

        // ── Best-effort bounce of WhatsApp's in-app VIDEO viewer (video/GIF switch) ──
        if (f.waVideoBlock &&
            eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            (packageName == PKG_WHATSAPP || packageName == PKG_WHATSAPP_BUSINESS)) {
            handleWhatsAppVideoBounce()
        }

        // ── Google account settings (YouTube history, My Activity) ──
        //
        // Hot-path cost: an already cached boolean, an integer comparison and at most three string
        // comparisons on the package name. Only on WINDOW CHANGE, which is when a new screen
        // appears, not on CONTENT_CHANGED, which arrives ten times a second.
        if (f.googleAccountWeb &&
            eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            GoogleAccountWebPolicy.isCandidatePackage(packageName)
        ) {
            if (handleGoogleAccountWebBounce(ev, packageName, f.googleAccountStrict)) return
        }

        // ── Block Gemini in Google Messages (switch: block_gemini_messages) ──
        if (f.geminiMessages && packageName == org.nivut.app.mdm.GeminiMessagesPolicy.PKG_MESSAGING) {
            if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                ev.className?.toString()?.takeIf { it.isNotBlank() }?.let {
                    lastGeminiMessagingWindowClass = it
                }
            }
            handleGeminiMessagesBlocking(eventType)
        }

        // ── Contact photo picker / Google Illustrations (switch: block_contact_photo_picker) ──
        if (f.contactPhotoPicker && eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (handleContactPhotoPickerBounce(ev.className?.toString(), packageName)) return
        }

        // ── "Sign in to the network" window (captive portal) ──
        // See mdm/CaptivePortalPolicy.kt: this window bypasses the VPN by design, so layer 2 can do
        // NOTHING there. This is the only thing that can.
        if (f.captivePortalGuard) {
            if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                updateCaptivePortalState(packageName, ev.className?.toString())
            } else if (captiveOpenedAt != 0L &&
                (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
                 eventType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
                 eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) &&
                (CaptivePortalPolicy.isCaptivePortalWindow(packageName, ev.className?.toString()) ||
                    (captivePortalPkg != null && packageName == captivePortalPkg))
            ) {
                // Sign of life of the window: the page changed, or the user interacted (click, scroll), i.e.
                // someone is using it. Resets the inactivity clock (see IDLE_CLOSE_MS). It goes BEFORE the
                // CONTENT_CHANGED debounce below on purpose: a slow procedure must not be closed because the
                // debounce swallowed exactly the events proving the user was there.
                captiveLastActivityAt = SystemClock.elapsedRealtime()
            }
        } else if (captiveOpenedAt != 0L) {
            finishCaptivePortalSession()
        }

        // Debounce for CONTENT_CHANGED (fires very often)
        if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastCheckedAt < DEBOUNCE_MS) return
            lastCheckedAt = now
        }

        if (VERBOSE) {
            Log.d(TAG, "EVENT pkg=$packageName type=${eventType.toEventName()} stack=${appPackageStack.toList()}")
        }

        // ── Bloqueo de WebView ──
        handleWebViewBlocking(packageName, eventType, ev.className?.toString(), ev)

        // ── Bounce Licenses and Legal Terms in Settings ──
        //
        // It used to be a blind GLOBAL_ACTION_BACK, with no debounce, no exception for the
        // administrator and no verification. That is exactly the shape of the "bounces far too many
        // things, Settings can hardly be opened" bug. It now has the two minimal guards every other
        // bounce in this file has.
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            (isSettingsPackage(packageName) ||
                packageName == GoogleAccountWebPolicy.PKG_GMS ||
                packageName == PKG_HTML_VIEWER)
        ) {
            val cls = ev.className?.toString() ?: ""
            if (isLegalOrLicenseScreen(packageName, cls) &&
                !org.nivut.app.security.SessionManager.isActive()
            ) {
                val now = SystemClock.elapsedRealtime()
                if (now < legalBounceBackoffUntil) {
                    scheduleDeferredLegalRecheck(packageName, cls, legalBounceBackoffUntil - now)
                } else if (performLegalLicenseBounce(packageName, cls)) {
                    return
                }
            }
        }

        // ── Bounce per-app language change (Android 13+ / API 33+) ──
        if (f.localeChangeBlocked &&
            eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            isSettingsPackage(packageName)
        ) {
            val cls = ev.className?.toString() ?: ""
            if ((cls.contains("AppLocalePicker", ignoreCase = true) ||
                 cls.contains("AppLocaleDetails", ignoreCase = true) ||
                 cls.contains("LocalePicker", ignoreCase = true)) &&
                !org.nivut.app.security.SessionManager.isActive()
            ) {
                Log.w(TAG, "🚫 Language picker detected ($cls): bouncing the user.")
                Layer3Audit.anotar(
                    applicationContext, "idioma", packageName, cls,
                    "system or per-app language picker blocked", true
                )
                val match = findWindowRootForPackages(setOf(packageName))
                val isFocused = if (match != null) {
                    match.first.recycle()
                    match.second
                } else {
                    true
                }
                performGlobalAction(if (isFocused) GLOBAL_ACTION_BACK else GLOBAL_ACTION_HOME)
                return
            }
        }

        // ── Selective bounce of Nivut inside Accessibility in Settings ──
        if (!isSettingsPackage(packageName)) {
            if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                !AccessibilityBouncePolicy.isTransientWindowPackage(packageName)
            ) {
                inAccessibilityContext = false
                lastSettingsClass = ""
                lastSettingsWindowTitleFolded = ""
            }
        } else if (f.accSettingsBounce) {
            if (handleAccessibilitySettingsBounce(ev, eventType)) return
        }

        // ── Anti-evasion in Settings ──
        if (f.settingsEvasion && isSettingsPackage(packageName)) {
            handleSettingsAntiEvasion(packageName)
        }

        // ── Secret codes in the dialer ──
        if (packageName.contains("dialer", ignoreCase = true) ||
            packageName.contains("phone", ignoreCase = true) ||
            packageName.contains("contact", ignoreCase = true)) {
            handleDialerIntercept(eventType)
        }

        // ── Image covering in Wi-Fi captive portals ──
        handleCaptivePortalImageCover(packageName)
    }

    // ──────────────────────────────────────────────
    // Fast scroll path (Wi-Fi captive portals)
    // ──────────────────────────────────────────────
    private fun handleScrollEvent(ev: AccessibilityEvent, packageName: String, f: Flags) {
        if (f.playUpdateActive) return
        // O(1) check: if nothing is covered, this event does not interest us.
        if (overlayManager.regionCount() == 0) return

        // 1. Advance by the event's own delta.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val dx = ev.scrollDeltaX
            val dy = ev.scrollDeltaY
            // -1 is the sentinel for "the sender did not report the delta".
            if (dx != -1 || dy != -1) {
                overlayManager.translateRegions(
                    if (dx == -1) 0 else dx,
                    if (dy == -1) 0 else dy
                )
            }
        }

        // 2. Real correction, with debounce.
        val nowScroll = SystemClock.elapsedRealtime()
        if (nowScroll - lastImageScrollAt < IMAGE_SCROLL_DEBOUNCE_MS) return
        lastImageScrollAt = nowScroll
        handleCaptivePortalImageCover(packageName)
    }

    // ──────────────────────────────────────────────
    // Image covering in Wi-Fi captive portals
    // ──────────────────────────────────────────────
    private fun handleCaptivePortalImageCover(packageName: String) {
        if (captiveOpenedAt == 0L) {
            if (overlayManager.hasRegions("captive:")) {
                overlayManager.clearStaleRegions("captive:", emptySet())
            }
            return
        }
        val f = flags()
        if (!f.captivePortalCoverImages) {
            if (overlayManager.hasRegions("captive:")) {
                overlayManager.clearStaleRegions("captive:", emptySet())
            }
            return
        }

        // Ignore keyboard (IME) and SystemUI windows so boxes do not flicker or vanish while typing credentials.
        if (packageName == "com.android.systemui" || AccessibilityBouncePolicy.isImePackageBySegment(packageName)) {
            return
        }

        val isProvider = WEBVIEW_PROVIDER_PACKAGES.contains(packageName)
        val trackedPortalPkg = captivePortalPkg
        val activePkg = when {
            CaptivePortalPolicy.isCaptivePortalWindow(packageName, null) ||
                (trackedPortalPkg != null && packageName == trackedPortalPkg) -> packageName
            isProvider && trackedPortalPkg != null -> trackedPortalPkg
            isProvider -> getOriginApp() ?: packageName
            else -> packageName
        }

        // While the captive portal window is visible (even in split screen) its non-clickable <img>
        // nodes are covered; clickable/editable controls (Connect, captcha, plans) stay visible.
        val esPortal = CaptivePortalPolicy.isCaptivePortalWindow(activePkg, null) ||
            (trackedPortalPkg != null && activePkg == trackedPortalPkg)

        if (esPortal) {
            runCaptivePortalImageCover(activePkg)
        } else if (trackedPortalPkg != null && hasActiveCaptivePortalWindow()) {
            runCaptivePortalImageCover(trackedPortalPkg)
        } else if (overlayManager.hasRegions("captive:")) {
            overlayManager.clearStaleRegions("captive:", emptySet())
        }
    }

    private val pathStack = IntArray(MAX_TREE_DEPTH + 2)
    private var nodeBudget = 0

    private fun runCaptivePortalImageCover(activePkg: String) {
        val targetPkgs = buildSet {
            add(activePkg)
            captivePortalPkg?.let { add(it) }
        }
        val match = findWindowRootForPackages(targetPkgs) ?: return
        val root = match.first
        try {
            val rootPkg = root.packageName?.toString() ?: ""
            if (rootPkg == NIVUT_PKG ||
                rootPkg == "com.android.systemui" ||
                AccessibilityBouncePolicy.isImePackageBySegment(rootPkg)
            ) {
                // Ignore if the window is ours, SystemUI or keyboard, so overlays are not erased
                return
            }
            val foundKeys = mutableSetOf<String>()
            nodeBudget = MAX_NODES_PER_SCAN
            scanCaptivePortalNode(root, 0, foundKeys)
            overlayManager.clearStaleRegions("captive:", foundKeys)
        } finally {
            root.recycle()
        }
    }

    private fun buildCaptivePortalKey(depth: Int): String {
        val sb = StringBuilder(16)
        sb.append("captive:")
        for (i in 0 until depth) {
            sb.append(pathStack[i])
            sb.append('.')
        }
        return sb.toString()
    }

    private fun scanCaptivePortalNode(node: AccessibilityNodeInfo, depth: Int, foundKeys: MutableSet<String>) {
        if (depth > MAX_TREE_DEPTH) return
        if (nodeBudget-- <= 0) return

        val className = node.className?.toString()
        if (className == CaptivePortalPolicy.WEB_CONTAINER_CLASS) {
            // The WebView is NOT covered: descend through its children.
        } else if (className != null && className in CaptivePortalPolicy.WEB_IMAGE_CLASS_NAMES) {
            // An image that is also a control is the "Connect" button, the captcha or the plan card.
            // Covering it would prevent the login.
            if (!node.isClickable && !node.isEditable) {
                val rectPortal = Rect()
                node.getBoundsInScreen(rectPortal)
                if (!rectPortal.isEmpty && node.isVisibleToUser) {
                    val keyPortal = buildCaptivePortalKey(depth)
                    foundKeys.add(keyPortal)
                    overlayManager.blockRegion(keyPortal, rectPortal)
                }
                return
            }
        }

        val childCount = node.childCount
        for (i in 0 until childCount) {
            val child = node.getChild(i) ?: continue
            try {
                pathStack[depth] = i
                scanCaptivePortalNode(child, depth + 1, foundKeys)
            } finally {
                child.recycle()
            }
        }
    }

    // ──────────────────────────────────────────────
    // Multi-window search (split-screen / PiP / free windows)
    // ──────────────────────────────────────────────
    private fun hasNoInteractiveWindows(): Boolean = try {
        windows.isEmpty()
    } catch (_: Exception) {
        true
    }

    /**
     * Looks among the `TYPE_APPLICATION` windows for one belonging to [pkgs] and returns
     * `(root, isFocused)`. Recycles every obtained `AccessibilityNodeInfo` that is not returned;
     * the caller MUST recycle `root` in a `try/finally`.
     */
    private fun findWindowRootForPackages(
        pkgs: Set<String>,
        allowActiveFallback: Boolean = true,
        requireMultiAppWindow: Boolean = false
    ): Pair<AccessibilityNodeInfo, Boolean>? {
        if (pkgs.isEmpty()) return null
        try {
            val winList = windows
            if (requireMultiAppWindow) {
                var appWindows = 0
                for (w in winList) {
                    if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                        appWindows++
                        if (appWindows >= 2) break
                    }
                }
                if (appWindows < 2) return null
            }
            var unfocusedMatch: AccessibilityNodeInfo? = null
            for (w in winList) {
                if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val wRoot = w.root ?: continue
                val wPkg = wRoot.packageName?.toString()
                if (wPkg != null && wPkg in pkgs) {
                    if (w.isFocused) {
                        unfocusedMatch?.recycle()
                        return wRoot to true
                    }
                    if (unfocusedMatch == null) {
                        unfocusedMatch = wRoot
                    } else {
                        wRoot.recycle()
                    }
                } else {
                    wRoot.recycle()
                }
            }
            if (unfocusedMatch != null) {
                return unfocusedMatch to false
            }
        } catch (e: Exception) {
            if (VERBOSE) Log.w(TAG, "Error consultando windows: ${e.message}")
        }
        if (!allowActiveFallback) return null
        val fallback = try { rootInActiveWindow } catch (_: Exception) { null } ?: return null
        val fPkg = fallback.packageName?.toString()
        return if (fPkg != null && fPkg in pkgs) {
            fallback to true
        } else {
            fallback.recycle()
            null
        }
    }

    private fun isPackageWindowFocused(pkg: String): Boolean {
        val match = findWindowRootForPackages(setOf(pkg)) ?: return true
        match.first.recycle()
        return match.second
    }

    // ──────────────────────────────────────────────
    // Rastreo de paquetes
    // ──────────────────────────────────────────────
    private fun isSystemOrInputPackage(pkg: String): Boolean {
        if (pkg.isEmpty()) return false
        // Memoized: the answer for a given package never changes, and computing it involved a
        // lowercase (which allocates a new String) plus several contains.
        sysInputCache[pkg]?.let { return it }
        val lower = pkg.lowercase()
        val result = pkg == NIVUT_PKG ||
               pkg == "com.android.systemui" ||
               lower.contains("captiveportal") ||
               AccessibilityBouncePolicy.isImePackageBySegment(pkg)
        if (sysInputCache.size < 256) sysInputCache[pkg] = result
        return result
    }

    private var originClearedByLauncher = false

    private fun trackPackage(packageName: String) {
        // Deliberate order: first the two checks that are in-memory HashSet lookups, and only then
        // the one that may touch the browser cache.
        if (WEBVIEW_PROVIDER_PACKAGES.contains(packageName)) return
        if (isSystemOrInputPackage(packageName)) return
        if (isBrowserPackage(packageName)) return

        // It is a real app: restores fresh attribution even if it was already on top of the stack
        // (e.g. the user returned from the launcher to the same app).
        originClearedByLauncher = false
        if (appPackageStack.firstOrNull() == packageName) return

        appPackageStack.addFirst(packageName)
        if (appPackageStack.size > 5) appPackageStack.removeLast()
    }

    private fun getOriginApp(): String? = appPackageStack.firstOrNull()

    private fun getFreshOriginApp(): String? =
        if (originClearedByLauncher) null else appPackageStack.firstOrNull()

    private fun isNivutWindowFocused(): Boolean {
        val match = findWindowRootForPackages(setOf(NIVUT_PKG)) ?: return false
        val focused = match.second
        match.first.recycle()
        return focused
    }

    // ──────────────────────────────────────────────
    // Main WebView blocking logic
    // ──────────────────────────────────────────────
    private fun handleWebViewBlocking(
        packageName: String,
        eventType: Int,
        activityClass: String? = null,
        event: AccessibilityEvent? = null
    ) {
        if (WEBVIEW_PROVIDER_PACKAGES.contains(packageName)) {
            if (nivutInForeground && isNivutWindowFocused()) {
                if (VERBOSE) Log.d(TAG, "WebView provider inside focused Nivut: allowed ($packageName)")
                return
            }
            // Captive portal Custom Tab under CaptivePortalPolicy surveillance.
            if (captiveCustomTabActive && packageName == captivePortalPkg) {
                return
            }
            val originApp = getFreshOriginApp()
            if (VERBOSE) Log.d(TAG, "WebView provider detectado. originApp=$originApp")
            if (originApp != null && WebViewBlockManager.isBlocked(this, originApp)) {
                Log.w(TAG, "🚫 Blocking WebView of $originApp (provider=$packageName)")
                triggerBlock(originApp, triggerPkg = packageName, isFocused = isPackageWindowFocused(packageName))
                return
            }
            // com.android.chrome is in both WEBVIEW_PROVIDER_PACKAGES and browsers; respect the direct
            // block on the browser if the admin marked it.
            if (isBrowserPackage(packageName) && WebViewBlockManager.isBlocked(this, packageName)) {
                checkAndBlockWebViewInTree(packageName, eventType)
                return
            }
            // Fail-closed: if there is no fresh origin (after Launcher/notification or an Accessibility
            // restart), evaluate attributing to the window's own package (inherits global policy).
            val effectiveSubject = if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
                activeAllowedCustomTabPkg == packageName &&
                activeAllowedCustomTabSubject != null
            ) {
                activeAllowedCustomTabSubject!!
            } else {
                originApp?.takeIf { it != packageName } ?: packageName
            }
            if (!WebViewBlockManager.isBlocked(this, effectiveSubject)) {
                maybeDetectEmbeddedBrowser(
                    subjectPkg = effectiveSubject,
                    windowPkg = packageName,
                    eventType = eventType,
                    activityClass = activityClass,
                    fromWebViewOrBrowserWindow = true,
                    event = event
                )
            }
            return
        }

        if (isBrowserPackage(packageName)) {
            // Captive portal Custom Tab under CaptivePortalPolicy surveillance.
            if (captiveCustomTabActive && packageName == captivePortalPkg) {
                return
            }
            val originApp = getFreshOriginApp()
            if (VERBOSE) Log.d(TAG, "Browser detectado. originApp=$originApp")
            if (originApp != null && originApp != packageName && WebViewBlockManager.isBlocked(this, originApp)) {
                Log.w(TAG, "🚫 Blocking Custom Tab/Browser of $originApp (browser=$packageName)")
                triggerBlock(originApp, triggerPkg = packageName, isFocused = isPackageWindowFocused(packageName))
                return
            }
            if (WebViewBlockManager.isBlocked(this, packageName)) {
                checkAndBlockWebViewInTree(packageName, eventType)
                return
            }
            val effectiveSubject = if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
                activeAllowedCustomTabPkg == packageName &&
                activeAllowedCustomTabSubject != null
            ) {
                activeAllowedCustomTabSubject!!
            } else {
                originApp?.takeIf { it != packageName } ?: packageName
            }
            if (!WebViewBlockManager.isBlocked(this, effectiveSubject)) {
                maybeDetectEmbeddedBrowser(
                    subjectPkg = effectiveSubject,
                    windowPkg = packageName,
                    eventType = eventType,
                    activityClass = activityClass,
                    fromWebViewOrBrowserWindow = true,
                    event = event
                )
            }
            return
        }

        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            activeAllowedCustomTabPkg != null &&
            packageName != activeAllowedCustomTabPkg &&
            !isSystemOrInputPackage(packageName)
        ) {
            clearActiveCustomTabWatch()
        }

        if (!WebViewBlockManager.isBlocked(this, packageName)) {
            // ── STRUCTURAL DETECTOR OF EMBEDDED BROWSERS / CUSTOM TABS ──
            maybeDetectEmbeddedBrowser(
                subjectPkg = packageName,
                windowPkg = packageName,
                eventType = eventType,
                activityClass = activityClass,
                fromWebViewOrBrowserWindow = false,
                event = event
            )
            return
        }
        checkAndBlockWebViewInTree(packageName, eventType)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // STRUCTURAL DETECTOR OF EMBEDDED BROWSERS
    // See mdm/EmbeddedBrowserDetector.kt: the whole decision lives there, in a pure function with
    // a test bench. Here is only the portrait and the brake.
    // ─────────────────────────────────────────────────────────────────────────

    private var lastIabScanKey: String? = null
    private var lastIabScanAt = 0L
    private val iabRetryRunnables = mutableListOf<Runnable>()
    private var activeAllowedCustomTabPkg: String? = null
    private var activeAllowedCustomTabSubject: String? = null
    private var activeAllowedCustomTabActivity: String? = null
    private var lastCustomTabContentCheckAt = 0L
    private var lastFragmentContentCheckPkg: String? = null
    private var lastFragmentContentCheckAt = 0L

    private fun cancelIabRetries() {
        iabRetryRunnables.forEach { mainHandler.removeCallbacks(it) }
        iabRetryRunnables.clear()
    }

    private fun clearActiveCustomTabWatch() {
        activeAllowedCustomTabPkg = null
        activeAllowedCustomTabSubject = null
        activeAllowedCustomTabActivity = null
        lastCustomTabContentCheckAt = 0L
    }

    private fun maybeDetectEmbeddedBrowser(
        subjectPkg: String,
        windowPkg: String,
        eventType: Int,
        activityClass: String?,
        fromWebViewOrBrowserWindow: Boolean,
        event: AccessibilityEvent? = null
    ) {
        val f = flags()
        val appMode = WebViewBlockManager.getAppMode(this, subjectPkg)
        val plan = EmbeddedBrowserDetector.resolveEffectivePlan(
            f.iabFinder, f.iabSimulation, f.iabMode, appMode
        )
        if (plan.modo == EmbeddedBrowserDetector.Modo.OFF) {
            if (activeAllowedCustomTabPkg == windowPkg) {
                clearActiveCustomTabWatch()
            }
            return
        }

        val now = SystemClock.elapsedRealtime()

        // Bounded watch on CONTENT_CHANGED:
        //  1) Allowed Custom Tab active (OAuth / payments): cheap re-scan every 700 ms to cut
        //     trampolines ("Help", "Privacy", external navigation) at no cost outside Custom Tabs.
        //  2) Single-Activity apps / Fragments / BottomSheets: bounded re-scan every 3 s on
        //     subtree/pane changes.
        if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            if (activeAllowedCustomTabPkg == windowPkg) {
                if (now - lastCustomTabContentCheckAt < IAB_CUSTOM_TAB_CONTENT_THROTTLE_MS) return
                lastCustomTabContentCheckAt = now
                runIabDetection(
                    subjectPkg = activeAllowedCustomTabSubject ?: subjectPkg,
                    windowPkg = windowPkg,
                    activityClass = activeAllowedCustomTabActivity ?: activityClass,
                    plan = plan,
                    f = f,
                    fromWebViewOrBrowserWindow = true,
                    isFinalRetry = true
                )
                return
            }
            if (!fromWebViewOrBrowserWindow &&
                !WEBVIEW_PROVIDER_PACKAGES.contains(windowPkg) &&
                !isSystemOrInputPackage(windowPkg)
            ) {
                val types = event?.contentChangeTypes ?: 0
                val relevantChange = types == 0 ||
                    (types and AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE) != 0 ||
                    (types and AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_APPEARED) != 0 ||
                    (types and AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_TITLE) != 0
                if (!relevantChange) return
                if (lastFragmentContentCheckPkg == windowPkg &&
                    now - lastFragmentContentCheckAt < IAB_FRAGMENT_CONTENT_THROTTLE_MS
                ) {
                    return
                }
                lastFragmentContentCheckPkg = windowPkg
                lastFragmentContentCheckAt = now
                runIabDetection(
                    subjectPkg = subjectPkg,
                    windowPkg = windowPkg,
                    activityClass = activityClass,
                    plan = plan,
                    f = f,
                    fromWebViewOrBrowserWindow = false,
                    isFinalRetry = true
                )
            }
            return
        }

        if (eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return

        val actKey = activityClass?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "*"
        val scanKey = "$subjectPkg|$windowPkg|$actKey"
        if (lastIabScanKey == scanKey && now - lastIabScanAt < IAB_REARM_MS) return
        lastIabScanKey = scanKey
        lastIabScanAt = now

        cancelIabRetries()
        val done = runIabDetection(
            subjectPkg = subjectPkg,
            windowPkg = windowPkg,
            activityClass = activityClass,
            plan = plan,
            f = f,
            fromWebViewOrBrowserWindow = fromWebViewOrBrowserWindow,
            isFinalRetry = false
        )
        if (!done) {
            val delays = if (fromWebViewOrBrowserWindow) {
                longArrayOf(450L, 1_100L, 2_000L)
            } else {
                longArrayOf(550L, 1_400L)
            }
            delays.forEachIndexed { idx, delayMs ->
                val isLast = idx == delays.lastIndex
                val r = Runnable {
                    org.nivut.app.util.Safe.guard("a11y.iabRetryScan") {
                        val fNow = flags()
                        if (fNow.suspended || webViewBlockInProgress) return@guard
                        if (WebViewBlockManager.isBlocked(this, subjectPkg)) return@guard
                        val appModeNow = WebViewBlockManager.getAppMode(this, subjectPkg)
                        val planNow = EmbeddedBrowserDetector.resolveEffectivePlan(
                            fNow.iabFinder, fNow.iabSimulation, fNow.iabMode, appModeNow
                        )
                        if (planNow.modo == EmbeddedBrowserDetector.Modo.OFF) return@guard
                        val finished = runIabDetection(
                            subjectPkg = subjectPkg,
                            windowPkg = windowPkg,
                            activityClass = activityClass,
                            plan = planNow,
                            f = fNow,
                            fromWebViewOrBrowserWindow = fromWebViewOrBrowserWindow,
                            isFinalRetry = isLast
                        )
                        if (finished) {
                            cancelIabRetries()
                        }
                    }
                }
                iabRetryRunnables.add(r)
                mainHandler.postDelayed(r, delayMs)
            }
        }
    }

    /** Returns true if it already blocked, applied the anti-loop, armed active watch or is exempt (stops retries). */
    private fun runIabDetection(
        subjectPkg: String,
        windowPkg: String,
        activityClass: String?,
        plan: EmbeddedBrowserDetector.EffectivePlan,
        f: Flags,
        fromWebViewOrBrowserWindow: Boolean,
        isFinalRetry: Boolean
    ): Boolean {
        val match = findWindowRootForPackages(setOf(windowPkg)) ?: return false
        val root = match.first
        val isFocused = match.second
        val retrato = try {
            buildIabRetrato(root, subjectPkg, windowPkg, activityClass, fromWebViewOrBrowserWindow)
        } catch (e: Exception) {
            Log.w(TAG, "IAB: could not build the portrait of $subjectPkg: ${e.message}")
            null
        } finally {
            root.recycle()
        } ?: return false

        if (fromWebViewOrBrowserWindow && !retrato.esCustomTab) {
            val actLower = retrato.activityClass.lowercase()
            val seemsStandaloneBrowser = actLower.contains("chrometabbed") ||
                actLower.contains("sbrowsermain") ||
                actLower.contains("fenix.homeactivity") ||
                retrato.idsDeVista.any {
                    it.contains("tab_switcher") || it.contains("tabs_button") || it.contains("new_tab_button")
                }
            return seemsStandaloneBrowser || isFinalRetry
        }

        if (EmbeddedBrowserDetector.isExempt(retrato)) return true

        // If a Custom Tab still shows an empty bar, "about:blank" or "Loading...", wait for the last
        // step of the ladder (up to 2 s) so slow OAuth is not blocked.
        if (!isFinalRetry && retrato.esCustomTab &&
            EmbeddedBrowserDetector.primeraUrlSaneada(retrato).isEmpty()
        ) {
            return false
        }

        val dnsResolver: (String) -> org.nivut.app.dns.RuleType? = { f.dnsRuleTrie.resolve(it) }
        val veredicto = EmbeddedBrowserDetector.evaluar(
            r = retrato,
            modo = plan.modo,
            reglasPermitidas = f.dnsAllowedDomains,
            reglasBloqueadas = f.dnsBlockedDomains,
            resolveDnsRule = dnsResolver,
            googleAccountStrict = f.googleAccountStrict
        )
        if (!veredicto.esBloqueable()) {
            if (fromWebViewOrBrowserWindow &&
                retrato.esCustomTab &&
                veredicto == EmbeddedBrowserDetector.Veredicto.WEBVIEW_DE_CONTENIDO
            ) {
                activeAllowedCustomTabPkg = windowPkg
                activeAllowedCustomTabSubject = subjectPkg
                activeAllowedCustomTabActivity = retrato.activityClass.ifBlank { activityClass }
                lastCustomTabContentCheckAt = SystemClock.elapsedRealtime()
                return true
            }
            return false
        }

        if (activeAllowedCustomTabPkg == windowPkg) {
            clearActiveCustomTabWatch()
        }

        val motivo = EmbeddedBrowserDetector.motivo(
            r = retrato,
            modo = plan.modo,
            reglasPermitidas = f.dnsAllowedDomains,
            reglasBloqueadas = f.dnsBlockedDomains,
            resolveDnsRule = dnsResolver,
            googleAccountStrict = f.googleAccountStrict
        )
        val detectedUrl = EmbeddedBrowserDetector.primeraUrlSaneada(retrato)
        val modeStr = EmbeddedBrowserDetector.modeLabel(plan.modo)

        if (plan.simulation) {
            EmbeddedBrowserDetector.anotar(
                packageName = subjectPkg,
                motivo = motivo,
                bloqueado = false,
                activityClass = retrato.activityClass,
                detectedUrl = detectedUrl,
                effectiveMode = modeStr
            )
            Log.i(TAG, "IAB (simulation [$modeStr]): $subjectPkg would be blocked — $motivo")
            return true
        }

        // Anti-loop EXCLUSIVE to strict WebView blocking with no Custom Tab or visible URL.
        // For a persistent embedded browser, escalate to GLOBAL_ACTION_HOME instead of loosening.
        val nowMs = SystemClock.elapsedRealtime()
        val allowAntiLoop = EmbeddedBrowserDetector.isAntiLoopAllowed(veredicto, retrato)
        var forceImmediateHome = false
        if (allowAntiLoop) {
            val antiLoop = EmbeddedBrowserDetector.checkAndRecordAntiLoop(
                packageName = subjectPkg,
                activityClass = retrato.activityClass,
                nowMs = nowMs
            )
            if (!antiLoop.shouldBlock) {
                if (antiLoop.cooldownJustStarted) {
                    EmbeddedBrowserDetector.anotar(
                        packageName = subjectPkg,
                        motivo = "anti-bucle activado ($motivo)",
                        bloqueado = false,
                        activityClass = retrato.activityClass,
                        detectedUrl = detectedUrl,
                        effectiveMode = modeStr,
                        antiLoopTriggered = true
                    )
                    Log.w(TAG, "🛡️ IAB anti-loop for $subjectPkg (${retrato.activityClass}): temporary pause after repeated bounces — $motivo")
                }
                return true
            }
        } else if (veredicto == EmbeddedBrowserDetector.Veredicto.NAVEGADOR_EMBEBIDO) {
            forceImmediateHome = EmbeddedBrowserDetector.shouldEscalateBrowserBlockToHome(subjectPkg, nowMs)
        }

        EmbeddedBrowserDetector.anotar(
            packageName = subjectPkg,
            motivo = motivo,
            bloqueado = true,
            activityClass = retrato.activityClass,
            detectedUrl = detectedUrl,
            effectiveMode = modeStr
        )
        Log.w(TAG, "🚫 IAB [$modeStr]: $subjectPkg — $motivo")
        triggerBlock(
            packageName = subjectPkg,
            motivo = "navegador embebido ($modeStr): $motivo",
            triggerPkg = if (windowPkg != subjectPkg) windowPkg else null,
            isFocused = isFocused,
            activityClass = retrato.activityClass,
            allowHomeStuckAntiLoop = allowAntiLoop,
            forceImmediateHome = forceImmediateHome
        )
        return true
    }

    /**
     * Walks the tree ONCE and builds the portrait. Uses the same limits as the other walks in
     * this file (`MAX_TREE_DEPTH`, `MAX_NODES_PER_SCAN`).
     */
    private fun buildIabRetrato(
        root: AccessibilityNodeInfo,
        subjectPkg: String,
        windowPkg: String,
        trackedActivityClass: String? = null,
        fromWebViewOrBrowserWindow: Boolean = false
    ): EmbeddedBrowserDetector.Retrato {
        nodeBudget = MAX_NODES_PER_SCAN
        val ids = ArrayList<String>(MAX_IAB_STRINGS)
        val editables = ArrayList<String>(MAX_IAB_STRINGS)
        val descripciones = ArrayList<String>(MAX_IAB_STRINGS)
        val urlsBarra = ArrayList<String>(MAX_IAB_STRINGS)
        val urlsTop = ArrayList<String>(MAX_IAB_STRINGS)
        val barraEditableEnfocada = booleanArrayOf(false)
        val titulosBarra = ArrayList<String>(12)
        val webViewTextosCortos = ArrayList<String>(MAX_WEBVIEW_FRAMELESS_TEXTS)
        val framelessBudget = intArrayOf(MAX_WEBVIEW_FRAMELESS_NODES)
        val pantalla = Rect()
        root.getBoundsInScreen(pantalla)
        val areaPantalla = (pantalla.width().toLong() * pantalla.height().toLong()).coerceAtLeast(1L)
        val topLimitY = pantalla.top + (pantalla.height().coerceAtLeast(1) / 4)
        val mayorWebView = longArrayOf(0L)

        val hayWebView = walkIab(
            node = root,
            depth = 0,
            ids = ids,
            editables = editables,
            descripciones = descripciones,
            urlsBarra = urlsBarra,
            urlsTop = urlsTop,
            barraEditableEnfocada = barraEditableEnfocada,
            titulosBarra = titulosBarra,
            webViewTextosCortos = webViewTextosCortos,
            framelessBudget = framelessBudget,
            areaPantalla = areaPantalla,
            pantallaTop = pantalla.top,
            topLimitY = topLimitY,
            mayorWebView = mayorWebView
        )

        val resolvedActivityClass = trackedActivityClass?.takeIf { it.isNotBlank() }
            ?: currentActivityClass(root)
        val esCustomTab = fromWebViewOrBrowserWindow &&
            EmbeddedBrowserDetector.isCustomTabOrEmbeddedBrowserWindow(
                windowPkg = windowPkg,
                activityClass = resolvedActivityClass,
                idsDeVista = ids,
                descripciones = descripciones
            )
        val rootCls = root.className?.toString()
        val esPortalCautivo = (captiveCustomTabActive && windowPkg == captivePortalPkg) ||
            (captiveOpenedAt != 0L && windowPkg == captivePortalPkg) ||
            CaptivePortalPolicy.isCaptivePortalWindow(subjectPkg, resolvedActivityClass) ||
            CaptivePortalPolicy.isCaptivePortalWindow(subjectPkg, rootCls) ||
            CaptivePortalPolicy.isCaptivePortalWindow(windowPkg, resolvedActivityClass)
        return EmbeddedBrowserDetector.Retrato(
            packageName = subjectPkg,
            activityClass = resolvedActivityClass,
            esPortalCautivo = esPortalCautivo,
            tieneWebView = hayWebView,
            fraccionWebView = (mayorWebView[0].toDouble() / areaPantalla.toDouble()).toFloat(),
            idsDeVista = ids,
            textosEditables = editables,
            descripciones = descripciones,
            esCustomTab = esCustomTab,
            urlsBarraDireccion = urlsBarra,
            urlsVisiblesTop = urlsTop,
            barraEditableEnfocada = barraEditableEnfocada[0],
            titulosBarra = titulosBarra,
            webViewTextosCortos = webViewTextosCortos
        )
    }

    private fun walkIab(
        node: AccessibilityNodeInfo,
        depth: Int,
        ids: ArrayList<String>,
        editables: ArrayList<String>,
        descripciones: ArrayList<String>,
        urlsBarra: ArrayList<String>,
        urlsTop: ArrayList<String>,
        barraEditableEnfocada: BooleanArray,
        titulosBarra: ArrayList<String>,
        webViewTextosCortos: ArrayList<String>,
        framelessBudget: IntArray,
        areaPantalla: Long,
        pantallaTop: Int,
        topLimitY: Int,
        mayorWebView: LongArray
    ): Boolean {
        if (depth > MAX_TREE_DEPTH) return false
        if (nodeBudget-- <= 0) return false

        val clase = node.className?.toString() ?: ""
        if (EmbeddedBrowserDetector.isWebViewClassName(clase)) {
            val r = Rect()
            node.getBoundsInScreen(r)
            val area = r.width().toLong() * r.height().toLong()
            if (area > mayorWebView[0]) mayorWebView[0] = area
            // Do NOT descend into the WebView DOM for ids/editables/descriptions/urlsTop (avoids URL
            // spoofing and truncated native bars). Only collect short isolated texts if the WebView takes
            // >= 35 % of the screen, to detect frameless escapes to the open web.
            if (area >= (areaPantalla * 35L) / 100L &&
                webViewTextosCortos.size < MAX_WEBVIEW_FRAMELESS_TEXTS &&
                framelessBudget[0] > 0
            ) {
                collectWebViewFramelessTexts(node, 0, webViewTextosCortos, framelessBudget)
            }
            return true
        }

        val viewIdLower = node.viewIdResourceName?.lowercase()
        val isAddrBar = viewIdLower != null && EmbeddedBrowserDetector.isAddressBarViewId(viewIdLower)
        val isTitleBar = viewIdLower != null && (
            viewIdLower.endsWith(":id/title_bar") ||
                viewIdLower.endsWith(":id/title") ||
                viewIdLower.contains("customtab_title") ||
                viewIdLower.contains("toolbar_title")
            )
        if (viewIdLower != null) {
            if (isAddrBar || ids.size < MAX_IAB_STRINGS) {
                ids.add(viewIdLower)
            }
            if (isAddrBar && urlsBarra.size < MAX_IAB_STRINGS) {
                node.text?.toString()?.let { if (it.isNotBlank()) urlsBarra.add(it) }
            }
            if (isTitleBar && titulosBarra.size < 12) {
                node.text?.toString()?.trim()?.take(160)?.let {
                    if (it.isNotBlank()) titulosBarra.add(it)
                }
            }
        }
        val esContenedorNoInteractivo = (clase.endsWith("Layout") || clase.endsWith("ViewGroup")) &&
            !node.isClickable && !node.isFocusable
        if (!esContenedorNoInteractivo && descripciones.size < MAX_IAB_STRINGS) {
            node.contentDescription?.toString()?.let { if (it.isNotBlank()) descripciones.add(it.lowercase()) }
        }
        if (node.isEditable) {
            if (isAddrBar) {
                // In browsers whose URL bar is an EditText (Samsung/Opera/Edge) it was already read into
                // urlsBarra; only mark focus if the user focused it to type.
                if (node.isFocused) {
                    barraEditableEnfocada[0] = true
                }
            } else if (editables.size < MAX_IAB_STRINGS) {
                node.text?.toString()?.let { if (it.isNotBlank()) editables.add(it) }
            }
        } else if (urlsTop.size < MAX_IAB_STRINGS) {
            val txt = node.text?.toString()
            if (!txt.isNullOrBlank() && txt.length in 4..300 && EmbeddedBrowserDetector.pareceUrl(txt)) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.top >= pantallaTop && r.bottom <= topLimitY) {
                    urlsTop.add(txt)
                }
            }
        }

        var hayWebView = false
        for (i in 0 until node.childCount) {
            val hijo = node.getChild(i) ?: continue
            try {
                if (walkIab(
                        node = hijo,
                        depth = depth + 1,
                        ids = ids,
                        editables = editables,
                        descripciones = descripciones,
                        urlsBarra = urlsBarra,
                        urlsTop = urlsTop,
                        barraEditableEnfocada = barraEditableEnfocada,
                        titulosBarra = titulosBarra,
                        webViewTextosCortos = webViewTextosCortos,
                        framelessBudget = framelessBudget,
                        areaPantalla = areaPantalla,
                        pantallaTop = pantallaTop,
                        topLimitY = topLimitY,
                        mayorWebView = mayorWebView
                    )
                ) {
                    hayWebView = true
                }
            } finally {
                hijo.recycle()
            }
        }
        return hayWebView
    }

    private fun collectWebViewFramelessTexts(
        node: AccessibilityNodeInfo,
        depth: Int,
        out: ArrayList<String>,
        remainingNodes: IntArray
    ) {
        if (depth > MAX_WEBVIEW_FRAMELESS_DEPTH || remainingNodes[0] <= 0 || out.size >= MAX_WEBVIEW_FRAMELESS_TEXTS) {
            return
        }
        remainingNodes[0]--
        if (node.isVisibleToUser) {
            node.text?.toString()?.trim()?.let { txt ->
                if (txt.length in 2..MAX_WEBVIEW_FRAMELESS_TEXT_LEN && !out.contains(txt)) {
                    out.add(txt)
                }
            }
            if (out.size < MAX_WEBVIEW_FRAMELESS_TEXTS) {
                node.contentDescription?.toString()?.trim()?.let { desc ->
                    if (desc.length in 2..MAX_WEBVIEW_FRAMELESS_TEXT_LEN && !out.contains(desc)) {
                        out.add(desc)
                    }
                }
            }
        }
        if (out.size >= MAX_WEBVIEW_FRAMELESS_TEXTS || remainingNodes[0] <= 0) return
        for (i in 0 until node.childCount) {
            if (out.size >= MAX_WEBVIEW_FRAMELESS_TEXTS || remainingNodes[0] <= 0) break
            val child = node.getChild(i) ?: continue
            try {
                collectWebViewFramelessTexts(child, depth + 1, out, remainingNodes)
            } finally {
                child.recycle()
            }
        }
    }

    /** Class of the activity on screen, if it can be known. Empty string if not. */
    private fun currentActivityClass(root: AccessibilityNodeInfo): String =
        try {
            // The window's `root.className` is usually the activity or root layout class. It is not
            // always there, so the detector never depends ONLY on it: exclusions also have their own
            // signal (the captive portal flag and the package name).
            root.className?.toString() ?: ""
        } catch (e: Exception) {
            ""
        }

    private val webViewRetryRunnables = mutableListOf<Runnable>()
    private var lastRetryArmPkg: String? = null
    private var lastWvScanPkg: String? = null
    private var lastWvScanAt = 0L

    private fun checkAndBlockWebViewInTree(packageName: String, eventType: Int) {
        val now = SystemClock.elapsedRealtime()
        val windowChanged = eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        val pkgChanged = lastWvScanPkg != packageName
        if (!windowChanged && !pkgChanged && now - lastWvScanAt < WEBVIEW_CONTENT_SCAN_MIN_MS) {
            return
        }
        lastWvScanPkg = packageName
        lastWvScanAt = now

        val targetPkgs = setOf(packageName) + WEBVIEW_PROVIDER_PACKAGES
        // Immediate check on the current window or in split screen.
        val match = findWindowRootForPackages(targetPkgs)
        if (match != null) {
            val root = match.first
            val isFocused = match.second
            val found = try {
                isWindowFromPackage(root, packageName) && containsWebView(root)
            } finally {
                root.recycle()
            }
            if (VERBOSE) Log.d(TAG, "Immediate check pkg=$packageName webViewFound=$found")
            if (found) {
                triggerBlock(packageName, isFocused = isFocused)
                return
            }
        }

        // The retry ladder exists to catch WebViews that load late. It is armed only on window or
        // package change, not on CONTENT_CHANGED bursts.
        val retryPkgChanged = lastRetryArmPkg != packageName
        if (!windowChanged && !retryPkgChanged) return

        lastRetryArmPkg = packageName

        // Cancel accumulated previous retries so redundant scans do not overload the CPU
        webViewRetryRunnables.forEach { mainHandler.removeCallbacks(it) }
        webViewRetryRunnables.clear()

        listOf(250L, 800L, 1800L).forEach { delay ->
            val retryRunnable = object : Runnable {
                override fun run() {
                    // Main thread: an exception here used to kill the process while the service was bound.
                    org.nivut.app.util.Safe.guard("a11y.webViewRetry") {
                        webViewRetryRunnables.remove(this)
                        if (webViewBlockInProgress) return
                        val retryMatch = findWindowRootForPackages(targetPkgs) ?: return
                        val current = retryMatch.first
                        val isFocused = retryMatch.second
                        val found = try {
                            val currentPkg = current.packageName?.toString() ?: ""
                            val relevantPkg = currentPkg == packageName ||
                                (WEBVIEW_PROVIDER_PACKAGES.contains(currentPkg) && getOriginApp() == packageName)
                            relevantPkg && containsWebView(current)
                        } finally {
                            current.recycle()
                        }
                        if (found) {
                            Log.w(TAG, "🚫 WebView detected with a delay of ${delay}ms for $packageName")
                            triggerBlock(packageName, isFocused = isFocused)
                        }
                    }
                }
            }
            webViewRetryRunnables.add(retryRunnable)
            mainHandler.postDelayed(retryRunnable, delay)
        }
    }

    private fun isWindowFromPackage(root: AccessibilityNodeInfo, packageName: String): Boolean {
        val windowPkg = root.packageName?.toString() ?: return false
        return windowPkg == packageName || WEBVIEW_PROVIDER_PACKAGES.contains(windowPkg)
    }

    private fun triggerBlock(
        packageName: String,
        motivo: String = "a WebView was detected in the app",
        triggerPkg: String? = null,
        isFocused: Boolean = true,
        activityClass: String? = null,
        allowHomeStuckAntiLoop: Boolean = false,
        forceImmediateHome: Boolean = false
    ) {
        if (webViewBlockInProgress) return
        webViewBlockInProgress = true

        Log.w(TAG, "🛑 triggerBlock for $packageName — $motivo")
        Layer3Audit.anotar(applicationContext, "webview", packageName, null, motivo, true)
        mainHandler.post {
            org.nivut.app.util.Safe.guard("a11y.webViewToast") {
                Toast.makeText(
                    applicationContext,
                    getString(org.nivut.app.R.string.toast_webview_blocked),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        if (!isFocused || forceImmediateHome) {
            val razonHome = if (forceImmediateHome) "persistent browser" else "unfocused window"
            Log.w(TAG, "🏠 WebView ($razonHome: $packageName), forzando HOME directo")
            performGlobalAction(GLOBAL_ACTION_HOME)
            webViewBlockInProgress = false
            return
        }
        performGlobalAction(GLOBAL_ACTION_BACK)

        mainHandler.postDelayed({
            try {
                org.nivut.app.util.Safe.guard("a11y.webViewPostBack") {
                    val candidatePkgs = buildSet {
                        add(packageName)
                        if (triggerPkg != null) add(triggerPkg)
                        addAll(WEBVIEW_PROVIDER_PACKAGES)
                        addAll(KNOWN_BROWSER_PACKAGES)
                        addAll(browserPackages())
                    }
                    val postMatch = findWindowRootForPackages(candidatePkgs)
                    if (postMatch != null) {
                        val current = postMatch.first
                        val postFocused = postMatch.second
                        val currentPkg: String
                        val hasWebView: Boolean
                        try {
                            currentPkg = current.packageName?.toString() ?: ""
                            hasWebView = containsWebView(current)
                        } finally {
                            current.recycle()
                        }
                        val originMatches = getOriginApp() == packageName
                        val isBrowser = isBrowserPackage(currentPkg)
                        val stillThere = currentPkg == packageName ||
                            (triggerPkg != null && currentPkg == triggerPkg) ||
                            ((WEBVIEW_PROVIDER_PACKAGES.contains(currentPkg) || isBrowser) && originMatches)

                        if (VERBOSE) {
                            Log.d(TAG, "PostBack check: currentPkg=$currentPkg stillThere=$stillThere hasWebView=$hasWebView focused=$postFocused")
                        }

                        if (stillThere && (!postFocused || hasWebView || (isBrowser && originMatches) || currentPkg == triggerPkg)) {
                            Log.w(TAG, "🏠 WebView persiste, forzando HOME")
                            performGlobalAction(GLOBAL_ACTION_HOME)
                            if (allowHomeStuckAntiLoop && activityClass != null) {
                                mainHandler.postDelayed({
                                    org.nivut.app.util.Safe.guard("a11y.iabHomeStuckCheck") {
                                        val checkPkg = triggerPkg ?: packageName
                                        val stillStuck = findWindowRootForPackages(setOf(checkPkg))
                                        if (stillStuck != null) {
                                            val stuckFocused = stillStuck.second
                                            val stuckPkg = stillStuck.first.packageName?.toString() ?: ""
                                            stillStuck.first.recycle()
                                            if (stuckFocused && stuckPkg == checkPkg && !isSystemOrInputPackage(stuckPkg)) {
                                                EmbeddedBrowserDetector.markHomeFallbackStuck(
                                                    packageName,
                                                    activityClass,
                                                    SystemClock.elapsedRealtime()
                                                )
                                            }
                                        }
                                    }
                                }, 900L)
                            }
                        }
                    }
                }
            } finally {
                webViewBlockInProgress = false
            }
        }, 700)
    }

    private fun containsWebView(node: AccessibilityNodeInfo): Boolean {
        nodeBudget = MAX_NODES_PER_SCAN
        return containsWebViewInternal(node, depth = 0)
    }

    private fun containsWebViewInternal(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (depth > 30) return false
        if (nodeBudget-- <= 0) return false

        val className = node.className?.toString()
        val nodePkg   = node.packageName?.toString()

        val isWebView =
            EmbeddedBrowserDetector.isWebViewClassName(className) ||
            "com.google.android.webview".equals(nodePkg, ignoreCase = true) ||
            "com.android.webview".equals(nodePkg, ignoreCase = true) ||
            "com.android.chrome".equals(nodePkg, ignoreCase = true)

        if (isWebView) {
            if (VERBOSE) Log.i(TAG, "  🔍 WebView encontrado: class=$className pkg=$nodePkg depth=$depth")
            return true
        }

        val childCount = node.childCount
        for (i in 0 until childCount) {
            val child = node.getChild(i) ?: continue
            val found = try {
                containsWebViewInternal(child, depth + 1)
            } finally {
                child.recycle()
            }
            if (found) return true
        }
        return false
    }

    // ──────────────────────────────────────────────
    // Anti-evasion in Settings
    //
    // The tree used to be walked TWICE in full: once looking for "nivut" and once for the 17
    // dangerous actions. Now it is a single walk that collects both signals and stops as soon
    // as it has both.
    // ──────────────────────────────────────────────
    private val dangerousSettingsActions = listOf(
        "desactivar", "turn off", "disable",
        "forzar detencion", "force stop", "deshabilitar",
        "quitar administrador", "quitar admin", "desinstalar", "uninstall",
        "הסר", "אלץ עצירה", "עצירה כפויה", "השבת", "ביטול", "הסרת התקנה",
        // The last Yiddish word used to have a stray Latin "n" at the end instead of the Hebrew final
        // nun: since matching is by substring on real screen text, that entry could never match.
        "אפשטעלן", "דעאקטיקירן", "אומאינסטאלירן"
    )

    private val nivutSettingsMarkers = listOf("nivut", "ניווט", "מיקוד", NIVUT_PKG)

    private class SettingsScanResult {
        var inNivut = false
        var dangerous = false
        val done: Boolean get() = inNivut && dangerous
    }

    // ──────────────────────────────────────────────
    // Bounce of the Accessibility menu in Settings (switch: acc_protect_bounce_settings)
    //
    // This does NOT prevent disabling Accessibility: it is the first barrier, not the last.
    // Someone who reboots the device and rushes to Settings has a window in which this service
    // is not up yet and cannot bounce anything. That is why it comes with the other three
    // protections (insistent notice, app suspension and protected boot), which cover that
    // window. What it does achieve: the ordinary user never reaches the switch screen, and
    // getting there is annoying on purpose.
    //
    // With an administrator session open (PIN entered less than 5 minutes ago) it does not
    // bounce: otherwise the administrator could not turn the service off on purpose.
    //
    // Detection does NOT READ OUR OWN WORDS. Three language-independent signals, cheapest first:
    //
    //   1. EXACT COMPONENT. The system is asked which activity handles
    //      `Settings.ACTION_ACCESSIBILITY_SETTINGS`. It returns the real class name of THIS
    //      device (AOSP, Samsung, Xiaomi, whatever) and does not change with the language.
    //      Comparing `ev.className` against it is exact and free.
    //
    //   2. LOCALIZED TITLE ASKED TO THE SETTINGS APP ITSELF. Its resources are read
    //      (`getResourcesForApplication` + `getIdentifier("accessibility_settings")`) to get
    //      the EXACT title in whatever language the device has now. Instead of translating
    //      ourselves, we ask Settings how it says it. It is compared ONLY against the window
    //      title, never against the tree.
    //
    //   3. OUR OWN LABEL + A SWITCH. The screen where the service is really turned off shows
    //      our app name next to a `Switch`. Our name is not translated by Settings, so that
    //      combination identifies the screen in any language without depending on Settings.
    //
    // A tree-wide search for the word "Accessibility" is NOT used: the main Settings screen has
    // "Accessibility" as one more menu row, like the search screen and several sub-screens, and
    // it bounced the user from almost any Settings screen. The first real defense against a
    // language change is the "Block language change" switch (`DISALLOW_CONFIG_LOCALE`); this is
    // the second.

    private var accBounceInProgress = false
    private var accBounceBackoffUntil = 0L
    private var pendingAccPkg: String? = null
    private val accTempRect = Rect()

    /** Navigation context inside Accessibility in Settings (allows the main menu and other apps). */
    private var inAccessibilityContext = false
    private var lastSettingsClass = ""
    private var lastSettingsWindowTitleFolded = ""

    private val accBounceDeferredRunnable = Runnable {
        org.nivut.app.util.Safe.guard("a11y.accBounceDeferred") {
            val f = flags()
            if (f.suspended || !f.accSettingsBounce || accBounceInProgress) return@guard
            if (org.nivut.app.security.SessionManager.isActive()) return@guard
            val pkg = pendingAccPkg ?: SETTINGS_PKG
            val match = findWindowRootForPackages(setOf(pkg, SETTINGS_PKG)) ?: return@guard
            val root = match.first
            val isFocused = match.second
            val cls = lastSettingsClass
            val titleFolded = lastSettingsWindowTitleFolded
            val action = try {
                val snap = buildAccessibilityBounceSnapshot(root, cls, titleFolded)
                AccessibilityBouncePolicy.classify(snap)
            } finally {
                root.recycle()
            }
            handleAccessibilityBounceAction(action, pkg, cls, isFocused)
        }
    }

    /** Cache of the signals that depend on the device and the current language. */
    private var accSettingsClasses: Set<String> = emptySet()
    private var accSettingsTitles: Set<String> = emptySet()
    private var accOwnLabelFolded: String = ""
    private var accOwnDescriptionPrefixFolded: String = ""
    private var accSignalsAt = 0L

    /** How often the component and localized title are resolved again. */
    private val ACC_SIGNALS_TTL_MS = 10 * 60 * 1000L
    private val ACC_WHITESPACE_REGEX = Regex("\\s+")

    private fun isSettingsPackage(pkg: String): Boolean =
        pkg == SETTINGS_PKG || pkg.endsWith(".settings")

    private fun normalizeSpaces(raw: String): String =
        foldAccents(raw).trim().replace(ACC_WHITESPACE_REGEX, " ")

    private fun matchesOwnLabelFolded(folded: String): Boolean {
        if (folded.isEmpty()) return false
        if (accOwnLabelFolded.isNotEmpty() && containsWholeWord(folded, accOwnLabelFolded)) return true
        return containsWholeWord(folded, "nivut") || containsWholeWord(folded, "ניווט") || containsWholeWord(folded, "מיקוד")
    }

    /**
     * Resolves, and caches, the class name of the Accessibility screen and its title in the
     * device's current language, plus our own `accessibility_description` (exclusive to Nivut's
     * screen inside Accessibility).
     */
    private fun refreshAccessibilitySignals(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && accSignalsAt != 0L && now - accSignalsAt < ACC_SIGNALS_TTL_MS) return
        accSignalsAt = now

        val classes = HashSet<String>(4)
        val titles = HashSet<String>(4)

        // 1. Which activity handles "open accessibility settings"?
        try {
            val intent = Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                packageManager.resolveActivity(intent, 0)
            }
            info?.activityInfo?.let { ai ->
                classes.add(ai.name)
                ai.targetActivity?.let { classes.add(it) }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not resolve the Accessibility activity: ${e.message}")
        }

        // 2. The title, in the current language, asked to the Settings app (to detect the main
        //    Accessibility menu and tell it apart without bouncing it).
        for (pkg in listOf(SETTINGS_PKG, "com.samsung.android.settings")) {
            try {
                val res = packageManager.getResourcesForApplication(pkg)
                for (name in listOf("accessibility_settings", "accessibility_settings_title")) {
                    val id = res.getIdentifier(name, "string", pkg)
                    if (id != 0) {
                        val value = res.getString(id)
                        if (!value.isNullOrBlank()) titles.add(normalizeSpaces(value))
                    }
                }
            } catch (e: Exception) {
                // Normal: that package may not exist on this device.
            }
        }

        // 3. Our own label and our exclusive Accessibility service description.
        accOwnLabelFolded = try {
            val label = packageManager.getApplicationLabel(applicationInfo)?.toString() ?: ""
            normalizeSpaces(label)
        } catch (e: Exception) {
            "nivut"
        }

        accOwnDescriptionPrefixFolded = try {
            val full = normalizeSpaces(getString(org.nivut.app.R.string.accessibility_description))
            if (full.length > 48) full.substring(0, 48).trim() else full
        } catch (e: Exception) {
            ""
        }

        accSettingsClasses = classes
        accSettingsTitles = titles
        if (VERBOSE) {
            Log.d(TAG, "A11y signals: classes=$classes titles=$titles label=$accOwnLabelFolded")
        }
    }

    /**
     * The user changed the language (or the font size, or rotated). What matters here is the
     * language: the cached titles stayed in the previous language.
     */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshAccessibilitySignals(force = true)
    }

    /**
     * Selective bounce: lets the user browse the general Accessibility menu and its other options
     * (TalkBack, magnifier, font size, etc.), and bounces ONLY when entering Nivut's own entry
     * inside Accessibility or its stop dialog.
     */
    private fun handleAccessibilitySettingsBounce(ev: AccessibilityEvent, eventType: Int): Boolean {
        val isWindowChange = eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        val isContentChange = eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        if (!isWindowChange && !isContentChange) return false

        val pkg = ev.packageName?.toString() ?: SETTINGS_PKG
        if (isWindowChange) {
            val evTitle = ev.text?.firstOrNull()?.toString()
            lastSettingsWindowTitleFolded = if (!evTitle.isNullOrBlank()) normalizeSpaces(evTitle) else ""
            lastSettingsClass = ev.className?.toString() ?: ""
        } else {
            // On CONTENT_CHANGED we only inspect if we are navigating Accessibility or the recent title
            // names Nivut: zero cost in the rest of Settings.
            if (!AccessibilityBouncePolicy.shouldScanOnContentChanged(
                    inAccessibilityContext,
                    matchesOwnLabelFolded(lastSettingsWindowTitleFolded)
                )
            ) {
                return false
            }
        }

        if (org.nivut.app.security.SessionManager.isActive()) return false

        val now = SystemClock.elapsedRealtime()
        if (now < accBounceBackoffUntil) {
            if (isWindowChange) {
                pendingAccPkg = pkg
                mainHandler.removeCallbacks(accBounceDeferredRunnable)
                mainHandler.postDelayed(accBounceDeferredRunnable, (accBounceBackoffUntil - now).coerceAtLeast(50L))
            }
            return false
        }
        if (accBounceInProgress) return false

        refreshAccessibilitySignals()

        val cls = if (isWindowChange) lastSettingsClass else lastSettingsClass.ifEmpty { ev.className?.toString() ?: "" }
        // Fast path without touching the node tree for screens outside Accessibility.
        if (isWindowChange &&
            AccessibilityBouncePolicy.isExplicitlyNonAccessibilityClass(cls) &&
            !matchesOwnLabelFolded(lastSettingsWindowTitleFolded)
        ) {
            inAccessibilityContext = false
            return false
        }

        val match = findWindowRootForPackages(setOf(pkg, SETTINGS_PKG)) ?: run {
            if (isWindowChange &&
                AccessibilityBouncePolicy.isMainAccessibilityMenu(
                    AccessibilityBouncePolicy.ScreenSnapshot(
                        className = cls,
                        windowTitleFolded = lastSettingsWindowTitleFolded,
                        inAccessibilityContext = inAccessibilityContext,
                        knownAccMenuClasses = accSettingsClasses,
                        knownAccMenuTitles = accSettingsTitles,
                        hasOwnDescription = false,
                        hasOwnLabelInHeader = matchesOwnLabelFolded(lastSettingsWindowTitleFolded),
                        hasOwnLabelInBody = false,
                        hasSwitch = false,
                        hasAccessibilityViewHints = false,
                        hasExcludedSettingsHints = false,
                        isDialog = cls.contains("Dialog", ignoreCase = true)
                    )
                )
            ) {
                inAccessibilityContext = true
            }
            return false
        }
        val root = match.first
        val isFocused = match.second

        val action = try {
            val snapshot = buildAccessibilityBounceSnapshot(root, cls, lastSettingsWindowTitleFolded)
            AccessibilityBouncePolicy.classify(snapshot)
        } finally {
            root.recycle()
        }

        return handleAccessibilityBounceAction(action, pkg, cls, isFocused)
    }

    private fun handleAccessibilityBounceAction(
        action: AccessibilityBouncePolicy.Action,
        pkg: String,
        cls: String,
        isFocused: Boolean
    ): Boolean {
        when (action) {
            AccessibilityBouncePolicy.Action.ENTER_ACCESSIBILITY_CONTEXT -> {
                inAccessibilityContext = true
                return false
            }
            AccessibilityBouncePolicy.Action.LEAVE_ACCESSIBILITY_CONTEXT -> {
                inAccessibilityContext = false
                return false
            }
            AccessibilityBouncePolicy.Action.IGNORE -> {
                return false
            }
            AccessibilityBouncePolicy.Action.BOUNCE -> {
                inAccessibilityContext = true
                accBounceInProgress = true
                mainHandler.removeCallbacks(accBounceDeferredRunnable)
                Log.w(TAG, "🚫 Nivut screen in Accessibility ($cls): bouncing the user.")
                Layer3Audit.anotar(
                    applicationContext, "menu-accesibilidad", SETTINGS_PKG,
                    cls.ifBlank { null }, "Nivut screen in Accessibility", true
                )
                if (!isFocused) {
                    Log.w(TAG, "🏠 Accessibility in an unfocused window: forcing HOME directly.")
                    performGlobalAction(GLOBAL_ACTION_HOME)
                    accBounceBackoffUntil = SystemClock.elapsedRealtime() + ACC_BOUNCE_BACKOFF_MS
                    accBounceInProgress = false
                    return true
                }
                performGlobalAction(GLOBAL_ACTION_BACK)

                mainHandler.postDelayed({
                    try {
                        org.nivut.app.util.Safe.guard("a11y.accBounceVerify") {
                            var stillThere = false
                            val postMatch = findWindowRootForPackages(setOf(pkg, SETTINGS_PKG))
                            if (postMatch != null) {
                                val current = postMatch.first
                                try {
                                    val curPkg = current.packageName?.toString() ?: ""
                                    if (isSettingsPackage(curPkg)) {
                                        val currentSnap = buildAccessibilityBounceSnapshot(
                                            current,
                                            lastSettingsClass,
                                            lastSettingsWindowTitleFolded
                                        )
                                        stillThere = AccessibilityBouncePolicy.classify(currentSnap) ==
                                            AccessibilityBouncePolicy.Action.BOUNCE
                                    }
                                } finally {
                                    current.recycle()
                                }
                            }
                            if (stillThere) {
                                Log.w(TAG, "🏠 The Nivut screen in Accessibility persists: forcing HOME.")
                                performGlobalAction(GLOBAL_ACTION_HOME)
                                accBounceBackoffUntil = SystemClock.elapsedRealtime() + ACC_BOUNCE_BACKOFF_MS
                            }
                        }
                    } finally {
                        accBounceInProgress = false
                    }
                }, 600)

                return true
            }
        }
    }

    private class BounceTreeScan {
        var hasOwnDescription = false
        var hasOwnLabelInHeader = false
        var hasOwnLabelInBody = false
        var hasSwitch = false
        var hasAccessibilityViewHints = false
        var hasExcludedSettingsHints = false
        var hasDialogStructure = false
        var hasInlineOwnSwitchRow = false
    }

    private val FLAG_ROW_LABEL = 1
    private val FLAG_ROW_SWITCH = 2

    private fun buildAccessibilityBounceSnapshot(
        root: AccessibilityNodeInfo,
        cls: String,
        windowTitleFolded: String
    ): AccessibilityBouncePolicy.ScreenSnapshot {
        val scan = BounceTreeScan()
        if (matchesOwnLabelFolded(windowTitleFolded)) {
            scan.hasOwnLabelInHeader = true
        }
        root.getBoundsInScreen(accTempRect)
        val screenHeight = if (accTempRect.height() > 0) accTempRect.height() else resources.displayMetrics.heightPixels
        nodeBudget = 600
        scanBounceTree(root, 0, inHeader = false, parentIsList = false, screenHeight = screenHeight, out = scan)

        return AccessibilityBouncePolicy.ScreenSnapshot(
            className = cls,
            windowTitleFolded = windowTitleFolded,
            inAccessibilityContext = inAccessibilityContext,
            knownAccMenuClasses = accSettingsClasses,
            knownAccMenuTitles = accSettingsTitles,
            hasOwnDescription = scan.hasOwnDescription,
            hasOwnLabelInHeader = scan.hasOwnLabelInHeader,
            hasOwnLabelInBody = scan.hasOwnLabelInBody,
            hasSwitch = scan.hasSwitch,
            hasAccessibilityViewHints = scan.hasAccessibilityViewHints,
            hasExcludedSettingsHints = scan.hasExcludedSettingsHints,
            isDialog = cls.contains("Dialog", ignoreCase = true),
            hasDialogStructure = scan.hasDialogStructure,
            hasInlineOwnSwitchRow = scan.hasInlineOwnSwitchRow
        )
    }

    private fun scanBounceTree(
        node: AccessibilityNodeInfo,
        depth: Int,
        inHeader: Boolean,
        parentIsList: Boolean,
        screenHeight: Int,
        out: BounceTreeScan
    ): Int {
        if (depth > 14 || nodeBudget-- <= 0) return 0

        val viewIdLower = node.viewIdResourceName?.lowercase()
        var currentInHeader = inHeader
        var selfHasSwitch = false
        var selfHasOwnLabel = false
        if (viewIdLower != null) {
            if (!out.hasExcludedSettingsHints &&
                AccessibilityBouncePolicy.EXCLUDED_VIEW_ID_HINTS.any { viewIdLower.contains(it) }
            ) {
                out.hasExcludedSettingsHints = true
            }
            if (!out.hasAccessibilityViewHints &&
                AccessibilityBouncePolicy.ACCESSIBILITY_VIEW_ID_HINTS.any { viewIdLower.contains(it) }
            ) {
                out.hasAccessibilityViewHints = true
            }
            if (!out.hasDialogStructure &&
                AccessibilityBouncePolicy.DIALOG_VIEW_ID_HINTS.any { viewIdLower.contains(it) }
            ) {
                out.hasDialogStructure = true
            }
            if (!currentInHeader &&
                AccessibilityBouncePolicy.HEADER_VIEW_ID_HINTS.any { viewIdLower.contains(it) }
            ) {
                currentInHeader = true
            }
            if (viewIdLower.contains("switch_bar") ||
                viewIdLower.contains("main_switch_bar") ||
                viewIdLower.contains("switchwidget") ||
                viewIdLower.contains("switch_widget")
            ) {
                out.hasSwitch = true
                selfHasSwitch = true
            }
        }

        val cn = node.className?.toString() ?: ""
        if (cn.endsWith("Switch") || cn.endsWith("ToggleButton") ||
            cn.endsWith("SwitchCompat") || cn.endsWith("MaterialSwitch") ||
            (node.isCheckable && (cn.contains("Switch", ignoreCase = true) ||
                cn.contains("Toggle", ignoreCase = true) ||
                cn.contains("Check", ignoreCase = true)))
        ) {
            out.hasSwitch = true
            selfHasSwitch = true
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && !out.hasOwnLabelInHeader) {
            val pane = node.paneTitle
            if (pane != null && pane.isNotEmpty() && matchesOwnLabelFolded(normalizeSpaces(pane.toString()))) {
                out.hasOwnLabelInHeader = true
                out.hasOwnLabelInBody = true
                selfHasOwnLabel = true
            }
        }

        val text = node.text
        if (text != null && text.isNotEmpty()) {
            val folded = normalizeSpaces(text.toString())
            if (!out.hasOwnDescription &&
                accOwnDescriptionPrefixFolded.length >= 20 &&
                folded.contains(accOwnDescriptionPrefixFolded)
            ) {
                out.hasOwnDescription = true
            }
            if (matchesOwnLabelFolded(folded)) {
                out.hasOwnLabelInBody = true
                selfHasOwnLabel = true
                if (currentInHeader) out.hasOwnLabelInHeader = true
            }
        }

        val desc = node.contentDescription
        if (desc != null && desc.isNotEmpty()) {
            val foldedDesc = normalizeSpaces(desc.toString())
            if (!out.hasOwnDescription &&
                accOwnDescriptionPrefixFolded.length >= 20 &&
                foldedDesc.contains(accOwnDescriptionPrefixFolded)
            ) {
                out.hasOwnDescription = true
            }
            if (matchesOwnLabelFolded(foldedDesc)) {
                out.hasOwnLabelInBody = true
                selfHasOwnLabel = true
                if (currentInHeader) out.hasOwnLabelInHeader = true
            }
        }

        // Early stop only on the maximum unequivocal signal (`hasOwnDescription`), since
        // `hasOwnDescription` takes priority over `hasExcludedSettingsHints`.
        if (out.hasOwnDescription) return 0

        val isListOrPage = depth <= 1 ||
            node.isScrollable ||
            cn.endsWith("RecyclerView") ||
            cn.endsWith("ListView") ||
            cn.endsWith("ScrollView") ||
            cn.endsWith("NestedScrollView") ||
            cn.endsWith("GridView") ||
            cn.endsWith("ViewPager") ||
            cn.endsWith("ViewPager2")

        val childParentIsList = cn.endsWith("RecyclerView") ||
            cn.endsWith("ListView") ||
            cn.endsWith("GridView") ||
            (node.isScrollable && !cn.endsWith("ScrollView") && !cn.endsWith("NestedScrollView")) ||
            viewIdLower == "android:id/list"

        var subtreeBits = (if (selfHasOwnLabel) FLAG_ROW_LABEL else 0) or
            (if (selfHasSwitch) FLAG_ROW_SWITCH else 0)

        val childCount = node.childCount
        for (i in 0 until childCount) {
            if (nodeBudget <= 0 || out.hasOwnDescription) break
            val child = node.getChild(i) ?: continue
            val childBits = try {
                scanBounceTree(child, depth + 1, currentInHeader, childParentIsList, screenHeight, out)
            } finally {
                child.recycle()
            }
            if (!isListOrPage) {
                subtreeBits = subtreeBits or childBits
            }
        }

        if (!out.hasInlineOwnSwitchRow &&
            !isListOrPage &&
            !currentInHeader &&
            (subtreeBits and (FLAG_ROW_LABEL or FLAG_ROW_SWITCH)) == (FLAG_ROW_LABEL or FLAG_ROW_SWITCH)
        ) {
            val looksLikeRowContainer = parentIsList || node.isClickable ||
                (viewIdLower != null && (viewIdLower.contains("preference") ||
                    viewIdLower.contains("row") || viewIdLower.contains("item")))
            if (looksLikeRowContainer) {
                val rowHeightOk = if (screenHeight <= 0) true else {
                    node.getBoundsInScreen(accTempRect)
                    accTempRect.isEmpty || accTempRect.height() <= (screenHeight * 0.28f).toInt()
                }
                if (rowHeightOk) {
                    out.hasInlineOwnSwitchRow = true
                }
            }
        }

        return if (isListOrPage) 0 else subtreeBits
    }

    /**
     * Detection of Open Source Licenses and Legal Terms screens. Prevents the user from opening
     * license lists with web hyperlinks.
     */
    private var legalBounceBackoffUntil = 0L
    private val LEGAL_BOUNCE_BACKOFF_MS = 3_000L
    private var lastLegalEventPkg: String? = null
    private var lastLegalEventCls: String? = null
    private var pendingLegalPkg: String? = null
    private var pendingLegalCls: String = ""
    private val legalDeferredRunnable = Runnable {
        org.nivut.app.util.Safe.guard("a11y.legalDeferred") {
            val f = flags()
            if (f.suspended || org.nivut.app.security.SessionManager.isActive()) return@guard
            val pkg = pendingLegalPkg ?: return@guard
            val cls = pendingLegalCls
            val match = findWindowRootForPackages(setOf(pkg)) ?: return@guard
            val activePkg = try {
                match.first.packageName?.toString() ?: ""
            } finally {
                match.first.recycle()
            }
            val effectiveCls = if (activePkg == lastLegalEventPkg && !lastLegalEventCls.isNullOrBlank()) {
                lastLegalEventCls!!
            } else {
                cls
            }
            if (activePkg == pkg && isLegalOrLicenseScreen(activePkg, effectiveCls)) {
                performLegalLicenseBounce(activePkg, effectiveCls)
            }
        }
    }

    private fun scheduleDeferredLegalRecheck(packageName: String, cls: String, delayMs: Long) {
        pendingLegalPkg = packageName
        pendingLegalCls = cls
        mainHandler.removeCallbacks(legalDeferredRunnable)
        mainHandler.postDelayed(legalDeferredRunnable, delayMs.coerceAtLeast(50L))
    }

    private fun performLegalLicenseBounce(packageName: String, cls: String): Boolean {
        val match = findWindowRootForPackages(setOf(packageName))
        val isFocused = if (match != null) {
            match.first.recycle()
            match.second
        } else {
            true
        }
        legalBounceBackoffUntil = SystemClock.elapsedRealtime() + LEGAL_BOUNCE_BACKOFF_MS
        mainHandler.removeCallbacks(legalDeferredRunnable)
        Log.w(TAG, "🚫 Pantalla legal/licencias detectada: rebotando al usuario ($packageName / $cls).")
        Layer3Audit.anotar(
            applicationContext, "legales", packageName, cls.ifBlank { null },
            "licenses or legal terms screen", true
        )
        performGlobalAction(if (isFocused) GLOBAL_ACTION_BACK else GLOBAL_ACTION_HOME)
        return true
    }

    private fun isLegalOrLicenseScreen(packageName: String, cls: String): Boolean {
        if (packageName == PKG_HTML_VIEWER) return true
        return isLegalOrLicenseScreen(cls)
    }

    private fun isLegalOrLicenseScreen(cls: String): Boolean {
        if (cls.isEmpty()) return false
        val lower = cls.lowercase()
        return lower.contains("license") ||
               lower.contains("legalsettings") ||
               lower.contains("opensource") ||
               lower.contains("copyright")
    }

    // ──────────────────────────────────────────────
    // Google account settings (switch: block_google_account_web)
    //
    // Finding: Settings → Google → Manage your account → Data and privacy → YouTube history shows
    // watched videos with thumbnails INSIDE Settings. The full reasoning and limits are in
    // `mdm/GoogleAccountWebPolicy.kt`.
    //
    // This is the layer 3 half: it bounces before the screen is seen. The half that really closes
    // it is layer 2 (the domains), because it depends neither on the language, nor on the
    // manufacturer, nor on this service being on.
    //
    // Detection by window CLASS NAME and nothing else. Not a single on-screen text: changing the
    // device language does not evade this. Rule: if there is a structural signal, use it before a
    // word.
    // ──────────────────────────────────────────────

    private var gAccBounceInProgress = false
    private var gAccBounceBackoffUntil = 0L
    private val gAccBounceBackoffMs = 4_000L
    private var lastGAccWindowPkg: String? = null
    private var lastGAccWindowCls: String? = null
    private var pendingGAccPkg: String? = null
    private var pendingGAccCls: String? = null
    private val gAccDeferredRunnable = Runnable {
        org.nivut.app.util.Safe.guard("a11y.gAccDeferred") {
            val f = flags()
            if (f.suspended || !f.googleAccountWeb || gAccBounceInProgress) return@guard
            if (org.nivut.app.security.SessionManager.isActive()) return@guard
            val pkg = pendingGAccPkg ?: return@guard
            val match = findWindowRootForPackages(setOf(pkg, GoogleAccountWebPolicy.PKG_GMS)) ?: return@guard
            val activePkg = try {
                match.first.packageName?.toString() ?: ""
            } finally {
                match.first.recycle()
            }
            val activeCls = if (activePkg == lastGAccWindowPkg && !lastGAccWindowCls.isNullOrBlank()) {
                lastGAccWindowCls
            } else {
                pendingGAccCls
            }
            if (GoogleAccountWebPolicy.isCandidatePackage(activePkg) &&
                GoogleAccountWebPolicy.isAccountWebClass(activeCls, f.googleAccountStrict)
            ) {
                triggerGoogleAccountWebBounce(activePkg, activeCls, f.googleAccountStrict, match.second)
            }
        }
    }

    /** Play services classes already recorded, to avoid rewriting the preference. */
    private val gAccSeenClasses = HashSet<String>(16)
    private val gAccMaxSeen = 12

    /** Returns true if it bounced (so the event is already handled). */
    private fun handleGoogleAccountWebBounce(
        ev: AccessibilityEvent,
        packageName: String,
        strict: Boolean
    ): Boolean {
        val cls = ev.className?.toString()
        if (!GoogleAccountWebPolicy.isAccountWebClass(cls, strict)) {
            recordUnknownGoogleClass(packageName, cls)
            return false
        }

        // An administrator with an open session enters on purpose (same criterion as the
        // Accessibility menu bounce): otherwise they could not even review the account of the device
        // they manage.
        if (org.nivut.app.security.SessionManager.isActive()) return false

        val now = SystemClock.elapsedRealtime()
        if (now < gAccBounceBackoffUntil) {
            pendingGAccPkg = packageName
            pendingGAccCls = cls
            mainHandler.removeCallbacks(gAccDeferredRunnable)
            mainHandler.postDelayed(gAccDeferredRunnable, (gAccBounceBackoffUntil - now).coerceAtLeast(50L))
            return false
        }
        if (gAccBounceInProgress) return false

        val isFocused = isPackageWindowFocused(packageName)
        return triggerGoogleAccountWebBounce(packageName, cls, strict, isFocused)
    }

    private fun triggerGoogleAccountWebBounce(
        packageName: String,
        cls: String?,
        strict: Boolean,
        isFocused: Boolean
    ): Boolean {
        gAccBounceInProgress = true
        mainHandler.removeCallbacks(gAccDeferredRunnable)
        Log.w(TAG, "🚫 Google account settings/activity ($cls): bouncing the user.")
        Layer3Audit.anotar(
            applicationContext, "cuenta-google", packageName, cls,
            if (strict) "Google account screen (strict mode)"
            else "Google account history / activity",
            true
        )
        mainHandler.post {
            org.nivut.app.util.Safe.guard("a11y.gAccToast") {
                Toast.makeText(
                    applicationContext,
                    getString(org.nivut.app.R.string.toast_google_account_restricted),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        if (!isFocused) {
            Log.w(TAG, "🏠 Google account in an unfocused window: forcing HOME directly.")
            performGlobalAction(GLOBAL_ACTION_HOME)
            gAccBounceBackoffUntil = SystemClock.elapsedRealtime() + gAccBounceBackoffMs
            gAccBounceInProgress = false
            return true
        }
        performGlobalAction(GLOBAL_ACTION_BACK)

        mainHandler.postDelayed({
            try {
                org.nivut.app.util.Safe.guard("a11y.gAccBounceVerify") {
                    // Verification, as with WhatsApp: a blind "back" chains bounces. And here there is an extra
                    // reason: this screen is a WebView, so "back" may navigate INSIDE the page instead of closing it.
                    //
                    // Only escalate to HOME if we are still in the restricted web account Activity.
                    val strictNow = flags().googleAccountStrict
                    var stillBlocked = false
                    val postMatch = findWindowRootForPackages(
                        setOf(packageName, GoogleAccountWebPolicy.PKG_GMS)
                    )
                    if (postMatch != null) {
                        val current = postMatch.first
                        val curPkg = try {
                            current.packageName?.toString() ?: ""
                        } finally {
                            current.recycle()
                        }
                        val trackedCls = if (curPkg == lastGAccWindowPkg && !lastGAccWindowCls.isNullOrBlank()) {
                            lastGAccWindowCls
                        } else {
                            null
                        }
                        stillBlocked = GoogleAccountWebPolicy.isCandidatePackage(curPkg) &&
                            GoogleAccountWebPolicy.isAccountWebClass(trackedCls, strictNow)
                    }
                    if (stillBlocked) {
                        Log.w(TAG, "🏠 The account screen persists: forcing HOME.")
                        performGlobalAction(GLOBAL_ACTION_HOME)
                        gAccBounceBackoffUntil = SystemClock.elapsedRealtime() + gAccBounceBackoffMs
                    }
                }
            } finally {
                gAccBounceInProgress = false
            }
        }, 700)

        return true
    }

    /**
     * Records the Play services classes that were seen and could not be classified.
     *
     * Play services spreads its screens across self-updating modules (Chimera), so today's class
     * name may not be tomorrow's. Without this data, a device where the bounce does not fire is a
     * whole session of guessing.
     *
     * Bounded on purpose: only Play services (Settings has hundreds of classes and they add
     * nothing), only up to `gAccMaxSeen` new classes per process, and with an in-memory HashSet
     * in front so from the second time it is a lookup and not a write.
     */
    private fun recordUnknownGoogleClass(packageName: String, className: String?) {
        if (packageName != GoogleAccountWebPolicy.PKG_GMS) return
        if (className.isNullOrEmpty()) return
        if (gAccSeenClasses.size >= gAccMaxSeen) return
        if (!gAccSeenClasses.add(className)) return
        try {
            mdmPrefs.edit()
                .putString("google_account_web_seen", gAccSeenClasses.joinToString(","))
                .apply()
        } catch (e: Exception) {
            Log.w(TAG, "Could not record the Play services class: ${e.message}")
        }
    }

    // ──────────────────────────────────────────────
    // Contact photo and illustration picker (switch: block_contact_photo_picker)
    //
    // Blocks the Google Contacts photo picker and the Google Profile Photo Picker that give access
    // to Google Photos and the open Google Illustrations catalog. ON by default.
    // ──────────────────────────────────────────────

    private var contactPhotoBounceInProgress = false
    private var contactPhotoBounceBackoffUntil = 0L
    private val contactPhotoBounceBackoffMs = 1_200L
    private var lastPhotoEventPkg: String? = null
    private var lastPhotoEventCls: String? = null
    private var pendingPhotoPkg: String? = null
    private var pendingPhotoCls: String? = null
    private val contactPhotoDeferredRunnable = Runnable {
        org.nivut.app.util.Safe.guard("a11y.photoPickerDeferred") {
            val f = flags()
            if (f.suspended || !f.contactPhotoPicker || contactPhotoBounceInProgress) return@guard
            val pkg = pendingPhotoPkg ?: return@guard
            val match = findWindowRootForPackages(setOf(pkg)) ?: return@guard
            val activePkg = try {
                match.first.packageName?.toString() ?: ""
            } finally {
                match.first.recycle()
            }
            val activeCls = if (activePkg == lastPhotoEventPkg && !lastPhotoEventCls.isNullOrBlank()) {
                lastPhotoEventCls
            } else {
                pendingPhotoCls
            }
            if (PhotoPickerPolicy.shouldBounce(activePkg, activeCls, cameFromContacts(activePkg))) {
                handleContactPhotoPickerBounce(activeCls, activePkg)
            }
        }
    }

    /**
     * Was the app immediately before the picker a contacts app? Uses
     * [PhotoPickerPolicy.cameFromContactsImmediate] so photo attachments are not blocked in
     * legitimate apps (e.g. WhatsApp) just because the user opened Contacts earlier.
     */
    private fun cameFromContacts(currentPkg: String?): Boolean =
        PhotoPickerPolicy.cameFromContactsImmediate(appPackageStack.toList(), currentPkg)

    /**
     * Returns true if it bounced (so the event is already handled).
     *
     * WARNING: it has NO administrator-session exception, on purpose: that was the number one
     * cause of the "sometimes it does not bounce" report. The session lasts 5 minutes from PIN
     * entry, which is exactly what you do to turn the switch on and then go test it, so the
     * bounce turned itself off right while someone tested it. The exception is not needed here:
     * an administrator does not need to open a photo picker. **Do not add it back.**
     */
    private fun handleContactPhotoPickerBounce(className: String?, packageName: String): Boolean {
        if (!PhotoPickerPolicy.shouldBounce(packageName, className, cameFromContacts(packageName))) {
            recordUnmatchedPickerClass(packageName, className)
            return false
        }

        val now = SystemClock.elapsedRealtime()
        if (now < contactPhotoBounceBackoffUntil) {
            pendingPhotoPkg = packageName
            pendingPhotoCls = className
            mainHandler.removeCallbacks(contactPhotoDeferredRunnable)
            mainHandler.postDelayed(
                contactPhotoDeferredRunnable,
                (contactPhotoBounceBackoffUntil - now).coerceAtLeast(50L)
            )
            return false
        }
        if (contactPhotoBounceInProgress) return false

        contactPhotoBounceInProgress = true
        contactPhotoBounceBackoffUntil = now + contactPhotoBounceBackoffMs
        mainHandler.removeCallbacks(contactPhotoDeferredRunnable)
        Log.w(TAG, "🚫 Photo picker detected ($className in $packageName): bouncing.")
        // This is where an app could be closed with nobody able to know why: `recordUnmatchedPickerClass`
        // only records "relevant" packages, and an arbitrary app falling through a badly placed marker
        // is not. This records what was actually bounced, with no prior filter. See `Layer3Audit`.
        Layer3Audit.anotar(
            applicationContext, "selector-de-foto", packageName, className,
            "a profile photo picker marker matched", true
        )
        mainHandler.post {
            org.nivut.app.util.Safe.guard("a11y.photoPickerToast") {
                Toast.makeText(
                    applicationContext,
                    getString(org.nivut.app.R.string.toast_photo_picker_blocked),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        val isFocused = isPackageWindowFocused(packageName)
        if (!isFocused) {
            Log.w(TAG, "🏠 Photo picker in an unfocused window: forcing HOME directly.")
            performGlobalAction(GLOBAL_ACTION_HOME)
            contactPhotoBounceInProgress = false
            return true
        }
        performGlobalAction(GLOBAL_ACTION_BACK)

        val bouncedPkg = packageName
        mainHandler.postDelayed({
            try {
                org.nivut.app.util.Safe.guard("a11y.photoPickerVerify") {
                    val postMatch = findWindowRootForPackages(setOf(bouncedPkg))
                    if (postMatch != null) {
                        val root = postMatch.first
                        val activePkg = try {
                            root.packageName?.toString() ?: ""
                        } finally {
                            root.recycle()
                        }
                        val activeCls = if (activePkg == lastPhotoEventPkg && !lastPhotoEventCls.isNullOrBlank()) {
                            lastPhotoEventCls
                        } else {
                            null
                        }
                        if (PhotoPickerPolicy.shouldBounce(activePkg, activeCls, cameFromContacts(activePkg))) {
                            performGlobalAction(GLOBAL_ACTION_HOME)
                        }
                    }
                }
            } finally {
                contactPhotoBounceInProgress = false
            }
        }, 700L)
        return true
    }

    /**
     * Records the classes seen in picker/contacts packages that were NOT classified. It is the
     * data used to calibrate on a device where the bounce does not fire, instead of guessing.
     * Without it, "sometimes it does not bounce" is a whole session of guessing.
     */
    private val pickerSeenClasses = HashSet<String>(16)
    private val pickerMaxSeen = 12

    private fun recordUnmatchedPickerClass(packageName: String, className: String?) {
        if (className.isNullOrEmpty()) return
        if (!PhotoPickerPolicy.isRelevantPackage(packageName)) return
        if (pickerSeenClasses.size >= pickerMaxSeen) return
        if (!pickerSeenClasses.add(className)) return
        try {
            mdmPrefs.edit()
                .putString("photo_picker_seen", pickerSeenClasses.joinToString(","))
                .apply()
        } catch (e: Exception) {
            Log.w(TAG, "Could not record the picker class: ${e.message}")
        }
    }

    // ──────────────────────────────────────────────
    // Captive portal (switch: captive_portal_guard)
    //
    // Read first the header comment of `mdm/CaptivePortalPolicy.kt`: that window calls
    // `bindProcessToNetwork` and bypasses the VPN by design, so layer 2 can filter NOTHING there.
    // This is the only thing that can.
    // ──────────────────────────────────────────────

    /** elapsedRealtime when the portal window was first seen, or 0. */
    private var captiveOpenedAt = 0L
    /** Active package of the captive portal window (supports NetworkStack and OEM variants). */
    private var captivePortalPkg: String? = null
    private var lastCaptivePortalSeenAt = 0L
    private var captiveCustomTabActive = false

    /**
     * elapsedRealtime of the last content change INSIDE the portal window.
     *
     * It is the "the user is working here" signal. The time cap counts against this and not
     * against `captiveOpenedAt`: see the note in `CaptivePortalPolicy`.
     */
    private var captiveLastActivityAt = 0L

    /**
     * elapsedRealtime when the network was first detected as validated during the session, or 0.
     */
    private var captiveValidatedAt = 0L
    private var captiveBounceInProgress = false

    private val captiveTickRunnable = object : Runnable {
        override fun run() {
            // Main thread: an exception here used to kill the process while the service was bound.
            org.nivut.app.util.Safe.guard("a11y.captiveTick") {
                if (captiveOpenedAt == 0L) return  // not re-queued: the window is gone
                val ahora = SystemClock.elapsedRealtime()
                val abierta = ahora - captiveOpenedAt
                val inactiva = ahora - captiveLastActivityAt

                // 1. The network validated: the window no longer has a reason to exist.
                //
                //    Note for whoever comes next: Android does this by itself. `CaptivePortalLoginActivity`
                //    registers a NetworkCallback and, in `onCapabilitiesChanged`, if the network has
                //    NET_CAPABILITY_VALIDATED it calls `done(Result.DISMISSED)` and closes. This lever is a
                //    backup, not the main mechanism: do not make it more aggressive.
                //
                //    On airline portals the network can validate before the user finishes accepting terms or
                //    completing the second page's form. So:
                //    - The grace is measured FROM validation (captiveValidatedAt), not from opening.
                //    - It also requires the user not to be actively interacting (at least 10 seconds without
                //      touching the screen).
                val validada = isNetworkValidated()
                if (validada) {
                    if (captiveValidatedAt == 0L) {
                        captiveValidatedAt = ahora
                    }
                    val validadaTiempo = ahora - captiveValidatedAt
                    val tiempoSinInteraccion = ahora - captiveLastActivityAt
                    if (validadaTiempo >= CaptivePortalPolicy.VALIDATED_GRACE_MS && tiempoSinInteraccion >= 10_000L) {
                        closeCaptivePortal(getString(org.nivut.app.R.string.captive_reason_connected))
                        return
                    }
                } else {
                    captiveValidatedAt = 0L
                }
                // 2. Abandoned window: nobody touched it in all that time.
                if (inactiva >= CaptivePortalPolicy.IDLE_CLOSE_MS) {
                    closeCaptivePortal(getString(org.nivut.app.R.string.captive_reason_unused))
                    return
                }
                // 3. Absolute ceiling, whatever happens.
                if (abierta >= CaptivePortalPolicy.MAX_OPEN_MS) {
                    closeCaptivePortal(getString(org.nivut.app.R.string.captive_reason_timeout))
                    return
                }
                mainHandler.postDelayed(this, CaptivePortalPolicy.TICK_MS)
            }
        }
    }

    private fun hasActiveCaptivePortalWindow(): Boolean {
        val trackedPkg = captivePortalPkg
        if (trackedPkg != null) {
            val match = findWindowRootForPackages(setOf(trackedPkg))
            if (match != null) {
                match.first.recycle()
                return true
            }
        }
        try {
            for (w in windows) {
                if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION &&
                    w.type != AccessibilityWindowInfo.TYPE_SYSTEM
                ) continue
                val wRoot = w.root ?: continue
                val wPkg = wRoot.packageName?.toString()
                val wCls = wRoot.className?.toString()
                val matches = wPkg != "com.android.systemui" &&
                    ((trackedPkg != null && wPkg == trackedPkg) ||
                        CaptivePortalPolicy.isCaptivePortalWindow(wPkg, wCls))
                wRoot.recycle()
                if (matches) return true
            }
        } catch (_: Exception) {
        }
        val fallback = try { rootInActiveWindow } catch (_: Exception) { null } ?: return false
        return try {
            val fPkg = fallback.packageName?.toString()
            val fCls = fallback.className?.toString()
            fPkg != "com.android.systemui" &&
                ((trackedPkg != null && fPkg == trackedPkg) ||
                    CaptivePortalPolicy.isCaptivePortalWindow(fPkg, fCls))
        } finally {
            fallback.recycle()
        }
    }

    private fun updateCaptivePortalState(packageName: String, className: String?) {
        val now = SystemClock.elapsedRealtime()
        val esPortal = CaptivePortalPolicy.isCaptivePortalWindow(packageName, className)
        if (esPortal) {
            lastCaptivePortalSeenAt = now
            captiveCustomTabActive = false
            captivePortalPkg = packageName
            if (captiveOpenedAt == 0L) {
                captiveOpenedAt = now
                captiveLastActivityAt = captiveOpenedAt
                captiveValidatedAt = 0L
                captiveBounceInProgress = false
                if (flags().captivePortalCoverImages) {
                    setScrollEventsEnabled(true)
                }
                try {
                    val p = mdmPrefs
                    p.edit()
                        .putInt("captive_portal_opens", p.getInt("captive_portal_opens", 0) + 1)
                        .putLong("captive_portal_last_open_at", System.currentTimeMillis())
                        .apply()
                } catch (e: Exception) {
                    Log.w(TAG, "Could not record the portal opening: ${e.message}")
                }
                Log.i(
                    TAG,
                    "Portal cautivo abierto ($packageName): vigilando (inactividad " +
                        "${CaptivePortalPolicy.IDLE_CLOSE_MS} ms, techo " +
                        "${CaptivePortalPolicy.MAX_OPEN_MS} ms)."
                )
                mainHandler.removeCallbacks(captiveTickRunnable)
                mainHandler.postDelayed(captiveTickRunnable, CaptivePortalPolicy.TICK_MS)
            }
        } else {
            if (captiveCustomTabActive && packageName == captivePortalPkg) {
                captiveLastActivityAt = now
                return
            }
            // On Android 12+, CaptivePortalLoginActivity may hand the Wi-Fi login to a Chrome Custom Tab.
            // If we just saw the portal and Wi-Fi is still not validated or is captive, keep the
            // CaptivePortalPolicy session alive over that Custom Tab.
            if ((isBrowserPackage(packageName) || WEBVIEW_PROVIDER_PACKAGES.contains(packageName)) &&
                (captiveOpenedAt != 0L || (lastCaptivePortalSeenAt != 0L && now - lastCaptivePortalSeenAt <= 6_000L)) &&
                isWifiCaptiveOrUnvalidated()
            ) {
                captiveCustomTabActive = true
                captivePortalPkg = packageName
                captiveLastActivityAt = now
                if (captiveOpenedAt == 0L) {
                    captiveOpenedAt = now
                    captiveValidatedAt = 0L
                    captiveBounceInProgress = false
                    if (flags().captivePortalCoverImages) {
                        setScrollEventsEnabled(true)
                    }
                    mainHandler.removeCallbacks(captiveTickRunnable)
                    mainHandler.postDelayed(captiveTickRunnable, CaptivePortalPolicy.TICK_MS)
                }
                Log.i(TAG, "Captive portal in Custom Tab ($packageName): keeping CaptivePortalPolicy watch")
                return
            }
            if (captiveOpenedAt != 0L && !isSystemOrInputPackage(packageName)) {
                // If the captive portal is still open in split screen, keep the session and its covering.
                if (!hasActiveCaptivePortalWindow()) {
                    finishCaptivePortalSession()
                }
            }
        }
    }

    private fun finishCaptivePortalSession() {
        val abierta = if (captiveOpenedAt == 0L) 0L else SystemClock.elapsedRealtime() - captiveOpenedAt
        captiveOpenedAt = 0L
        captivePortalPkg = null
        captiveCustomTabActive = false
        captiveLastActivityAt = 0L
        captiveValidatedAt = 0L
        captiveBounceInProgress = false
        if (!PlayStoreSurgicalManager.shouldMonitorOverlay(applicationContext)) {
            setScrollEventsEnabled(false)
        }
        mainHandler.removeCallbacks(captiveTickRunnable)
        if (::overlayManager.isInitialized && overlayManager.hasRegions("captive:")) {
            overlayManager.clearStaleRegions("captive:", emptySet())
        }
        if (abierta <= 0L) return
        try {
            val p = mdmPrefs
            p.edit()
                .putLong("captive_portal_total_ms", p.getLong("captive_portal_total_ms", 0L) + abierta)
                .apply()
        } catch (e: Exception) {
            Log.w(TAG, "Could not record the portal time: ${e.message}")
        }
    }

    private fun closeCaptivePortal(motivo: String) {
        if (captiveBounceInProgress) return
        captiveBounceInProgress = true
        Log.w(TAG, "🚫 Closing the captive portal window: $motivo.")
        Layer3Audit.anotar(
            applicationContext, "captive-portal", "(network sign-in window)",
            null, motivo, true
        )
        // Visibility: a forced close is how this guard can leave someone unable to connect. If the
        // counter rises on a device, look at WHY before the user reports it from an airport.
        try {
            val p = mdmPrefs
            p.edit()
                .putInt("captive_portal_forced_closes", p.getInt("captive_portal_forced_closes", 0) + 1)
                .putString("captive_portal_last_close_reason", motivo)
                .apply()
        } catch (e: Exception) {
            Log.w(TAG, "Could not record the forced portal close: ${e.message}")
        }
        mainHandler.post {
            org.nivut.app.util.Safe.guard("a11y.captiveToast") {
                Toast.makeText(
                    applicationContext,
                    getString(org.nivut.app.R.string.toast_captive_closed, motivo),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        performGlobalAction(GLOBAL_ACTION_HOME)
        finishCaptivePortalSession()
    }

    /**
     * Is the Wi-Fi network already validated (i.e. did the portal login work)?
     *
     * Networks are iterated and VPN transports discarded. **`cm.activeNetwork` alone is NOT used,
     * on purpose:** with the VPN up it returns the tunnel's own network, which was the trap
     * behind a resolver ending up as `fd00::1` with everything timing out. The good signal is two
     * system flags on the physical network: VALIDATED set and CAPTIVE_PORTAL cleared.
     */
    private fun isNetworkValidated(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE)
                as android.net.ConnectivityManager
            @Suppress("DEPRECATION")
            for (net in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) continue
                if (!caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) continue
                val validada = caps.hasCapability(
                    android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED
                )
                val siguePortal = caps.hasCapability(
                    android.net.NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL
                )
                if (validada && !siguePortal) return true
            }
            false
        } catch (e: Exception) {
            Log.w(TAG, "Could not query the network state: ${e.message}")
            false
        }
    }

    /** Is there a physical Wi-Fi network flagged as a captive portal or not yet validated? */
    private fun isWifiCaptiveOrUnvalidated(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE)
                as android.net.ConnectivityManager
            @Suppress("DEPRECATION")
            for (net in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) continue
                if (!caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) continue
                val validada = caps.hasCapability(
                    android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED
                )
                val portal = caps.hasCapability(
                    android.net.NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL
                )
                if (portal || !validada) return true
            }
            false
        } catch (e: Exception) {
            Log.w(TAG, "Could not query whether Wi-Fi has a captive portal: ${e.message}")
            false
        }
    }

    private fun handleSettingsAntiEvasion(pkg: String = SETTINGS_PKG) {
        val match = findWindowRootForPackages(setOf(pkg, SETTINGS_PKG)) ?: return
        val root = match.first
        val isFocused = match.second
        val result = SettingsScanResult()
        try {
            nodeBudget = MAX_NODES_PER_SCAN
            scanSettingsNode(root, 0, result)
        } finally {
            root.recycle()
        }

        if (result.inNivut && result.dangerous) {
            Layer3Audit.anotar(
                applicationContext, "anti-evasion", SETTINGS_PKG, null,
                "Settings screen about Nivut with a dangerous action in view", true
            )
            performGlobalAction(if (isFocused) GLOBAL_ACTION_BACK else GLOBAL_ACTION_HOME)
            Toast.makeText(this, getString(org.nivut.app.R.string.toast_action_denied), Toast.LENGTH_LONG).show()
            val loginIntent = Intent(this, org.nivut.app.ui.auth.LoginActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            startActivity(loginIntent)
        }
    }

    private fun scanSettingsNode(node: AccessibilityNodeInfo, depth: Int, out: SettingsScanResult) {
        if (out.done || depth > MAX_TREE_DEPTH) return
        if (nodeBudget-- <= 0) return

        val text = node.text?.let { foldAccents(it) }
        val desc = node.contentDescription?.let { foldAccents(it) }

        if (text != null || desc != null) {
            if (!out.inNivut) {
                out.inNivut = nivutSettingsMarkers.any {
                    (text != null && text.contains(it)) || (desc != null && desc.contains(it))
                }
            }
            if (!out.dangerous) {
                out.dangerous = dangerousSettingsActions.any {
                    (text != null && text.contains(it)) || (desc != null && desc.contains(it))
                }
            }
            if (out.done) return
        }

        val childCount = node.childCount
        for (i in 0 until childCount) {
            val child = node.getChild(i) ?: continue
            try {
                scanSettingsNode(child, depth + 1, out)
            } finally {
                child.recycle()
            }
            if (out.done) return
        }
    }

    // ──────────────────────────────────────────────
    // Dialer interceptor (secret codes)
    // ──────────────────────────────────────────────
    private var lastDialerScanAt = 0L
    private val dialerTrailingScanRunnable = Runnable {
        org.nivut.app.util.Safe.guard("a11y.dialerTrailingScan") {
            if (!cachedScreenInteractive) return@guard
            val root = try { rootInActiveWindow } catch (_: Exception) { null } ?: return@guard
            val pkg = try { root.packageName?.toString() ?: "" } finally { root.recycle() }
            if (pkg.contains("dialer", ignoreCase = true) ||
                pkg.contains("phone", ignoreCase = true) ||
                pkg.contains("contact", ignoreCase = true)
            ) {
                lastDialerScanAt = SystemClock.elapsedRealtime()
                handleDialerInterceptNow()
            }
        }
    }

    private fun handleDialerIntercept(eventType: Int) {
        val now = SystemClock.elapsedRealtime()
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            now - lastDialerScanAt >= DIALER_SCAN_MIN_MS
        ) {
            mainHandler.removeCallbacks(dialerTrailingScanRunnable)
            lastDialerScanAt = now
            handleDialerInterceptNow()
        } else {
            mainHandler.removeCallbacks(dialerTrailingScanRunnable)
            mainHandler.postDelayed(
                dialerTrailingScanRunnable,
                (DIALER_SCAN_MIN_MS - (now - lastDialerScanAt)).coerceAtLeast(1L)
            )
        }
    }

    private fun handleDialerInterceptNow() {
        val root = rootInActiveWindow ?: return
        // ONE walk for both codes, without lowercasing every text. It used to be two full walks per
        // event, and this runs on every event of the call screen (the timer changes once a second).
        // Same result, tested against the old version: see mdm/DialerCodeScan.kt.
        val resultado = try {
            org.nivut.app.mdm.DialerCodeScan.buscar(
                root,
                maxProfundidad = MAX_TREE_DEPTH,
                maxNodos = MAX_NODES_PER_SCAN,
                cantidadHijos = { it.childCount },
                hijo = { nodo, i -> nodo.getChild(i) },
                soltar = { it.recycle() },
                texto = { it.text },
                descripcion = { it.contentDescription }
            )
        } finally {
            root.recycle()
        }
        val isOpenCode = resultado == org.nivut.app.mdm.DialerCodeScan.Resultado.ABRIR
        val isEmergencyCode = resultado == org.nivut.app.mdm.DialerCodeScan.Resultado.EMERGENCIA

        if (isOpenCode) {
            performGlobalAction(GLOBAL_ACTION_HOME)
            val intent = Intent(this, org.nivut.app.ui.auth.LoginActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
            startActivity(intent)
        } else if (isEmergencyCode) {
            performGlobalAction(GLOBAL_ACTION_HOME)
            val intent = Intent(this, org.nivut.app.ui.emergency.EmergencyActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
            startActivity(intent)
        }
    }

    private fun Int.toEventName(): String = when (this) {
        AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED   -> "STATE_CHANGED"
        AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> "CONTENT_CHANGED"
        AccessibilityEvent.TYPE_VIEW_SCROLLED          -> "SCROLLED"
        AccessibilityEvent.TYPE_VIEW_SELECTED          -> "VIEW_SELECTED"
        else -> "OTHER($this)"
    }

    private var lastWaWindowClassName: String? = null
    private var lastWaPkgName: String = PKG_WHATSAPP
    private var waBackoffUntil = 0L
    private var waFailedBounces = 0
    private var lastWaRedirectAt = 0L
    private val waTempRect = Rect()

    private class WaTreeScanState(val rootHeight: Int) {
        val viewIds = HashSet<String>(32)
        val tabs = ArrayList<org.nivut.app.mdm.WhatsAppPolicy.TabCandidate>(6)
        var conversationSubtitle: String? = null
        var remainingBudget = 220
    }

    private fun handleWhatsAppBlocking(
        eventType: Int,
        event: AccessibilityEvent,
        pkg: String,
        blockStatus: Boolean,
        blockChannels: Boolean
    ) {
        lastWaPkgName = pkg
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val eventCls = event.className?.toString()
            if (!eventCls.isNullOrBlank() && eventCls.startsWith("com.whatsapp", ignoreCase = true)) {
                lastWaWindowClassName = eventCls
            }
            val effectiveCls = eventCls?.takeIf { it.startsWith("com.whatsapp", ignoreCase = true) }
                ?: lastWaWindowClassName

            // Step 1 (zero cost): quick decision by Activity name without walking the tree.
            val actCat = org.nivut.app.mdm.WhatsAppPolicy.classifyActivity(effectiveCls)
            when (actCat) {
                org.nivut.app.mdm.WhatsAppPolicy.ActivityCategory.SAFE -> return
                org.nivut.app.mdm.WhatsAppPolicy.ActivityCategory.STATUS -> {
                    if (blockStatus) {
                        triggerWhatsAppBlock(
                            pkg, effectiveCls,
                            org.nivut.app.mdm.WhatsAppPolicy.Decision(
                                org.nivut.app.mdm.WhatsAppPolicy.Action.BLOCK_STATUS,
                                "activity:status"
                            ),
                            isFocused = isPackageWindowFocused(pkg)
                        )
                        return
                    }
                }
                org.nivut.app.mdm.WhatsAppPolicy.ActivityCategory.CHANNEL -> {
                    if (blockChannels) {
                        triggerWhatsAppBlock(
                            pkg, effectiveCls,
                            org.nivut.app.mdm.WhatsAppPolicy.Decision(
                                org.nivut.app.mdm.WhatsAppPolicy.Action.BLOCK_CHANNEL,
                                "activity:channel"
                            ),
                            isFocused = isPackageWindowFocused(pkg)
                        )
                        return
                    }
                }
                org.nivut.app.mdm.WhatsAppPolicy.ActivityCategory.CHANNEL_STATUS -> {
                    if (blockChannels || blockStatus) {
                        val action = if (blockChannels) {
                            org.nivut.app.mdm.WhatsAppPolicy.Action.BLOCK_CHANNEL
                        } else {
                            org.nivut.app.mdm.WhatsAppPolicy.Action.BLOCK_STATUS
                        }
                        triggerWhatsAppBlock(
                            pkg, effectiveCls,
                            org.nivut.app.mdm.WhatsAppPolicy.Decision(action, "activity:channel_status"),
                            isFocused = isPackageWindowFocused(pkg)
                        )
                        return
                    }
                }
                else -> Unit
            }

            // Step 2: bounded structural evaluation (Updates, Channels in Conversation, embedded viewers).
            scanWhatsAppTree(blockStatus, blockChannels, pkg, effectiveCls)
            return
        }

        if (eventType == AccessibilityEvent.TYPE_VIEW_SELECTED) {
            scanWhatsAppTree(blockStatus, blockChannels, pkg, lastWaWindowClassName)
            return
        }

        if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            mainHandler.removeCallbacks(whatsappScanRunnable)
            mainHandler.postDelayed(whatsappScanRunnable, 350)
        }
    }

    private fun scanWhatsAppTree(
        blockStatus: Boolean,
        blockChannels: Boolean,
        pkg: String,
        activityClass: String?
    ) {
        if (org.nivut.app.mdm.WhatsAppPolicy.classifyActivity(activityClass) ==
            org.nivut.app.mdm.WhatsAppPolicy.ActivityCategory.SAFE
        ) {
            return
        }

        val match = findWindowRootForPackages(setOf(PKG_WHATSAPP, PKG_WHATSAPP_BUSINESS)) ?: return
        val root = match.first
        val isFocused = match.second
        try {
            val rootPkg = root.packageName?.toString() ?: ""
            if (rootPkg != PKG_WHATSAPP && rootPkg != PKG_WHATSAPP_BUSINESS) return

            val snapshot = buildWhatsAppSnapshot(root, activityClass)
            val decision = org.nivut.app.mdm.WhatsAppPolicy.evaluate(
                snapshot, blockStatus, blockChannels
            )
            when (decision.action) {
                org.nivut.app.mdm.WhatsAppPolicy.Action.ALLOW -> {
                    waFailedBounces = 0
                }
                org.nivut.app.mdm.WhatsAppPolicy.Action.REDIRECT_TO_CHATS -> {
                    redirectAwayFromUpdatesTab(root, rootPkg, decision.reason, isFocused)
                }
                org.nivut.app.mdm.WhatsAppPolicy.Action.BLOCK_STATUS,
                org.nivut.app.mdm.WhatsAppPolicy.Action.BLOCK_CHANNEL -> {
                    triggerWhatsAppBlock(rootPkg, activityClass, decision, isFocused)
                }
            }
        } finally {
            root.recycle()
        }
    }

    private fun buildWhatsAppSnapshot(
        root: AccessibilityNodeInfo,
        activityClass: String?
    ): org.nivut.app.mdm.WhatsAppPolicy.ScreenSnapshot {
        root.getBoundsInScreen(waTempRect)
        val rootHeight = if (waTempRect.height() > 0) waTempRect.height() else resources.displayMetrics.heightPixels.coerceAtLeast(1)
        val state = WaTreeScanState(rootHeight)
        collectWhatsAppNode(root, 0, inNavChrome = false, insideList = false, inSelectedNavTab = false, state = state)
        return org.nivut.app.mdm.WhatsAppPolicy.ScreenSnapshot(
            activityClass = activityClass,
            viewIds = state.viewIds,
            tabs = state.tabs,
            conversationSubtitle = state.conversationSubtitle
        )
    }

    private fun collectWhatsAppNode(
        node: AccessibilityNodeInfo,
        depth: Int,
        inNavChrome: Boolean,
        insideList: Boolean,
        inSelectedNavTab: Boolean,
        state: WaTreeScanState
    ) {
        if (depth > 18 || state.remainingBudget-- <= 0) return
        if (depth > 0 && !node.isVisibleToUser) return

        val shortId = org.nivut.app.mdm.WhatsAppPolicy.normalizeViewId(node.viewIdResourceName)
        if (shortId.isNotEmpty() && state.viewIds.size < 64) {
            state.viewIds.add(shortId)
        }

        if (shortId == org.nivut.app.mdm.WhatsAppPolicy.ID_CONVERSATION_SUBTITLE_RAW &&
            state.conversationSubtitle == null
        ) {
            val sub = node.text?.toString()?.trim()
            if (!sub.isNullOrEmpty()) state.conversationSubtitle = sub
        }

        // Once inside a feed item (RecyclerView/ListView), collect its direct ID and stop the deep
        // descent so the 220-node budget is not burned on chat/status rows.
        if (insideList) return

        val cls = node.className?.toString() ?: ""
        val isFeedListNode = cls.endsWith("RecyclerView") ||
            cls.endsWith("ListView") ||
            (node.isScrollable && (shortId == "list" ||
                shortId == org.nivut.app.mdm.WhatsAppPolicy.normalizeViewId("updates_list")))
        val nowInsideList = isFeedListNode

        val isNavContainer = shortId in org.nivut.app.mdm.WhatsAppPolicy.NAV_CONTAINER_IDS ||
            shortId.startsWith("tabbarbutton_") ||
            shortId.startsWith("navigation_bar_item_")
        val nowInNav = inNavChrome || (!nowInsideList && isNavContainer)

        var nowSelectedNavTab = inSelectedNavTab && nowInNav
        if (!nowInsideList && state.tabs.size < 16) {
            val selected = node.isSelected
            val labelText = node.text?.toString()?.trim().orEmpty()
                .ifEmpty { node.contentDescription?.toString()?.trim().orEmpty() }
            if (nowInNav) {
                if (selected) nowSelectedNavTab = true
                if (selected || shortId.startsWith("tabbarbutton_") || (nowSelectedNavTab && labelText.isNotEmpty())) {
                    state.tabs.add(
                        org.nivut.app.mdm.WhatsAppPolicy.TabCandidate(
                            viewId = shortId,
                            label = labelText,
                            isSelected = selected || nowSelectedNavTab,
                            inNavChrome = true
                        )
                    )
                }
            } else if (selected) {
                node.getBoundsInScreen(waTempRect)
                val inChromeBand = !waTempRect.isEmpty && (
                    waTempRect.bottom >= (state.rootHeight * 0.84f).toInt() ||
                        waTempRect.top <= (state.rootHeight * 0.20f).toInt()
                    )
                if (inChromeBand) {
                    nowSelectedNavTab = true
                    if (labelText.isNotEmpty()) {
                        state.tabs.add(
                            org.nivut.app.mdm.WhatsAppPolicy.TabCandidate(
                                viewId = shortId,
                                label = labelText,
                                isSelected = true,
                                inNavChrome = true
                            )
                        )
                    }
                }
            }
        }

        val childCount = node.childCount
        val limit = if (isFeedListNode) minOf(childCount, 12) else childCount
        for (i in 0 until limit) {
            if (state.remainingBudget <= 0) return
            val child = node.getChild(i) ?: continue
            try {
                collectWhatsAppNode(child, depth + 1, nowInNav, nowInsideList, nowSelectedNavTab, state)
            } finally {
                child.recycle()
            }
        }
    }

    private fun clickNodeOrClickableParent(node: AccessibilityNodeInfo?): Boolean {
        var current = node
        var depth = 0
        while (current != null && depth < 5) {
            val parent = current.parent
            var clicked = false
            if (current.isClickable) {
                clicked = current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            current.recycle()
            if (clicked) {
                parent?.recycle()
                return true
            }
            current = parent
            depth++
        }
        current?.recycle()
        return false
    }

    private fun findChatsButtonInNav(node: AccessibilityNodeInfo, depth: Int, inNav: Boolean, insideList: Boolean): AccessibilityNodeInfo? {
        if (depth > 14 || nodeBudget-- <= 0) return null
        val shortId = org.nivut.app.mdm.WhatsAppPolicy.normalizeViewId(node.viewIdResourceName)
        val cls = node.className?.toString() ?: ""
        val nowList = insideList || cls.endsWith("RecyclerView") || cls.endsWith("ListView")
        if (nowList) return null

        val nowNav = inNav ||
            shortId in org.nivut.app.mdm.WhatsAppPolicy.NAV_CONTAINER_IDS ||
            shortId.startsWith("tabbarbutton_") ||
            shortId.startsWith("navigation_bar_item_")

        if (nowNav) {
            val label = node.text?.toString() ?: node.contentDescription?.toString()
            if (org.nivut.app.mdm.WhatsAppPolicy.isChatsTabLabel(label)) {
                return AccessibilityNodeInfo.obtain(node)
            }
        }

        val count = node.childCount
        for (i in 0 until count) {
            if (nodeBudget <= 0) return null
            val child = node.getChild(i) ?: continue
            val hit = try {
                findChatsButtonInNav(child, depth + 1, nowNav, nowList)
            } finally {
                child.recycle()
            }
            if (hit != null) return hit
        }
        return null
    }

    private fun redirectAwayFromUpdatesTab(
        root: AccessibilityNodeInfo,
        pkg: String,
        reason: String,
        isFocused: Boolean = true
    ) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastWaRedirectAt < 500L) return
        lastWaRedirectAt = now

        Layer3Audit.anotar(
            applicationContext, "whatsapp", pkg, "Novedades",
            "restricted Updates tab ($reason)", true
        )

        var chatsNode: AccessibilityNodeInfo? = null
        val byId = try {
            root.findAccessibilityNodeInfosByViewId("$pkg:id/${org.nivut.app.mdm.WhatsAppPolicy.ID_TAB_CHATS_RAW}")
        } catch (_: Exception) {
            emptyList()
        }
        for (n in byId) {
            if (chatsNode == null) chatsNode = n else n.recycle()
        }
        if (chatsNode == null) {
            nodeBudget = 180
            chatsNode = findChatsButtonInNav(root, 0, inNav = false, insideList = false)
        }

        val clickOk = clickNodeOrClickableParent(chatsNode)
        if (!clickOk) {
            performGlobalAction(if (isFocused) GLOBAL_ACTION_BACK else GLOBAL_ACTION_HOME)
        }
    }

    private fun triggerWhatsAppBlock(
        pkg: String,
        activityClass: String?,
        decision: org.nivut.app.mdm.WhatsAppPolicy.Decision,
        isFocused: Boolean = true
    ) {
        val now = SystemClock.elapsedRealtime()
        if (waBlockInProgress || now < waBackoffUntil) return
        waBlockInProgress = true

        val tipoLabel = when (decision.action) {
            org.nivut.app.mdm.WhatsAppPolicy.Action.BLOCK_CHANNEL -> getString(org.nivut.app.R.string.wa_type_channel)
            else -> getString(org.nivut.app.R.string.wa_type_status)
        }
        val detail = activityClass?.substringAfterLast('.')?.takeIf { it.isNotEmpty() } ?: tipoLabel
        Layer3Audit.anotar(
            applicationContext, "whatsapp", pkg, detail,
            "restricted WhatsApp section ($tipoLabel · ${decision.reason})", true
        )
        mainHandler.post {
            org.nivut.app.util.Safe.guard("a11y.waToast") {
                Toast.makeText(
                    applicationContext,
                    getString(org.nivut.app.R.string.toast_whatsapp_blocked, tipoLabel),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        if (!isFocused) {
            performGlobalAction(GLOBAL_ACTION_HOME)
            waFailedBounces = 0
            waBackoffUntil = now + 2_500L
            waBlockInProgress = false
            return
        }
        performGlobalAction(GLOBAL_ACTION_BACK)

        mainHandler.postDelayed({
            try {
                org.nivut.app.util.Safe.guard("a11y.waPostBack") {
                    val f = flags()
                    val postMatch = findWindowRootForPackages(setOf(PKG_WHATSAPP, PKG_WHATSAPP_BUSINESS))
                    var postFocused = true
                    val stillBlocked = if (postMatch == null) {
                        false
                    } else {
                        val currentRoot = postMatch.first
                        postFocused = postMatch.second
                        try {
                            val currentPkg = currentRoot.packageName?.toString() ?: ""
                            if (currentPkg != PKG_WHATSAPP && currentPkg != PKG_WHATSAPP_BUSINESS) {
                                false
                            } else {
                                val currentCls = lastWaWindowClassName
                                val snap = buildWhatsAppSnapshot(currentRoot, currentCls)
                                val postDec = org.nivut.app.mdm.WhatsAppPolicy.evaluate(
                                    snap, f.waStatus, f.waChannels
                                )
                                postDec.action == org.nivut.app.mdm.WhatsAppPolicy.Action.BLOCK_STATUS ||
                                    postDec.action == org.nivut.app.mdm.WhatsAppPolicy.Action.BLOCK_CHANNEL
                            }
                        } finally {
                            currentRoot.recycle()
                        }
                    }

                    if (stillBlocked) {
                        waFailedBounces++
                        if (!postFocused || waFailedBounces >= 2) {
                            performGlobalAction(GLOBAL_ACTION_HOME)
                            waFailedBounces = 0
                            waBackoffUntil = SystemClock.elapsedRealtime() + 2_500L
                        } else if (waFailedBounces == 1) {
                            performGlobalAction(GLOBAL_ACTION_BACK)
                        }
                    } else {
                        waFailedBounces = 0
                    }
                }
            } finally {
                waBlockInProgress = false
            }
        }, 500)
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Text helpers: delegate to `util/TextMatch` (pure, a single copy of the algorithm). Used by
    // the WhatsApp tabs and the Accessibility menu bounce.
    // ──────────────────────────────────────────────────────────────────────────

    /** Coincidencia por palabra completa. Ver `TextMatch`. */
    private fun containsWholeWord(haystack: String, word: String): Boolean =
        org.nivut.app.util.TextMatch.contienePalabraCompleta(haystack, word)

    /** Lowercase without accents, in a single pass. See `TextMatch`. */
    private fun foldAccents(cs: CharSequence): String =
        org.nivut.app.util.TextMatch.plegarAcentos(cs)

    // ──────────────────────────────────────────────
    // Gemini block in Google Messages (layer 3)
    // ──────────────────────────────────────────────
    private var geminiBlockInProgress = false
    private var geminiFailedBounces = 0
    private var geminiBackoffUntil = 0L
    private var lastGeminiMessagingWindowClass: String? = null
    private val GEMINI_BACKOFF_MS = 2500L

    private val geminiMessagesScanRunnable = Runnable {
        // Main thread: an exception here used to kill the process while the service was bound.
        org.nivut.app.util.Safe.guard("a11y.geminiMessagesScan") {
            scanForGeminiMessages()
        }
    }

    private fun handleGeminiMessagesBlocking(eventType: Int) {
        if (eventType == android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            eventType == android.view.accessibility.AccessibilityEvent.TYPE_VIEW_SELECTED) {
            mainHandler.removeCallbacks(geminiMessagesScanRunnable)
            scanForGeminiMessages()
        }
        if (eventType == android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            mainHandler.removeCallbacks(geminiMessagesScanRunnable)
            mainHandler.postDelayed(geminiMessagesScanRunnable, 300)
        }
    }

    private fun scanForGeminiMessages() {
        val now = SystemClock.elapsedRealtime()
        if (geminiBlockInProgress || now < geminiBackoffUntil) return
        val match = findWindowRootForPackages(setOf(org.nivut.app.mdm.GeminiMessagesPolicy.PKG_MESSAGING)) ?: return
        val root = match.first
        val isFocused = match.second
        val retrato = try {
            val rootPkg = root.packageName?.toString() ?: ""
            if (rootPkg == org.nivut.app.mdm.GeminiMessagesPolicy.PKG_MESSAGING) {
                buildGeminiRetrato(root)
            } else {
                null
            }
        } finally {
            root.recycle()
        } ?: return

        val veredicto = org.nivut.app.mdm.GeminiMessagesPolicy.evaluar(retrato)
        if (veredicto == org.nivut.app.mdm.GeminiMessagesPolicy.Veredicto.GEMINI) {
            triggerGeminiMessagesBlock(
                org.nivut.app.mdm.GeminiMessagesPolicy.motivo(retrato),
                retrato.isConversationScreen,
                isFocused
            )
        }
    }

    private fun triggerGeminiMessagesBlock(
        motivo: String,
        isConversation: Boolean,
        isFocused: Boolean = true
    ) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (geminiBlockInProgress || now < geminiBackoffUntil) return
        geminiBlockInProgress = true

        val windowTag = lastGeminiMessagingWindowClass
            ?: if (isConversation) "ConversationActivity" else "GeminiOnboarding"
        android.util.Log.w(TAG, "🚫 Gemini in Google Messages: bouncing ($windowTag) — $motivo")
        org.nivut.app.mdm.Layer3Audit.anotar(
            applicationContext, "gemini-mensajes", org.nivut.app.mdm.GeminiMessagesPolicy.PKG_MESSAGING,
            windowTag, motivo, true
        )
        mainHandler.post {
            org.nivut.app.util.Safe.guard("a11y.geminiToast") {
                android.widget.Toast.makeText(
                    applicationContext,
                    getString(org.nivut.app.R.string.toast_gemini_blocked),
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
        }
        if (!isFocused) {
            android.util.Log.w(TAG, "🏠 Gemini in an unfocused window, forcing HOME directly")
            performGlobalAction(GLOBAL_ACTION_HOME)
            geminiFailedBounces = 0
            geminiBackoffUntil = now + GEMINI_BACKOFF_MS
            geminiBlockInProgress = false
            return
        }
        performGlobalAction(GLOBAL_ACTION_BACK)

        mainHandler.postDelayed({
            try {
                org.nivut.app.util.Safe.guard("a11y.geminiMessagesVerify") {
                    val postMatch = findWindowRootForPackages(setOf(org.nivut.app.mdm.GeminiMessagesPolicy.PKG_MESSAGING))
                    var postFocused = true
                    val stillGemini = if (postMatch == null) {
                        false
                    } else {
                        val current = postMatch.first
                        postFocused = postMatch.second
                        try {
                            val pkg = current.packageName?.toString() ?: ""
                            pkg == org.nivut.app.mdm.GeminiMessagesPolicy.PKG_MESSAGING &&
                                org.nivut.app.mdm.GeminiMessagesPolicy.evaluar(buildGeminiRetrato(current)) ==
                                    org.nivut.app.mdm.GeminiMessagesPolicy.Veredicto.GEMINI
                        } finally {
                            current.recycle()
                        }
                    }

                    if (stillGemini) {
                        geminiFailedBounces++
                        if (!postFocused || geminiFailedBounces >= 2) {
                            android.util.Log.w(TAG, "🏠 Gemini in Messages persists, forcing HOME")
                            performGlobalAction(GLOBAL_ACTION_HOME)
                            geminiFailedBounces = 0
                            geminiBackoffUntil = android.os.SystemClock.elapsedRealtime() + GEMINI_BACKOFF_MS
                        } else if (geminiFailedBounces == 1) {
                            performGlobalAction(GLOBAL_ACTION_BACK)
                        }
                    } else {
                        geminiFailedBounces = 0
                    }
                }
            } finally {
                geminiBlockInProgress = false
            }
        }, 700)
    }

    private class GeminiRetratoState {
        var isInbox = false
        var isSettings = false
        var isAppWelcomeOrSignIn = false
        var isSystemOrDeleteDialog = false
        var isConversation = false
        var title: String? = null
        var hint: String? = null
        var hasCallButtons = false
        var hasWelcomeTitle = false
        var hasPrivacyDisclaimer = false
        var hasConsentButton = false
        var hasPenpalViewId = false
        var rootTop = 0
        var topBarMaxY = 0
        var composeMinY = 0
        var remainingBudget = MAX_NODES_PER_SCAN
        val tempRect = android.graphics.Rect()
    }

    private fun buildGeminiRetrato(root: android.view.accessibility.AccessibilityNodeInfo): org.nivut.app.mdm.GeminiMessagesPolicy.Retrato {
        val estado = GeminiRetratoState()
        val clsLower = lastGeminiMessagingWindowClass?.lowercase() ?: ""
        if (clsLower.contains("settingsactivity") || clsLower.contains("geminisettingsactivity")) {
            estado.isSettings = true
        }
        if (org.nivut.app.mdm.GeminiMessagesPolicy.esPantallaBienvenidaAppMensajes(
                null, null, lastGeminiMessagingWindowClass
            )
        ) {
            estado.isAppWelcomeOrSignIn = true
        }
        if (org.nivut.app.mdm.GeminiMessagesPolicy.esDialogoSistemaOBorrado(
                null, lastGeminiMessagingWindowClass
            )
        ) {
            estado.isSystemOrDeleteDialog = true
        }
        root.getBoundsInScreen(estado.tempRect)
        val dm = resources.displayMetrics
        val density = dm.density.coerceAtLeast(1f)
        val fallbackHeight = dm.heightPixels.coerceAtLeast(1)
        val winTop = if (!estado.tempRect.isEmpty) estado.tempRect.top else 0
        val winHeight = if (estado.tempRect.height() > 0) estado.tempRect.height() else fallbackHeight
        val maxToolbarPx = (130f * density).toInt()
        val fracToolbarPx = (winHeight * 0.22f).toInt()
        estado.rootTop = winTop
        estado.topBarMaxY = winTop + minOf(maxToolbarPx, fracToolbarPx).coerceAtLeast((88f * density).toInt())
        estado.composeMinY = winTop + (winHeight * 0.25f).toInt()

        scanGeminiNode(root, 0, estado, insideMessageBubble = false, insideEditableBox = false)
        return org.nivut.app.mdm.GeminiMessagesPolicy.Retrato(
            packageName = org.nivut.app.mdm.GeminiMessagesPolicy.PKG_MESSAGING,
            isInboxScreen = estado.isInbox,
            isSettingsScreen = estado.isSettings,
            isAppWelcomeOrSignInScreen = estado.isAppWelcomeOrSignIn,
            isSystemOrDeleteDialog = estado.isSystemOrDeleteDialog,
            isConversationScreen = estado.isConversation,
            conversationTitle = estado.title,
            composerHint = estado.hint,
            hasCallButtons = estado.hasCallButtons,
            hasWelcomeTitle = estado.hasWelcomeTitle,
            hasPrivacyDisclaimer = estado.hasPrivacyDisclaimer,
            hasConsentButton = estado.hasConsentButton,
            hasPenpalViewId = estado.hasPenpalViewId
        )
    }

    private fun scanGeminiNode(
        node: android.view.accessibility.AccessibilityNodeInfo,
        depth: Int,
        estado: GeminiRetratoState,
        insideMessageBubble: Boolean,
        insideEditableBox: Boolean
    ) {
        if (depth > MAX_TREE_DEPTH) return
        if (estado.remainingBudget-- <= 0) return

        val viewId = node.viewIdResourceName?.lowercase() ?: ""
        node.getBoundsInScreen(estado.tempRect)
        val nodeTop = estado.tempRect.top
        val inTopBar = estado.tempRect.isEmpty || nodeTop <= estado.topBarMaxY
        val inComposeArea = estado.tempRect.isEmpty || nodeTop >= estado.composeMinY

        val isBubbleNode = insideMessageBubble ||
            viewId.contains("message_text") ||
            viewId.contains("message_bubble")

        if (viewId.isNotEmpty()) {
            if (viewId.contains("penpal") || viewId.contains("gemini")) {
                estado.hasPenpalViewId = true
            }
            if (org.nivut.app.mdm.GeminiMessagesPolicy.esMarcadorBandejaPorId(viewId)) {
                estado.isInbox = true
            }
            if (viewId.contains("compose_message_text") || viewId.contains("message_list")) {
                estado.isConversation = true
            }
            if (viewId.contains("conversation_title") && inTopBar && !isBubbleNode) {
                estado.isConversation = true
                val t = node.text?.toString() ?: node.contentDescription?.toString()
                if (!t.isNullOrBlank()) {
                    estado.title = t.trim()
                }
            } else if (viewId.contains("title_container") && inTopBar && !isBubbleNode) {
                val t = node.text?.toString() ?: node.contentDescription?.toString()
                if (!t.isNullOrBlank() && !org.nivut.app.mdm.GeminiMessagesPolicy.esBarraBusquedaBandeja(t.lowercase())) {
                    estado.title = t.trim()
                }
            }
        }

        val className = node.className?.toString() ?: ""
        if (className.endsWith("Switch") || className.endsWith("SwitchCompat") ||
            (node.isCheckable && className.contains("Switch", ignoreCase = true))) {
            estado.isSettings = true
        }

        val desc = node.contentDescription?.toString() ?: ""
        val descLower = desc.lowercase()
        val text = node.text?.toString() ?: ""
        val textLower = text.lowercase()

        if (!isBubbleNode && (
                org.nivut.app.mdm.GeminiMessagesPolicy.esPantallaBienvenidaAppMensajes(viewId, text) ||
                org.nivut.app.mdm.GeminiMessagesPolicy.esPantallaBienvenidaAppMensajes(null, desc)
            )
        ) {
            estado.isAppWelcomeOrSignIn = true
        }
        if (!isBubbleNode && (
                org.nivut.app.mdm.GeminiMessagesPolicy.esDialogoSistemaOBorrado(text) ||
                org.nivut.app.mdm.GeminiMessagesPolicy.esDialogoSistemaOBorrado(desc)
            )
        ) {
            estado.isSystemOrDeleteDialog = true
        }

        // 1. Editable message composer (bottom area only, never the search box or recipient, and
        //    never text typed by the user, to avoid false positives with friends).
        val isSearchOrRecipientInput = viewId.contains("search") ||
            viewId.contains("recipient") ||
            org.nivut.app.mdm.GeminiMessagesPolicy.esBarraBusquedaBandeja(textLower)

        val isComposerInput = !isBubbleNode && !isSearchOrRecipientInput &&
            (viewId.contains("compose_message_text") || (node.isEditable && inComposeArea))

        if (isComposerInput) {
            estado.isConversation = true
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                val h = node.hintText?.toString()
                val resolvedHint = when {
                    !h.isNullOrBlank() -> h
                    node.isShowingHintText && text.isNotBlank() -> text
                    else -> null
                }
                if (!resolvedHint.isNullOrBlank() &&
                    !org.nivut.app.mdm.GeminiMessagesPolicy.esBarraBusquedaBandeja(resolvedHint.lowercase())
                ) {
                    estado.hint = resolvedHint
                }
            }
        }

        // Placeholder hijo dentro del nodo editable (Jetpack Compose BasicTextField decorationBox)
        if (insideEditableBox && !isBubbleNode && text.isNotBlank() &&
            org.nivut.app.mdm.GeminiMessagesPolicy.esFraseComposerGemini(textLower)
        ) {
            estado.hint = text
            estado.isConversation = true
        }

        // 2. Call / video call buttons in the top bar or by explicit viewId
        if (!isBubbleNode) {
            val isCallById = org.nivut.app.mdm.GeminiMessagesPolicy.esBotonLlamadaToolbar(viewId, "")
            val isCallByToolbarDesc = inTopBar && (node.isClickable || descLower.isNotEmpty()) &&
                org.nivut.app.mdm.GeminiMessagesPolicy.esBotonLlamadaToolbar("", descLower)
            if (isCallById || isCallByToolbarDesc) {
                estado.hasCallButtons = true
            }
        }

        // 3. Main inbox and Messages settings signals
        if (!isBubbleNode) {
            val clickableOrFab = node.isClickable || viewId.contains("fab")
            if (clickableOrFab && (
                    org.nivut.app.mdm.GeminiMessagesPolicy.esFabIniciarChat(textLower) ||
                        org.nivut.app.mdm.GeminiMessagesPolicy.esFabIniciarChat(descLower)
                )
            ) {
                estado.isInbox = true
            }
            if (inTopBar && (
                    org.nivut.app.mdm.GeminiMessagesPolicy.esBarraBusquedaBandeja(textLower) ||
                        org.nivut.app.mdm.GeminiMessagesPolicy.esBarraBusquedaBandeja(descLower)
                )
            ) {
                estado.isInbox = true
            }
            if (org.nivut.app.mdm.GeminiMessagesPolicy.esMarcadorAjustes(textLower) ||
                org.nivut.app.mdm.GeminiMessagesPolicy.esMarcadorAjustes(descLower)
            ) {
                estado.isSettings = true
            }
        }

        // 4. TopBar title, welcome, disclaimer and consent (NEVER inside chat bubbles)
        if (!isBubbleNode && text.isNotBlank()) {
            if (inTopBar && !isSearchOrRecipientInput &&
                org.nivut.app.mdm.GeminiMessagesPolicy.esTituloTopBarCandidato(text) &&
                (estado.title == null || org.nivut.app.mdm.GeminiMessagesPolicy.esTituloGemini(textLower))
            ) {
                estado.title = text.trim()
            }
            if (org.nivut.app.mdm.GeminiMessagesPolicy.esBienvenidaGemini(textLower)) {
                estado.hasWelcomeTitle = true
            }
            if (org.nivut.app.mdm.GeminiMessagesPolicy.esDisclaimerGemini(textLower)) {
                estado.hasPrivacyDisclaimer = true
            }
            if (node.isClickable &&
                org.nivut.app.mdm.GeminiMessagesPolicy.esBotonConsentimientoGemini(textLower)
            ) {
                estado.hasConsentButton = true
            }
        } else if (!isBubbleNode && node.isClickable && descLower.isNotEmpty() &&
            org.nivut.app.mdm.GeminiMessagesPolicy.esBotonConsentimientoGemini(descLower)
        ) {
            estado.hasConsentButton = true
        }

        val isConversationCtx = estado.isConversation ||
            (lastGeminiMessagingWindowClass?.contains("conversation", ignoreCase = true) == true)
        val isScrollableMessageList = viewId.contains("message_list") ||
            (!estado.isInbox && isConversationCtx && !inTopBar && !isSearchOrRecipientInput &&
                !viewId.contains("conversation_list") && !viewId.contains("settings") &&
                (node.isScrollable || className.endsWith("RecyclerView") || className.endsWith("ListView")))

        val childCount = node.childCount
        val nextInsideEditable = insideEditableBox || isComposerInput
        val nextInsideBubble = isBubbleNode || isScrollableMessageList
        for (i in 0 until childCount) {
            val child = node.getChild(i) ?: continue
            try {
                scanGeminiNode(child, depth + 1, estado, nextInsideBubble, nextInsideEditable)
            } finally {
                child.recycle()
            }
        }
    }

    // ──────────────────────────────────────────────
    // Google Play update flow automation
    //
    // Design notes (what was wrong before, and why the app did not update and the black screen
    // did not go away):
    //
    //  1. Button matching used `contains` on very short words ("ok", "yes", "open", "install") and
    //     accepted ANY node with text, clickable or not. On a Play Store screen that matches dozens
    //     of non-button nodes: the service climbed to the first clickable parent and clicked at
    //     random. "Installing" contains "install", so while downloading it kept "clicking Update"
    //     on the progress row, where Play Store puts the cancel-download button. Matching is now by
    //     exact EQUALITY against closed lists, with accents normalized.
    //
    //  2. There was no "already downloading" detection: it kept clicking over the progress. Now, if
    //     progress is detected, the loop touches nothing and only reports the stage.
    //
    //  3. The only way to finish was step C ("Open" appears and there is no "Update"). If Play Store
    //     showed anything else (an error, a sign-in request, a blank screen) it never finished and
    //     the overlay stayed until the 10-minute watchdog. Now there are three more exits: the
    //     package versionCode changed (the most reliable signal of all), the UPDATE_STALL_MS stall
    //     brake, and the Cancel button.
    // ──────────────────────────────────────────────

    private var updateSessionPkg: String? = null
    private var updateSessionStartTime = 0L
    private var updateSessionTreeSeenAt = 0L
    private var updateSessionLastClickAt = 0L
    private var updateSessionCandidatesTried = 0
    private var updateSessionDismissalsCount = 0
    private val updateSessionTriedKeys = HashSet<String>(8)
    private var lastStoreRelaunchAt = 0L
    /** First time the page had drawn content (not a blank screen). */
    private var updateSessionRenderedAt = 0L
    private var updateSessionScrolls = 0
    private var updateSessionLastScrollAt = 0L
    /** Since when the flow has been waiting with the phone locked (0 = not waiting). */
    private var updateSessionLockedSince = 0L
    /** Since when Google Play shows the download with no install session and not advancing. */
    private var updateSessionQueuedSince = 0L
    private var updateSessionBandPct = -1
    /** The numbers on screen the last time the download "moved". */
    private var updateSessionProgressSig = ""
    /** Since when Google Play shows "Waiting for Wi-Fi" without it clearing (0 = not shown). */
    private var updateSessionWaitNetSince = 0L
    private var updateSessionRelaunches = 0
    /** CONSECUTIVE times Google Play was opened without ever seeing its page drawn. */
    private var updateSessionStoreMisses = 0
    /** It was reopened (and so uncovered) since the last measurement. */
    private var updateSessionRelaunchedSinceCheck = false
    /** Times it was found blocked again after being uncovered. */
    private var updateSessionReblocks = 0
    private var updateSessionLastBlock: String? = null
    private var updateSessionLastFront: String? = null
    /** The last measured reason why Google Play does not show up, for the timeout close. */
    private var updateSessionAbsenceWhy: String? = null
    /** Home screen package, to name it in the log. Looked up once. */
    private var homePackageCache: String? = null

    /** Invalidates the flags snapshot. Used by UpdateFlowManager on start/finish. */
    fun invalidateFlagsCache() {
        cachedFlags = null
    }

    fun resetUpdateSession() {
        mainHandler.removeCallbacks(playUpdateScanRunnable)
        pendingPlayUpdatePkg = null
        updateSessionPkg = null
        updateSessionStartTime = 0L
        updateSessionTreeSeenAt = 0L
        updateSessionLastClickAt = 0L
        updateSessionCandidatesTried = 0
        updateSessionDismissalsCount = 0
        updateSessionTriedKeys.clear()
        lastStoreRelaunchAt = 0L
        updateSessionRenderedAt = 0L
        updateSessionScrolls = 0
        updateSessionLastScrollAt = 0L
        updateSessionLockedSince = 0L
        updateSessionQueuedSince = 0L
        updateSessionBandPct = -1
        updateSessionProgressSig = ""
        updateSessionWaitNetSince = 0L
        updateSessionRelaunches = 0
        updateSessionStoreMisses = 0
        updateSessionRelaunchedSinceCheck = false
        updateSessionReblocks = 0
        updateSessionLastBlock = null
        updateSessionLastFront = null
        updateSessionAbsenceWhy = null
        releaseUpdateWakeLock()
    }

    /** A node's text for the log ("Update", "Actualizar"...), short. */
    private fun nodeLabel(node: AccessibilityNodeInfo?): String =
        PlayButtonFinder.describeNode(node)

    /**
     * Records in the update log that Play Store was reopened, without flooding it: the first time
     * and then one in five. Each relaunch is a clue ("the user left", "Play Store did not show
     * up") that used to be recorded nowhere.
     */
    private fun noteStoreRelaunch(motivo: String) {
        updateSessionRelaunches++
        if (updateSessionRelaunches == 1 || updateSessionRelaunches % 5 == 0) {
            UpdateFlowManager.step(
                applicationContext, UpdateStepLog.ACT,
                getString(org.nivut.app.R.string.upd_step_relaunch, motivo, updateSessionRelaunches)
            )
        }
    }

    /**
     * Reopens the page in Google Play if the corresponding wait has passed. The wait is short if
     * Google Play had been seen (the user tapped Home) and grows while it fails to appear
     * (UpdateRoutePlanner.storeRelaunchGapMs): opening it every 1.5 s on a Play Store that
     * something closes instantly was a close loop.
     *
     * @return true if it opened it.
     */
    private fun relaunchStoreIfDue(ctx: Context, updatingPkg: String, now: Long, motivo: String): Boolean {
        val espera = org.nivut.app.mdm.UpdateRoutePlanner.storeRelaunchGapMs(updateSessionStoreMisses)
        if (lastStoreRelaunchAt != 0L && now - lastStoreRelaunchAt <= espera) return false
        lastStoreRelaunchAt = now
        updateSessionStoreMisses++
        updateSessionRelaunchedSinceCheck = true
        noteStoreRelaunch(motivo)
        UpdateFlowManager.openStore(ctx, updatingPkg)
        return true
    }

    /**
     * Which app is in front, looking at windows from top to bottom. Our own black screen
     * (accessibility overlay), the keyboard, the split-screen divider and the system bars are
     * skipped. Returns the package and whether it is a SYSTEM window (a dialog such as "Google
     * Play Store stopped" belongs to package "android"), or null.
     */
    private fun describeFrontApp(): Pair<String, Boolean>? {
        try {
            for (w in windows) {
                val tipo = w.type
                if (tipo == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ||
                    tipo == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                    tipo == AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER
                ) continue
                val wRoot = w.root ?: continue
                val pkg = try {
                    wRoot.packageName?.toString()
                } finally {
                    wRoot.recycle()
                } ?: continue
                val esSistema = tipo == AccessibilityWindowInfo.TYPE_SYSTEM
                if (esSistema && pkg == "com.android.systemui") continue   // status and navigation bars
                return pkg to esSistema
            }
        } catch (e: Exception) {
            // continue to the path below
        }
        val activeRoot = try { rootInActiveWindow } catch (e: Exception) { null } ?: return null
        val pkg = try {
            activeRoot.packageName?.toString()
        } finally {
            activeRoot.recycle()
        }
        return pkg?.let { it to false }
    }

    private fun isLauncherPackage(pkg: String): Boolean {
        val home = homePackageCache ?: try {
            val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            packageManager.resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
        } catch (_: Exception) {
            null
        }?.also { homePackageCache = it }
        return !home.isNullOrEmpty() && pkg == home
    }

    /** "the home screen", "a system dialog", "'WhatsApp' (com.whatsapp)"... for the log. */
    private fun frenteTexto(ctx: Context, pkg: String, esSistema: Boolean): String {
        if (pkg == NIVUT_PKG) return getString(org.nivut.app.R.string.upd_front_nivut)
        if (pkg == "android" || (esSistema && pkg != PKG_PLAY_STORE)) {
            return getString(org.nivut.app.R.string.upd_front_system_dialog)
        }
        val home = homePackageCache ?: try {
            val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            packageManager.resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
        } catch (e: Exception) {
            null
        }?.also { homePackageCache = it }
        if (pkg == home) return getString(org.nivut.app.R.string.upd_front_home)
        return "«${UpdateFlowManager.appLabel(ctx, pkg)}» ($pkg)"
    }

    /**
     * Google Play does not show up: why? What can be measured (hidden, suspended, blocked by
     * kiosk) is measured and reported, instead of reopening it blindly. If something blocks it
     * again every time it is uncovered, the flow closes right away with that reason instead of
     * looping for 75 s and ending in "Google Play did not open".
     *
     * @return true if it closed the flow.
     */
    private fun diagnoseMissingStore(ctx: Context, updatingPkg: String): Boolean {
        val st = UpdateFlowManager.playStoreState(ctx)
        val bloqueoDiag = org.nivut.app.mdm.UpdateRoutePlanner.playStoreBlockReason(
            st.hidden, st.suspended, st.lockTaskBlocks
        )
        val bloqueo: String? = if (bloqueoDiag == null) null else buildList {
            if (st.hidden) add(getString(org.nivut.app.R.string.upd_block_hidden))
            if (st.suspended) add(getString(org.nivut.app.R.string.upd_block_suspended))
            if (st.lockTaskBlocks) add(getString(org.nivut.app.R.string.upd_block_kiosk))
        }.joinToString(", ")
        val despuesDeDestaparla = updateSessionRelaunchedSinceCheck
        updateSessionRelaunchedSinceCheck = false
        if (bloqueo != null) {
            if (despuesDeDestaparla) updateSessionReblocks++
            if (bloqueo != updateSessionLastBlock || despuesDeDestaparla) {
                updateSessionLastBlock = bloqueo
                UpdateFlowManager.step(
                    ctx, UpdateStepLog.WARN,
                    if (despuesDeDestaparla) {
                        getString(org.nivut.app.R.string.upd_step_block_again, bloqueo, updateSessionReblocks)
                    } else {
                        getString(org.nivut.app.R.string.upd_step_block_first, bloqueo)
                    }
                )
            }
            if (st.lockTaskBlocks) UpdateFlowManager.refreshKioskForUpdate(ctx)
            updateSessionAbsenceWhy = getString(org.nivut.app.R.string.upd_play_state, bloqueo)
            if (updateSessionReblocks >= org.nivut.app.mdm.UpdateRoutePlanner.MAX_STORE_REBLOCKS) {
                val label = UpdateFlowManager.appLabel(ctx, updatingPkg)
                finishUpdateWithBestReason(
                    ctx, updatingPkg, null,
                    UpdateFlowManager.RESULT_STORE_ERROR,
                    getString(org.nivut.app.R.string.upd_err_play_reblocked, label, bloqueo),
                    "Google Play ($bloqueoDiag) again $updateSessionReblocks times after being uncovered"
                )
                return true
            }
        } else {
            updateSessionLastBlock = null
        }

        val frente = describeFrontApp()
        if (frente != null) {
            val texto = frenteTexto(ctx, frente.first, frente.second)
            if (frente.first != updateSessionLastFront) {
                updateSessionLastFront = frente.first
                UpdateFlowManager.step(
                    ctx, UpdateStepLog.INFO,
                    getString(org.nivut.app.R.string.upd_step_play_not_visible, texto)
                )
            }
            if (bloqueo == null) updateSessionAbsenceWhy = getString(org.nivut.app.R.string.upd_absence_front, texto)
        }
        return false
    }

    /**
     * Stable node signature across scans. AccessibilityNodeInfo objects are recreated on every
     * scan, so comparing by identity cannot tell whether a candidate was already tried.
     */
    private fun candidateKey(c: PlayButtonFinder.Candidate): String {
        val id = c.node.viewIdResourceName ?: ""
        val txt = PlayButtonFinder.describeNode(c.node)
        return "$id|${c.top}|${c.left}|$txt"
    }

    /**
     * Finds the Play Store window among all the interactive ones. `rootInActiveWindow` alone does
     * not work: with the accessibility overlay on top it may return null or the overlay's tree
     * instead of the store's.
     */
    private fun findPlayStoreRoot(): AccessibilityNodeInfo? {
        try {
            for (window in windows) {
                val windowRoot = window.root ?: continue
                if (windowRoot.packageName?.toString() == PKG_PLAY_STORE) return windowRoot
                windowRoot.recycle()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error looking for the Play Store window: ${e.message}")
        }
        val root = try { rootInActiveWindow } catch (_: Exception) { null } ?: return null
        if (root.packageName?.toString() == PKG_PLAY_STORE) return root
        root.recycle()
        return null
    }

    /**
     * Real size of the Play Store window.
     *
     * The service's own `resources.displayMetrics` is not reliable: from a Service it does not
     * always reflect the usable area, and on odd screens (a 2.8" flip, split screen) it may have
     * nothing to do with the window being scanned. Node coordinates come from
     * `getBoundsInScreen`, so the right thing is to measure against the window itself.
     */
    private val storeBoundsRect = Rect()
    private fun playStoreBounds(root: AccessibilityNodeInfo): Pair<Int, Int> {
        try {
            root.getBoundsInScreen(storeBoundsRect)
            val w = storeBoundsRect.width()
            val h = storeBoundsRect.height()
            // An absurd size (0, or a strip) means the root node does not represent the window: fall back
            // to the system metrics.
            if (w > 100 && h > 100) return w to h
        } catch (e: Exception) {
            // continue to the path below
        }
        val dm = resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    /**
     * Translates what was recognized on screen into a result with a reason. Returns null if there
     * is nothing abnormal to report.
     *
     * Before this, any of these screens fell into the same "no button recognized" bag and the flow
     * closed with RESULT_UP_TO_DATE, i.e. reporting the app was already up to date. That is the
     * worst way this flow can fail, because it sends the owner looking for the problem elsewhere.
     */
    private fun diagnosisResult(
        ctx: Context,
        updatingPkg: String,
        diagnosis: PlayButtonFinder.Diagnosis,
        evidence: String?
    ): Triple<String, String, String>? {
        val label = UpdateFlowManager.appLabel(ctx, updatingPkg)
        // The same flow also installs (Play store): install and update texts differ.
        val install = UpdateFlowManager.isInstallMode(ctx)
        val ev = if (evidence.isNullOrBlank()) "" else " [$evidence]"
        return when (diagnosis) {
            PlayButtonFinder.Diagnosis.NO_SPACE -> {
                val space = UpdateFlowManager.checkSpace(ctx, updatingPkg)
                val libres = if (space.freeMb == Long.MAX_VALUE) "?" else space.freeMb.toString()
                Triple(
                    UpdateFlowManager.RESULT_NO_SPACE,
                    getString(
                        if (install) org.nivut.app.R.string.upd_diag_no_space_install
                        else org.nivut.app.R.string.upd_diag_no_space_update,
                        label, libres
                    ),
                    "Play Store reported lack of space (free=${libres}MB)$ev"
                )
            }
            PlayButtonFinder.Diagnosis.NEED_SIGN_IN -> Triple(
                UpdateFlowManager.RESULT_NEEDS_ACCOUNT,
                getString(
                    if (install) org.nivut.app.R.string.upd_diag_sign_in_install
                    else org.nivut.app.R.string.upd_diag_sign_in_update
                ),
                "Play Store asked to sign in$ev"
            )
            PlayButtonFinder.Diagnosis.NOT_COMPATIBLE -> Triple(
                UpdateFlowManager.RESULT_NOT_AVAILABLE,
                getString(org.nivut.app.R.string.upd_diag_not_compatible, label),
                "Play Store reported incompatibility$ev"
            )
            PlayButtonFinder.Diagnosis.NOT_FOUND -> Triple(
                UpdateFlowManager.RESULT_NOT_AVAILABLE,
                getString(org.nivut.app.R.string.upd_diag_not_found, label),
                "App page does not exist in Play Store$ev"
            )
            PlayButtonFinder.Diagnosis.NETWORK_ERROR -> Triple(
                UpdateFlowManager.RESULT_STORE_ERROR,
                getString(org.nivut.app.R.string.upd_diag_network),
                "Play Store reported a network error$ev"
            )
            PlayButtonFinder.Diagnosis.WAITING_NETWORK -> Triple(
                UpdateFlowManager.RESULT_STORE_ERROR,
                getString(org.nivut.app.R.string.upd_diag_wifi),
                "Download waiting for Wi-Fi$ev"
            )
            PlayButtonFinder.Diagnosis.STORE_ERROR -> Triple(
                UpdateFlowManager.RESULT_STORE_ERROR,
                getString(org.nivut.app.R.string.upd_result_store_error),
                "Play Store error$ev"
            )
            PlayButtonFinder.Diagnosis.NONE -> null
        }
    }

    /**
     * Closes the flow with the best available explanation. Order matters: space is measured
     * BEFORE believing the screen, because measuring is conclusive and reading the screen is a
     * heuristic.
     */
    private fun finishUpdateWithBestReason(
        ctx: Context,
        updatingPkg: String,
        scan: PlayButtonFinder.Result?,
        fallbackResult: String,
        fallbackMessage: String,
        fallbackReason: String
    ) {
        val label = UpdateFlowManager.appLabel(ctx, updatingPkg)

        // 1. Hard measurement: is there enough space? It is the confirmed cause on a real device and
        //    the only one that can be stated without reading the screen.
        val space = UpdateFlowManager.checkSpace(ctx, updatingPkg)
        if (!space.ok) {
            UpdateFlowManager.setStage(ctx, UpdateFlowManager.STAGE_FINISHING)
            UpdateFlowManager.finish(
                ctx, UpdateFlowManager.RESULT_NO_SPACE,
                getString(
                    if (UpdateFlowManager.isInstallMode(ctx)) org.nivut.app.R.string.upd_diag_no_space_measured_install
                    else org.nivut.app.R.string.upd_diag_no_space_measured_update,
                    label, space.freeMb, space.neededMb
                ),
                "Insufficient space measured on close: free=${space.freeMb}MB, needed=${space.neededMb}MB"
            )
            return
        }

        // 2. What the Play Store screen said.
        val diag = scan?.let { diagnosisResult(ctx, updatingPkg, it.diagnosis, it.diagnosisEvidence) }
        if (diag != null) {
            UpdateFlowManager.setStage(ctx, UpdateFlowManager.STAGE_FINISHING)
            UpdateFlowManager.finish(ctx, diag.first, diag.second, diag.third)
            return
        }

        // 3. Whatever is left. The seen labels are attached, which allows diagnosing the device
        //    without needing an ADB session.
        val labels = scan?.debugLabels.orEmpty()
        val reason = if (labels.isEmpty()) fallbackReason
        else "$fallbackReason | buttons seen: ${labels.joinToString(" · ").take(200)}"
        UpdateFlowManager.setStage(ctx, UpdateFlowManager.STAGE_FINISHING)
        UpdateFlowManager.finish(ctx, fallbackResult, fallbackMessage, reason)
    }

    /**
     * One cycle of the flow. Called by the tick every UPDATE_TICK_MS and also on every Play Store
     * accessibility event (the event is an extra alarm clock, not the only source: that was the bug).
     */
    private fun scanAndAct(updatingPkg: String) {
        val ctx = applicationContext
        val now = SystemClock.elapsedRealtime()

        if (updateSessionPkg != updatingPkg) {
            resetUpdateSession()
            updateSessionPkg = updatingPkg
            updateSessionStartTime = now
        }

        UpdateFlowManager.showOverlay(
            ctx, updatingPkg,
            UpdateFlowManager.currentStage(ctx)
        )

        // ── 1. Already installed? Conclusive signal, does not depend on the screen ──
        if (UpdateFlowManager.targetAlreadyUpdated(ctx)) {
            UpdateFlowManager.setStage(ctx, UpdateFlowManager.STAGE_FINISHING,
                getString(
                    if (UpdateFlowManager.isInstallMode(ctx)) org.nivut.app.R.string.upd_done_install
                    else org.nivut.app.R.string.upd_done_update
                ))
            UpdateFlowManager.finish(ctx, UpdateFlowManager.RESULT_UPDATED, null)
            return
        }

        // ── 2. Is Play Store already downloading? (through PackageInstaller) ──
        //
        // This block used to `return` as soon as `sawSession` was true, and `sawSession` never goes
        // back to false. So if Play Store created the session and the system then aborted it (lack of
        // space is the classic cause), the cycle exited here on EVERY tick, showing "Downloading..."
        // forever. The stall brake of step 7 further down in this function was never reached. The only
        // exit was the 10-minute watchdog, with a generic message.
        //
        // Now the "downloading" state has its own clock, and cannot stay there without advancing.
        val livePct = PlayUpdateSessionWatcher.currentProgressFor(ctx, updatingPkg)
        val pct = if (livePct >= 0) livePct else PlayUpdateSessionWatcher.lastProgress
        if (pct >= 0 || PlayUpdateSessionWatcher.sawSession) {
            val sessionAlive = livePct >= 0 ||
                PlayUpdateSessionWatcher.hasActiveSessionFor(ctx, updatingPkg)
            val failedAt = PlayUpdateSessionWatcher.sessionFailedAt

            // (a) The system aborted the session and no other is alive. A few seconds of grace are given
            //     because Play Store splits big downloads into several sessions and discards the
            //     intermediate ones.
            if (failedAt > 0L && !sessionAlive && now - failedAt > 6_000L) {
                Log.w(TAG, "Install session aborted with no replacement for $updatingPkg")
                val diagScan = safeScanPlayStore()
                try {
                    finishUpdateWithBestReason(
                        ctx, updatingPkg, diagScan,
                        UpdateFlowManager.RESULT_ERROR,
                        getString(org.nivut.app.R.string.upd_err_install_interrupted, UpdateFlowManager.appLabel(ctx, updatingPkg)),
                        "PackageInstaller reported onFinished(success=false) and no session is left active"
                    )
                } finally {
                    diagScan?.recycle()
                }
                return
            }

            // (b) It started but does not advance. Covers "waiting for Wi-Fi", "download paused" and the
            //     device that ran out of space midway.
            val lastMove = maxOf(
                PlayUpdateSessionWatcher.lastProgressAt,
                PlayUpdateSessionWatcher.sawSessionAt
            )
            if (lastMove > 0L && now - lastMove > DOWNLOAD_STALL_MS) {
                Log.w(TAG, "Download without progress for ${(now - lastMove) / 1000}s for $updatingPkg")
                val diagScan = safeScanPlayStore()
                try {
                    finishUpdateWithBestReason(
                        ctx, updatingPkg, diagScan,
                        UpdateFlowManager.RESULT_ERROR,
                        getString(org.nivut.app.R.string.upd_err_download_stalled, UpdateFlowManager.appLabel(ctx, updatingPkg)),
                        "Download stalled at ${if (pct >= 0) "$pct%" else "no progress"} for ${(now - lastMove) / 1000}s"
                    )
                } finally {
                    diagScan?.recycle()
                }
                return
            }

            val progressText = if (pct >= 0) getString(org.nivut.app.R.string.upd_downloading_pct, pct) else
                (UpdateFlowManager.currentDetail(ctx)
                    ?: getString(
                        if (UpdateFlowManager.isInstallMode(ctx)) org.nivut.app.R.string.upd_stage_downloading_install
                        else org.nivut.app.R.string.upd_stage_downloading
                    ))
            UpdateFlowManager.setStage(
                ctx, UpdateFlowManager.STAGE_DOWNLOADING, progressText,
                progress = if (pct >= 0) pct else null
            )
            return
        }

        // ── 2-bis. Is the phone locked? ──
        //
        // Everything that follows needs to SEE and TOUCH the Google Play page, and with the lock screen
        // up that is impossible: Play Store sits behind the keyguard. The flow used to cover the screen
        // anyway (the overlay is an accessibility window and sits ABOVE the keyguard and the
        // navigation bar: layer 31 against 17, AOSP WindowManagerPolicy), the user could not unlock,
        // and after 75 s it closed with "Google Play did not open". One cause of "on some phones it
        // does not update": it depended on whether the phone was locked when the request arrived.
        // Now it waits, covering nothing, with a notice on the lock screen, and the wait does not count
        // toward the brakes. A download already started does not go through here: it continues on its
        // own with the phone locked (step 2).
        if (UpdateFlowManager.isKeyguardLocked(ctx)) {
            if (updateSessionLockedSince == 0L) {
                updateSessionLockedSince = now
                val label = UpdateFlowManager.appLabel(ctx, updatingPkg)
                UpdateFlowManager.step(
                    ctx, UpdateStepLog.WARN, getString(org.nivut.app.R.string.upd_step_locked)
                )
                val installing = UpdateFlowManager.isInstallMode(ctx)
                UpdateFlowManager.notifyUser(
                    ctx,
                    getString(
                        if (installing) org.nivut.app.R.string.upd_notif_installing
                        else org.nivut.app.R.string.upd_notif_updating,
                        label
                    ),
                    getString(
                        if (installing) org.nivut.app.R.string.upd_notif_unlock_install
                        else org.nivut.app.R.string.upd_notif_unlock_update,
                        label
                    ),
                    null, ongoing = true
                )
            }
            UpdateFlowManager.setStage(ctx, UpdateFlowManager.STAGE_WAITING_UNLOCK)
            return
        }
        if (updateSessionLockedSince != 0L) {
            val bloqueadoMs = (now - updateSessionLockedSince).coerceAtLeast(0L)
            updateSessionLockedSince = 0L
            updateSessionStartTime += bloqueadoMs
            if (updateSessionTreeSeenAt > 0L) updateSessionTreeSeenAt += bloqueadoMs
            if (updateSessionRenderedAt > 0L) updateSessionRenderedAt += bloqueadoMs
            if (updateSessionQueuedSince > 0L) updateSessionQueuedSince += bloqueadoMs
            UpdateFlowManager.cancelUserNotification(ctx)
            UpdateFlowManager.step(
                ctx, UpdateStepLog.INFO,
                getString(org.nivut.app.R.string.upd_step_unlocked, (bloqueadoMs / 1000).toInt())
            )
            UpdateFlowManager.setStage(
                ctx, UpdateFlowManager.STAGE_WAITING_STORE, getString(org.nivut.app.R.string.upd_stage_waiting_store)
            )
            UpdateFlowManager.showOverlay(ctx, updatingPkg, UpdateFlowManager.STAGE_WAITING_STORE)
            lastStoreRelaunchAt = now
            updateSessionRelaunchedSinceCheck = true
            noteStoreRelaunch(getString(org.nivut.app.R.string.upd_relaunch_unlocked))
            UpdateFlowManager.openStore(ctx, updatingPkg)
            return
        }

        // ── 3. Play Store tree ──
        val root = findPlayStoreRoot()
        if (root == null) {
            UpdateFlowManager.setStage(ctx, UpdateFlowManager.STAGE_WAITING_STORE,
                getString(org.nivut.app.R.string.upd_stage_waiting_store))
            if (now - updateSessionStartTime > 6_000L) {
                // Before reopening it, measure why it is not there (and say so). If something blocks it again
                // every time, this closes the flow with that reason.
                if (diagnoseMissingStore(ctx, updatingPkg)) return
                relaunchStoreIfDue(ctx, updatingPkg, now, getString(org.nivut.app.R.string.upd_relaunch_not_front))
            }
            // If Play Store never shows up, the stall brake must still be able to act. This `return` used
            // to skip it too.
            if (now - updateSessionStartTime > UPDATE_STALL_MS) {
                val porQue = updateSessionAbsenceWhy
                finishUpdateWithBestReason(
                    ctx, updatingPkg, null,
                    UpdateFlowManager.RESULT_STORE_ERROR,
                    if (porQue != null) getString(org.nivut.app.R.string.upd_err_play_not_opened_why, porQue)
                    else getString(org.nivut.app.R.string.upd_err_play_not_opened),
                    "The Play Store window never appeared within ${UPDATE_STALL_MS / 1000}s" +
                        (if (porQue != null) ": $porQue" else "")
                )
            }
            return
        }

        try {
            if (updateSessionTreeSeenAt == 0L) updateSessionTreeSeenAt = now

            // Scan Play Store's node tree, measuring against the real window
            val (screenW, screenH) = playStoreBounds(root)
            val scan = PlayButtonFinder.scan(root, screenW, screenH, resources.displayMetrics.density)
            try {
                UpdateFlowManager.reportDebugLabels(ctx, scan.debugLabels)

                if (scan.rendered && updateSessionRenderedAt == 0L) updateSessionRenderedAt = now
                // With the page drawn, Google Play is really there: the next time it has to be brought back
                // (the user tapped Home) it is fast again.
                if (scan.rendered) {
                    updateSessionStoreMisses = 0
                    updateSessionLastFront = null
                    updateSessionAbsenceWhy = null
                }

                val hasDefiniteUpdate = scan.actions.any { it.score >= PlayButtonFinder.SCORE_WORD - 20 }
                val hasPositionalAction = scan.actions.any {
                    it.score < PlayButtonFinder.SCORE_WORD - 20 && candidateKey(it) !in updateSessionTriedKeys
                }
                val hasOpenButton = scan.opens.isNotEmpty()

                // ── 3-ter. Is Google Play downloading? ──
                //
                // ANY progress bar on screen used to read as "already downloading": nothing was pressed and it
                // waited. But the page has bars that are not downloads (screenshots and the app video while
                // loading, the page itself while drawing), and if one kept spinning the flow showed
                // "Downloading..." without ever pressing "Update", until the 10-minute watchdog.
                //
                // Now: if an "Update" is in view, it is NOT downloading (while downloading, "Cancel" takes its
                // place), and it is pressed. Without "Update", a bar counts as a download after something was
                // pressed, or one in the button row of an already drawn page (Play Store updating the app on
                // its own). And a download that does not advance has its own cap (QUEUED_STALL_MS).
                val progresoDeDescarga = when {
                    !scan.sawProgressBar -> false
                    hasDefiniteUpdate -> false
                    updateSessionCandidatesTried > 0 -> true
                    else -> scan.progressInBand && scan.rendered
                }
                if (progresoDeDescarga) {
                    if (scan.diagnosis == PlayButtonFinder.Diagnosis.WAITING_NETWORK) {
                        // "Waiting for Wi-Fi": it will not start by itself, so it is said now and not in 4 minutes.
                        // But only once it is SUSTAINED for a few seconds: on a network change Google Play makes
                        // "waiting for network" flicker on a download that continues by itself.
                        if (updateSessionWaitNetSince == 0L) {
                            updateSessionWaitNetSince = now
                            UpdateFlowManager.step(
                                ctx, UpdateStepLog.WARN,
                                getString(
                                    org.nivut.app.R.string.upd_step_wait_network,
                                    scan.diagnosisEvidence ?: getString(org.nivut.app.R.string.upd_wait_network_default)
                                )
                            )
                        } else if (now - updateSessionWaitNetSince > WAITING_NETWORK_CONFIRM_MS) {
                            val diag = diagnosisResult(ctx, updatingPkg, scan.diagnosis, scan.diagnosisEvidence)
                            if (diag != null) {
                                UpdateFlowManager.setStage(ctx, UpdateFlowManager.STAGE_FINISHING)
                                UpdateFlowManager.finish(ctx, diag.first, diag.second, diag.third)
                                return
                            }
                        }
                    } else {
                        updateSessionWaitNetSince = 0L
                    }
                    val pctFila = scan.bandProgressPct
                    // The numbers on screen ("12 MB of 30 MB"): some Play Store versions' bar does not report its
                    // value to Accessibility, but the text advances.
                    val numeros = scan.progressSignature
                    var seMovio = false
                    if (updateSessionQueuedSince == 0L) {
                        updateSessionQueuedSince = now
                        updateSessionBandPct = pctFila
                        updateSessionProgressSig = numeros
                        UpdateFlowManager.step(
                            ctx, UpdateStepLog.INFO,
                            if (updateSessionCandidatesTried > 0) getString(org.nivut.app.R.string.upd_step_progress_after_click)
                            else getString(org.nivut.app.R.string.upd_step_play_downloading)
                        )
                    } else if ((pctFila >= 0 && pctFila != updateSessionBandPct) ||
                        (numeros.isNotEmpty() && numeros != updateSessionProgressSig)
                    ) {
                        // It advances (the bar or the numbers): it is a real download, not a stuck queue. If something
                        // on screen changed for another reason it waits too long (up to the watchdog), but a
                        // working download is never cut.
                        updateSessionBandPct = pctFila
                        updateSessionProgressSig = numeros
                        updateSessionQueuedSince = now
                        seMovio = true
                    }
                    if (pctFila >= 0) {
                        UpdateFlowManager.setStage(
                            ctx, UpdateFlowManager.STAGE_DOWNLOADING,
                            getString(org.nivut.app.R.string.upd_downloading_pct, pctFila), progress = pctFila
                        )
                    } else if (seMovio || UpdateFlowManager.currentStage(ctx) == UpdateFlowManager.STAGE_DOWNLOADING) {
                        // It moves but with no readable percentage: say "downloading", not "queued".
                        UpdateFlowManager.setStage(ctx, UpdateFlowManager.STAGE_DOWNLOADING)
                    } else {
                        UpdateFlowManager.setStage(ctx, UpdateFlowManager.STAGE_QUEUED)
                    }
                    if (now - updateSessionQueuedSince > QUEUED_STALL_MS) {
                        val label = UpdateFlowManager.appLabel(ctx, updatingPkg)
                        finishUpdateWithBestReason(
                            ctx, updatingPkg, scan,
                            UpdateFlowManager.RESULT_STORE_ERROR,
                            getString(org.nivut.app.R.string.upd_err_queued_stuck, label),
                            "Progress ${if (pctFila >= 0) "stopped at $pctFila%" else "has no value (queued)"}, no change in " +
                                "the numbers on screen and no install session for ${(now - updateSessionQueuedSince) / 1000}s"
                        )
                    }
                    return
                }
                if (updateSessionQueuedSince != 0L) {
                    updateSessionQueuedSince = 0L
                    updateSessionBandPct = -1
                    updateSessionProgressSig = ""
                }
                updateSessionWaitNetSince = 0L

                // ── 3-bis. Recognized Play Store error screen ──
                //
                // It goes before any click: on the "no space" screen the only big button opens the system
                // storage manager, and pressing it takes the user out of the store with the screen still covered.
                //
                // In an INSTALL, if the page shows a clear "Install" and nothing was pressed yet, a short loose
                // text ("sign in", "not found", "something went wrong") is almost surely another user's review
                // further down the page, not an error screen: a new app shows reviews and an update hardly
                // does. A real error screen does not have the Install button in the header, and what appears
                // AFTER pressing (no space, no account) is still diagnosed the same.
                val fichaNormalConInstalar = UpdateFlowManager.isInstallMode(ctx) &&
                    hasDefiniteUpdate && updateSessionCandidatesTried == 0
                if (scan.diagnosis != PlayButtonFinder.Diagnosis.NONE && !fichaNormalConInstalar) {
                    val diag = diagnosisResult(ctx, updatingPkg, scan.diagnosis, scan.diagnosisEvidence)
                    if (diag != null) {
                        Log.w(TAG, "Play Store: ${scan.diagnosis} for $updatingPkg (${scan.diagnosisEvidence})")
                        UpdateFlowManager.setStage(ctx, UpdateFlowManager.STAGE_FINISHING)
                        UpdateFlowManager.finish(ctx, diag.first, diag.second, diag.third)
                        return
                    }
                }

                val cooledDown = now - updateSessionLastClickAt > CANDIDATE_WAIT_MS
                val renderedFor = if (updateSessionRenderedAt > 0L) now - updateSessionRenderedAt else 0L
                val waitedForCard = now - updateSessionTreeSeenAt
                val sinceLastClick = if (updateSessionLastClickAt > 0L) now - updateSessionLastClickAt else 0L

                val nextStep = PlayButtonFinder.decideNextStep(
                    hasDefiniteAction = hasDefiniteUpdate,
                    hasPositionalAction = hasPositionalAction,
                    hasDialog = scan.dialogs.isNotEmpty(),
                    hasDismissal = scan.dismissals.isNotEmpty(),
                    hasOpen = hasOpenButton,
                    rendered = scan.rendered,
                    hasScrollable = scan.scrollable != null,
                    sawProgress = scan.sawProgressBar,
                    cooledDown = cooledDown,
                    candidatesTried = updateSessionCandidatesTried,
                    maxCandidates = MAX_CANDIDATES,
                    dismissalsCount = updateSessionDismissalsCount,
                    maxDismissals = MAX_DISMISSALS,
                    scrolls = updateSessionScrolls,
                    maxScrolls = MAX_UPDATE_SCROLLS,
                    relaunches = updateSessionRelaunches,
                    maxRelaunches = 3,
                    waitedForCardMs = waitedForCard,
                    renderedForMs = renderedFor,
                    sinceLastClickMs = sinceLastClick,
                    elapsedMs = now - updateSessionStartTime,
                    cardGiveupMs = UPDATE_CARD_GIVEUP_MS,
                    cardRenderMs = UPDATE_CARD_RENDER_MS,
                    upToDateGraceMs = UPDATE_UP_TO_DATE_GRACE_MS,
                    stallMs = UPDATE_STALL_MS
                )

                when (nextStep) {
                    PlayButtonFinder.AutoStep.CLICK_DIALOG -> {
                        val d = scan.dialogs.first()
                        UpdateFlowManager.setStage(
                            ctx, UpdateFlowManager.STAGE_CONFIRMING, getString(org.nivut.app.R.string.upd_stage_confirming)
                        )
                        if (performClickOnNode(d.node)) {
                            updateSessionLastClickAt = now
                            Log.i(TAG, "Dialog click: ${d.reason}")
                            UpdateFlowManager.step(
                                ctx, UpdateStepLog.ACT,
                                getString(org.nivut.app.R.string.upd_step_dialog_confirmed, nodeLabel(d.node), d.reason)
                            )
                        } else {
                            updateSessionLastClickAt = now - CANDIDATE_WAIT_MS + 1_200L
                            UpdateFlowManager.step(
                                ctx, UpdateStepLog.WARN,
                                getString(org.nivut.app.R.string.upd_step_dialog_failed, nodeLabel(d.node))
                            )
                        }
                        return
                    }
                    PlayButtonFinder.AutoStep.DISMISS_OVERLAY -> {
                        val d = scan.dismissals.first()
                        updateSessionDismissalsCount++
                        if (performClickOnNode(d.node)) {
                            updateSessionLastClickAt = now
                            Log.i(TAG, "Closing Google Play pop-up: ${d.reason}")
                            UpdateFlowManager.step(
                                ctx, UpdateStepLog.ACT,
                                getString(org.nivut.app.R.string.upd_step_popup_closed, nodeLabel(d.node), d.reason)
                            )
                            return
                        } else {
                            updateSessionLastClickAt = now - CANDIDATE_WAIT_MS + 1_200L
                            UpdateFlowManager.step(
                                ctx, UpdateStepLog.WARN,
                                getString(org.nivut.app.R.string.upd_step_popup_failed, nodeLabel(d.node))
                            )
                        }
                    }
                    PlayButtonFinder.AutoStep.CLICK_DEFINITE_ACTION,
                    PlayButtonFinder.AutoStep.CLICK_POSITIONAL -> {
                        val minScore = if (nextStep == PlayButtonFinder.AutoStep.CLICK_DEFINITE_ACTION) {
                            PlayButtonFinder.SCORE_WORD - 20
                        } else {
                            0
                        }
                        val next = scan.actions.firstOrNull {
                            it.score >= minScore &&
                                PlayButtonFinder.shouldAllowCandidateWhenOpenVisible(it.score, hasOpenButton) &&
                                candidateKey(it) !in updateSessionTriedKeys
                        }
                        if (next != null) {
                            updateSessionTriedKeys.add(candidateKey(next))
                            updateSessionCandidatesTried++
                            UpdateFlowManager.setStage(
                                ctx, UpdateFlowManager.STAGE_LOOKING_BUTTON,
                                getString(org.nivut.app.R.string.upd_stage_starting_download)
                            )
                            if (performClickOnNode(next.node)) {
                                updateSessionLastClickAt = now
                                Log.i(TAG, "Candidate ${updateSessionCandidatesTried}/${MAX_CANDIDATES}: ${next.reason}")
                                UpdateFlowManager.step(
                                    ctx, UpdateStepLog.ACT,
                                    getString(
                                        org.nivut.app.R.string.upd_step_pressed,
                                        nodeLabel(next.node), updateSessionCandidatesTried, MAX_CANDIDATES, next.reason
                                    )
                                )
                            } else {
                                updateSessionLastClickAt = now - CANDIDATE_WAIT_MS + 1_200L
                                UpdateFlowManager.step(
                                    ctx, UpdateStepLog.WARN,
                                    getString(
                                        org.nivut.app.R.string.upd_step_press_failed,
                                        nodeLabel(next.node), updateSessionCandidatesTried, MAX_CANDIDATES
                                    )
                                )
                            }
                            return
                        }
                    }
                    PlayButtonFinder.AutoStep.WAIT_RENDER -> {
                        UpdateFlowManager.setStage(
                            ctx, UpdateFlowManager.STAGE_WAITING_STORE, getString(org.nivut.app.R.string.upd_stage_waiting_store)
                        )
                        return
                    }
                    PlayButtonFinder.AutoStep.SCROLL -> {
                        if (now - updateSessionLastScrollAt > SCROLL_COOLDOWN_MS) {
                            val scrollable = scan.scrollable
                            if (scrollable != null) {
                                updateSessionScrolls++
                                updateSessionLastScrollAt = now
                                UpdateFlowManager.setStage(
                                    ctx, UpdateFlowManager.STAGE_LOOKING_BUTTON,
                                    getString(
                                        if (UpdateFlowManager.isInstallMode(ctx)) org.nivut.app.R.string.upd_stage_looking_install
                                        else org.nivut.app.R.string.upd_stage_looking_button
                                    )
                                )
                                try {
                                    scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                                    Log.i(TAG, "Scrolling the page ($updateSessionScrolls/$MAX_UPDATE_SCROLLS) to find the button")
                                    UpdateFlowManager.step(
                                        ctx, UpdateStepLog.ACT,
                                        getString(org.nivut.app.R.string.upd_step_scrolled, updateSessionScrolls, MAX_UPDATE_SCROLLS)
                                    )
                                } catch (e: Exception) {
                                    Log.w(TAG, "Could not scroll the page: ${e.message}")
                                }
                                return
                            }
                        }
                    }
                    PlayButtonFinder.AutoStep.UP_TO_DATE -> {
                        val label = UpdateFlowManager.appLabel(ctx, updatingPkg)
                        if (UpdateFlowManager.isInstallMode(ctx)) {
                            if (updateSessionCandidatesTried > 0 && updateSessionRelaunches < 2) {
                                noteStoreRelaunch(getString(org.nivut.app.R.string.upd_relaunch_open_screen))
                                UpdateFlowManager.openStore(ctx, updatingPkg)
                                updateSessionTreeSeenAt = now
                                updateSessionRenderedAt = 0L
                                return
                            }
                            Log.w(TAG, "Installing $updatingPkg: Google Play shows 'Open' but the system does not see the package")
                            UpdateFlowManager.setStage(ctx, UpdateFlowManager.STAGE_FINISHING)
                            UpdateFlowManager.finish(
                                ctx, UpdateFlowManager.RESULT_ERROR,
                                getString(org.nivut.app.R.string.upd_err_open_but_missing, label),
                                "Page with 'Open' and package not visible to the system"
                            )
                            return
                        }
                        Log.i(TAG, "App $updatingPkg is already up to date (Open button visible, no Update)")
                        UpdateFlowManager.setStage(ctx, UpdateFlowManager.STAGE_FINISHING)
                        UpdateFlowManager.finish(
                            ctx, UpdateFlowManager.RESULT_UP_TO_DATE,
                            getString(org.nivut.app.R.string.upd_result_update_up_to_date, label),
                            "Page with 'Open' and without 'Update'"
                        )
                        return
                    }
                    PlayButtonFinder.AutoStep.RELAUNCH_WRONG_SCREEN -> {
                        noteStoreRelaunch(getString(org.nivut.app.R.string.upd_relaunch_no_progress))
                        updateSessionTriedKeys.clear()
                        updateSessionCandidatesTried = 0
                        updateSessionScrolls = 0
                        updateSessionTreeSeenAt = now
                        updateSessionRenderedAt = 0L
                        updateSessionLastClickAt = now
                        UpdateFlowManager.openStore(ctx, updatingPkg)
                        return
                    }
                    PlayButtonFinder.AutoStep.NOT_AVAILABLE -> {
                        Log.w(TAG, "Page of $updatingPkg has no recognizable buttons. Labels: ${scan.debugLabels}")
                        finishUpdateWithBestReason(
                            ctx, updatingPkg, scan,
                            UpdateFlowManager.RESULT_NOT_AVAILABLE,
                            getString(
                                if (UpdateFlowManager.isInstallMode(ctx)) org.nivut.app.R.string.upd_err_button_not_found_install
                                else org.nivut.app.R.string.upd_err_button_not_found_update,
                                UpdateFlowManager.appLabel(ctx, updatingPkg)
                            ),
                            "Page drawn (${scan.renderedNodes} text nodes) with no recognizable candidates"
                        )
                        return
                    }
                    PlayButtonFinder.AutoStep.STALLED -> {
                        Log.w(TAG, "Update stalled for $updatingPkg. Labels: ${scan.debugLabels}")
                        finishUpdateWithBestReason(
                            ctx, updatingPkg, scan,
                            UpdateFlowManager.RESULT_ERROR,
                            getString(
                                if (UpdateFlowManager.isInstallMode(ctx)) org.nivut.app.R.string.upd_err_cannot_install
                                else org.nivut.app.R.string.upd_err_cannot_update,
                                UpdateFlowManager.appLabel(ctx, updatingPkg)
                            ),
                            "Stalled for ${UPDATE_STALL_MS / 1000}s after trying $updateSessionCandidatesTried candidates"
                        )
                        return
                    }
                    PlayButtonFinder.AutoStep.WAIT -> Unit
                }

                UpdateFlowManager.setStage(ctx, UpdateFlowManager.STAGE_LOOKING_BUTTON,
                    getString(
                        if (UpdateFlowManager.isInstallMode(ctx)) org.nivut.app.R.string.upd_stage_looking_install
                        else org.nivut.app.R.string.upd_stage_looking_button
                    ))
            } finally {
                scan.recycle()
            }
        } finally {
            root.recycle()
        }
    }

    /**
     * One-off scan of the Play Store screen to attach a diagnosis to a close. Returns null if the
     * window is gone: closing without a diagnosis is acceptable, hanging is not. The caller must
     * recycle the result.
     */
    private fun safeScanPlayStore(): PlayButtonFinder.Result? {
        val root = findPlayStoreRoot() ?: return null
        return try {
            val (w, h) = playStoreBounds(root)
            PlayButtonFinder.scan(root, w, h, resources.displayMetrics.density)
        } catch (e: Exception) {
            null
        } finally {
            root.recycle()
        }
    }

    private var pendingPlayUpdatePkg: String? = null
    private val playUpdateScanRunnable = Runnable {
        org.nivut.app.util.Safe.guard("a11y.playUpdateScan") {
            val ctx = applicationContext
            val pkg = pendingPlayUpdatePkg ?: UpdateFlowManager.currentPackage(ctx)
            if (!pkg.isNullOrBlank() && UpdateFlowManager.isPlayStoreFlowRunning(ctx)) {
                scanAndAct(pkg)
            }
        }
    }

    private fun handlePlayStoreAutoUpdate(event: AccessibilityEvent, updatingPkg: String) {
        pendingPlayUpdatePkg = updatingPkg
        mainHandler.removeCallbacks(playUpdateScanRunnable)
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            scanAndAct(updatingPkg)
        } else {
            mainHandler.postDelayed(playUpdateScanRunnable, PLAY_UPDATE_DEBOUNCE_MS)
        }
    }

    /**
     * Update wake lock. A NEW one used to be created every time an event arrived with the screen
     * off and it was never released by hand: wake locks piled up expiring on their own after 15 s.
     * Now there is a single one, reused and released.
     */
    private var updateWakeLock: PowerManager.WakeLock? = null

    private fun ensureScreenOnForUpdate() {
        try {
            if (powerManager.isInteractive) return
            val existing = updateWakeLock
            if (existing != null && existing.isHeld) return

            @Suppress("DEPRECATION")
            val wakeLock = powerManager.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                "Nivut:UpdateWakeLock"
            )
            wakeLock.acquire(15_000L)
            updateWakeLock = wakeLock
        } catch (e: Exception) {
            Log.w(TAG, "Could not turn the screen on for the update: ${e.message}")
        }
    }

    private fun releaseUpdateWakeLock() {
        try {
            updateWakeLock?.let { if (it.isHeld) it.release() }
        } catch (e: Exception) {
            // ignored: the wake lock may have expired by itself
        }
        updateWakeLock = null
    }

    /**
     * Climbs the tree looking for a node that accepts the click. The walk is capped at
     * CLICK_PARENT_DEPTH levels: without a cap, a loose text could end up clicking the container
     * of the whole screen.
     */
    private fun performClickOnNode(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        var current: AccessibilityNodeInfo? = null
        try {
            try { node.refresh() } catch (_: Exception) {}
            if (node.isClickable && node.isEnabled && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true

            current = node.parent
            var level = 0
            while (current != null && level < CLICK_PARENT_DEPTH) {
                if (current.isClickable && current.isEnabled && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                val next = current.parent
                current.recycle()
                current = next
                level++
            }

            if (node.isEnabled) {
                node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error en performClickOnNode: ${e.message}")
        } finally {
            try {
                current?.recycle()
            } catch (_: Exception) { }
        }
        return false
    }

    /** So the captive portal cycle is not left spinning if the service goes away. */
    private fun stopCaptiveWatch() {
        mainHandler.removeCallbacks(captiveTickRunnable)
        captiveOpenedAt = 0L
        captivePortalPkg = null
        captiveCustomTabActive = false
        captiveLastActivityAt = 0L
        captiveValidatedAt = 0L
        if (!PlayStoreSurgicalManager.shouldMonitorOverlay(applicationContext)) {
            setScrollEventsEnabled(false)
        }
    }

    private fun evaluateSurgicalPlayStoreScreen(fromTicker: Boolean) {
        val ctx = applicationContext
        if (!PlayStoreSurgicalManager.shouldMonitorOverlay(ctx) || !::overlayManager.isInitialized) return

        val now = SystemClock.elapsedRealtime()
        if (!fromTicker && now - lastSurgicalEvalAt < 180L) return
        lastSurgicalEvalAt = now

        val targetPkg = PlayStoreSurgicalManager.currentPackage(ctx) ?: return
        val appLabel = PlayStoreSurgicalManager.currentLabel(ctx) ?: targetPkg
        val backLabel = SurgicalText.t(this, SurgicalText.Key.SURGICAL_RETURN_STORE)

        // If PackageInstaller session already started, hand off immediately to background
        if (PlayUpdateSessionWatcher.sawSession) {
            val pct = PlayUpdateSessionWatcher.lastProgress.takeIf { it in 0..100 }
            PlayStoreSurgicalManager.handoffToBackground(ctx, pct)
            return
        }

        val match = findWindowRootForPackages(
            setOf(PKG_PLAY_STORE, "com.google.android.gms", "com.google.android.gsf.login"),
            allowActiveFallback = true
        )
        if (match == null) {
            // Check if the user deliberately returned to Nivut Store while launching/viewing
            val front = rootInActiveWindow
            val frontPkg = front?.packageName?.toString()
            if (front != null) try { front.recycle() } catch (_: Exception) {}
            if (frontPkg == NIVUT_PKG && surgicalFallbackShownAt > 0L) {
                PlayStoreSurgicalManager.cancel(ctx, returnToStore = true)
            }
            return
        }

        val root = match.first
        val windowPkg = root.packageName?.toString() ?: ""
        try {
            val (screenW, screenH) = playStoreBounds(root)
            val realH = maxOf(screenH, realScreenHeightPx())
            val density = resources.displayMetrics.density

            val collectedTexts = ArrayList<String>(48)
            var titleCandidate: String? = null
            val stack = ArrayDeque<AccessibilityNodeInfo>()
            val obtained = ArrayList<AccessibilityNodeInfo>(64)
            stack.add(root)
            var visited = 0
            while (stack.isNotEmpty() && visited < 220) {
                val n = stack.removeFirst()
                visited++
                val txt = n.text?.toString()?.trim().orEmpty()
                val desc = n.contentDescription?.toString()?.trim().orEmpty()
                if (txt.isNotEmpty() && txt.length <= 90) collectedTexts.add(txt)
                if (desc.isNotEmpty() && desc.length <= 90 && desc != txt) collectedTexts.add(desc)
                val vid = n.viewIdResourceName ?: ""
                if (titleCandidate == null && txt.length in 2..60 && vid.contains("title", ignoreCase = true)) {
                    val r = Rect()
                    n.getBoundsInScreen(r)
                    if (!r.isEmpty && r.top < (realH * 0.42f).toInt()) {
                        titleCandidate = txt
                    }
                }
                val cc = n.childCount
                for (i in 0 until cc) {
                    if (obtained.size >= 220) break
                    val ch = n.getChild(i) ?: continue
                    obtained.add(ch)
                    stack.addLast(ch)
                }
            }
            for (o in obtained) {
                try { o.recycle() } catch (_: Exception) {}
            }

            if (windowPkg != PKG_PLAY_STORE) {
                val signals = PlayStoreSurgicalPolicy.ScreenSignals(
                    packageName = windowPkg,
                    allTexts = collectedTexts,
                    hasTargetActionButton = false,
                    hasProgressOrCancel = false
                )
                if (PlayStoreSurgicalPolicy.classifyScreen(signals) == PlayStoreSurgicalPolicy.ScreenDecision.PASS_THROUGH_AUTH) {
                    PlayStoreSurgicalManager.setPhase(ctx, PlayStoreSurgicalPolicy.Phase.PASS_THROUGH_AUTH)
                    overlayManager.showSurgicalAuthChip(
                        hint = SurgicalText.t(this, SurgicalText.Key.SURGICAL_AUTH_HINT),
                        backLabel = backLabel,
                        onReturnToStore = { PlayStoreSurgicalManager.cancel(ctx, returnToStore = true) }
                    )
                }
                return
            }

            val scan = PlayButtonFinder.scan(root, screenW, realH, density)
            try {
                val hasDialogs = scan.dialogs.isNotEmpty()
                val hasActions = scan.actions.isNotEmpty() || scan.opens.isNotEmpty()
                val hasProgress = (scan.progressInBand || scan.bandProgressPct >= 0) && !hasDialogs

                // Detect sustained download/progress inside Play listing and hand off
                if (hasProgress && (scan.bandProgressPct > 0 || (surgicalProgressSeenSince > 0L && now - surgicalProgressSeenSince >= 1300L))) {
                    val pct = scan.bandProgressPct.takeIf { it in 0..100 }
                    PlayStoreSurgicalManager.handoffToBackground(ctx, pct)
                    return
                }
                if (hasProgress) {
                    if (surgicalProgressSeenSince == 0L) surgicalProgressSeenSince = now
                } else {
                    surgicalProgressSeenSince = 0L
                }

                val signals = PlayStoreSurgicalPolicy.ScreenSignals(
                    packageName = PKG_PLAY_STORE,
                    allTexts = collectedTexts,
                    hasTargetActionButton = hasActions || hasDialogs,
                    hasProgressOrCancel = hasProgress,
                    targetAppLabel = appLabel,
                    topTitleText = titleCandidate,
                    isDialogWindow = hasDialogs
                )

                when (PlayStoreSurgicalPolicy.classifyScreen(signals)) {
                    PlayStoreSurgicalPolicy.ScreenDecision.PASS_THROUGH_AUTH -> {
                        PlayStoreSurgicalManager.setPhase(ctx, PlayStoreSurgicalPolicy.Phase.PASS_THROUGH_AUTH)
                        overlayManager.showSurgicalAuthChip(
                            hint = SurgicalText.t(this, SurgicalText.Key.SURGICAL_AUTH_HINT),
                            backLabel = backLabel,
                            onReturnToStore = { PlayStoreSurgicalManager.cancel(ctx, returnToStore = true) }
                        )
                    }
                    PlayStoreSurgicalPolicy.ScreenDecision.PROMO_DISMISSABLE -> {
                        val dismiss = scan.dismissals.firstOrNull()
                        if (dismiss != null) {
                            dismiss.node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        } else if (now - lastSurgicalRelaunchAt >= 1800L) {
                            lastSurgicalRelaunchAt = now
                            PlayStoreSurgicalManager.relaunchListing(ctx)
                        }
                    }
                    PlayStoreSurgicalPolicy.ScreenDecision.ESCAPE_REDIRECT -> {
                        surgicalEscapeAttempts++
                        overlayManager.showSurgicalLoading(
                            title = appLabel,
                            subtitle = SurgicalText.t(this, SurgicalText.Key.SURGICAL_LOADING, appLabel),
                            backLabel = backLabel,
                            onReturnToStore = { PlayStoreSurgicalManager.cancel(ctx, returnToStore = true) }
                        )
                        if (surgicalEscapeAttempts >= 4) {
                            PlayStoreSurgicalManager.cancel(ctx, returnToStore = true)
                        } else if (now - lastSurgicalRelaunchAt >= 1400L) {
                            lastSurgicalRelaunchAt = now
                            PlayStoreSurgicalManager.relaunchListing(ctx)
                        }
                    }
                    PlayStoreSurgicalPolicy.ScreenDecision.CURTAIN_TARGET,
                    PlayStoreSurgicalPolicy.ScreenDecision.WAIT_OR_FALLBACK -> {
                        surgicalEscapeAttempts = 0
                        if (!scan.rendered && !hasDialogs && !hasActions && surgicalFallbackShownAt == 0L) {
                            // Brief grace while listing renders
                            return
                        }
                        PlayStoreSurgicalManager.setPhase(ctx, PlayStoreSurgicalPolicy.Phase.LISTING)

                        val targetBounds: Pair<Int, Int>? = when {
                            hasDialogs -> {
                                val rb = Rect()
                                root.getBoundsInScreen(rb)
                                if (!rb.isEmpty && rb.height() < (realH * 0.90f).toInt()) {
                                    rb.top to rb.bottom
                                } else {
                                    val minT = scan.dialogs.minOf { it.top }
                                    val maxB = scan.dialogs.maxOf { it.bottom }
                                    (minT - (180 * density).toInt()).coerceAtLeast((40 * density).toInt()) to maxB
                                }
                            }
                            scan.actions.isNotEmpty() -> {
                                val best = scan.actions.first()
                                best.top to best.bottom
                            }
                            scan.opens.isNotEmpty() -> {
                                val best = scan.opens.first()
                                best.top to best.bottom
                            }
                            scan.progressInBand && scan.progressRectTop >= 0 && scan.progressRectBottom > scan.progressRectTop -> {
                                scan.progressRectTop to scan.progressRectBottom
                            }
                            else -> null
                        }

                        if (targetBounds == null && surgicalFallbackShownAt == 0L) {
                            surgicalFallbackShownAt = now
                        }
                        val rect = PlayStoreSurgicalPolicy.computeCurtains(
                            screenHeightPx = realH,
                            density = density,
                            targetTopPx = targetBounds?.first,
                            targetBottomPx = targetBounds?.second,
                            isDialogWindow = hasDialogs
                        )
                        val statusText = if (targetBounds != null) {
                            SurgicalText.t(this, SurgicalText.Key.SURGICAL_TAP_INSTALL)
                        } else {
                            SurgicalText.t(this, SurgicalText.Key.SURGICAL_SEARCHING)
                        }
                        val hasScrollable = scan.scrollable != null
                        overlayManager.showSurgicalCurtains(
                            topCurtainBottomPx = rect.topCurtainBottomPx,
                            bottomCurtainTopPx = rect.bottomCurtainTopPx,
                            realScreenHeightPx = realH,
                            appTitle = appLabel,
                            statusLine = statusText,
                            showScrollBtn = rect.fallbackBarMode && hasScrollable && surgicalScrollFailures < 3,
                            showRetryBtn = rect.fallbackBarMode,
                            scrollLabel = SurgicalText.t(this, SurgicalText.Key.SURGICAL_SCROLL_DOWN),
                            retryLabel = SurgicalText.t(this, SurgicalText.Key.SURGICAL_RETRY),
                            backLabel = backLabel,
                            onScroll = {
                                val sc = findPlayStoreRoot()
                                if (sc != null) {
                                    val s = PlayButtonFinder.scan(sc, screenW, realH, density)
                                    val ok = s.scrollable?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true
                                    if (!ok) surgicalScrollFailures++
                                    s.recycle()
                                    sc.recycle()
                                }
                                mainHandler.postDelayed({ evaluateSurgicalPlayStoreScreen(false) }, 350L)
                            },
                            onRetry = {
                                PlayStoreSurgicalManager.relaunchListing(ctx)
                            },
                            onReturnToStore = {
                                PlayStoreSurgicalManager.cancel(ctx, returnToStore = true)
                            }
                        )
                    }
                }
            } finally {
                scan.recycle()
            }
        } finally {
            try { root.recycle() } catch (_: Exception) {}
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "⚠️ NivutAccessibilityService interrumpido")
        org.nivut.app.diag.DiagLog.w("a11y", "The system interrupted the accessibility service (onInterrupt)")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        // With a safety net; the original body stays in handleUnbind.
        return try {
            handleUnbind(intent)
        } catch (t: Throwable) {
            org.nivut.app.util.Safe.report("a11y.onUnbind", t)
            false
        }
    }

    private fun handleUnbind(intent: Intent?): Boolean {
        org.nivut.app.diag.DiagLog.w("a11y", "Accessibility service unbound (onUnbind)")
        stopSurgicalTicker()
        PlayStoreSurgicalManager.onAccessibilityDisconnected(applicationContext)
        setScrollEventsEnabled(false)
        cancelIabRetries()
        clearActiveCustomTabWatch()
        if (instance === this) instance = null
        val appCtx = applicationContext
        try {
            Thread({
                try {
                    Thread.sleep(1200)
                    org.nivut.app.util.AccessibilityEnforcer.reconcileNow(appCtx)
                } catch (e: Exception) {
                    Log.w(TAG, "Reconciliation on unbind: ${e.message}")
                }
            }, "NivutAccUnbind").start()
        } catch (e: Exception) {
            Log.w(TAG, "Could not launch the unbind reconciliation: ${e.message}")
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        // With a safety net; the original body stays in handleDestroy.
        org.nivut.app.util.Safe.guard("a11y.onDestroy") { handleDestroy() }
    }

    private fun handleDestroy() {
        org.nivut.app.diag.DiagLog.w("a11y", "Accessibility service destroyed (onDestroy)")
        if (instance === this) instance = null
        stopCaptiveWatch()
        stopSurgicalTicker()
        PlayStoreSurgicalManager.onAccessibilityDisconnected(applicationContext)

        if (keyguardReceiverRegistered) {
            try {
                unregisterReceiver(keyguardReceiver)
            } catch (_: Exception) { }
            keyguardReceiverRegistered = false
        }

        // INSTANT notice that accessibility went down. It is the most reliable signal there is (given
        // by the dying service itself) and arrives before any system-preference read. It runs on a
        // separate thread because enumerating and suspending apps cannot run on the main thread of a
        // service being destroyed.
        val appCtx = applicationContext
        try {
            Thread({
                try {
                    // A short pause before reconciling. `onDestroy` is also called when the system simply
                    // re-binds the service (e.g. when updating the app), and then it comes back by itself in a few
                    // hundred milliseconds. Without this pause, every re-bind would suspend every app on the
                    // device only to release them right away: another source of flapping, and one of the worst.
                    // With the pause, `reconcileNow` asks the system again and, if the service is back, does
                    // nothing.
                    Thread.sleep(800)
                    org.nivut.app.util.AccessibilityEnforcer.reconcileNow(appCtx)
                } catch (e: Exception) {
                    Log.w(TAG, "Reconciliation on destroy: ${e.message}")
                }
            }, "NivutAccOff").start()
        } catch (e: Exception) {
            Log.w(TAG, "Could not launch the exit reconciliation: ${e.message}")
        }
        try {
            mdmPrefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        } catch (e: Exception) {
            // ignorado
        }
        mainHandler.removeCallbacks(whatsappScanRunnable)
        mainHandler.removeCallbacks(geminiMessagesScanRunnable)
        cancelIabRetries()
        clearActiveCustomTabWatch()
        mainHandler.removeCallbacks(playUpdateScanRunnable)
        mainHandler.removeCallbacks(updateTickRunnable)
        mainHandler.removeCallbacks(accBounceDeferredRunnable)
        mainHandler.removeCallbacks(legalDeferredRunnable)
        mainHandler.removeCallbacks(gAccDeferredRunnable)
        mainHandler.removeCallbacks(contactPhotoDeferredRunnable)
        mainHandler.removeCallbacks(dialerTrailingScanRunnable)
        scrollEventsEnabled = false
        webViewRetryRunnables.forEach { mainHandler.removeCallbacks(it) }
        webViewRetryRunnables.clear()
        releaseUpdateWakeLock()
        if (::overlayManager.isInitialized) {
            overlayManager.clearAll()
        }
    }
}

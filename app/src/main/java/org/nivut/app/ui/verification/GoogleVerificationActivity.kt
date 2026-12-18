package org.nivut.app.ui.verification

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.UserManager
import android.provider.Telephony
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.res.stringResource
import org.nivut.app.R
import org.nivut.app.ui.ltr
import org.nivut.app.mdm.GoogleVerificationPolicy
import org.nivut.app.mdm.Layer3Audit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Confined viewer for Google verifications.
 *
 * Lets users complete Google identity challenges, QR codes (IAP / devicephoneverification)
 * and 2-step verification WITHOUT a general web browser and with strict confinement.
 *
 * Design notes:
 * 1. **SMS handoff.** The QR flow ends with "Send SMS": Google builds an `sms:` link with its
 *    number and the code, and the user must send it FROM the phone. It is validated
 *    ([GoogleVerificationPolicy.parseSmsHandoff], only from a `/devicephoneverification`
 *    page) and Messages opens with the draft; the user taps Send. Nothing is sent
 *    automatically.
 * 2. **Own scanner** ([GoogleQrScannerScreen]): on Android 12+ the system camera does not
 *    hand the link to Nivut (it goes to the suspended browser).
 * 3. **`onRenderProcessGone`.** This WebView lives in the SAME process as the VPN, the
 *    Watchdog and Accessibility. Without it, if the system kills the renderer for lack of
 *    memory (normal on a 2 GB device), Android kills the WHOLE process.
 * 4. Selection menu: Chromium uses its OWN ids for Copy/Paste (not `android.R.id`), so
 *    items are recognized by the title Android itself provides in the device language.
 * 5. `onShowFileChooser` returns `true` after answering, otherwise Android answers a second
 *    time on its own.
 * 6. The Google session (cookies) is kept inside the viewer between verifications (with an
 *    explicit "Sign out" button to switch accounts), avoiding repeated password/2SV entry
 *    and allowing sign-in approvals from another device (`g.co/verifyaccount` → `/webapproval`).
 * 7. Everything that is blocked goes to `logcat -s NivutVerif` and, summarized and without
 *    query strings, to the Layer 3 audit log (origin `verificacion-google`): tokens and the
 *    SMS code are never recorded.
 *
 * This WebView does NOT go through the DNS VPN (Nivut is excluded from its own tunnel): the
 * filters in this file and in [GoogleVerificationPolicy] are the only barrier.
 */
class GoogleVerificationActivity : ComponentActivity() {

    companion object {
        /** Opens the scanner directly (used by the "Verify Google" widget). */
        const val EXTRA_START_SCAN = "org.nivut.app.extra.START_QR_SCAN"

        /** URL already known (from another Nivut screen). It is still validated. */
        const val EXTRA_VERIFICATION_URL = "verification_url"

        private const val TAG = "NivutVerif"
        private const val STATE_WEBVIEW = "verif_webview_state"
        private const val STATE_URL = "verif_url"
        private const val STATE_MODE = "verif_mode"
        private const val SAFETY_TIMEOUT_MS = 30 * 60 * 1000L
        private const val SMS_DEBOUNCE_MS = 2500L
        private const val FIDO_DEBOUNCE_MS = 2500L
        private const val BLOCK_TOAST_DEBOUNCE_MS = 2500L

        /**
         * Caps on the entries a single viewer session may leave in the Layer 3 log (20 in
         * total, shared with the nine bounce sources): a Google page requests dozens of
         * subresources and must not crowd out everything else.
         */
        private const val MAX_AUDIT_PER_SESSION = 8
        private const val MAX_AUDIT_RESOURCES_PER_SESSION = 3

        private const val AUDIT_ORIGIN = "verificacion-google"

        private val serviceWorkerGuardInstalled = AtomicBoolean(false)

        /**
         * Intercepts requests issued by Service Workers (API 24+), which do not go through
         * `WebViewClient.shouldInterceptRequest`. Captures only `applicationContext` so no
         * `Activity` is retained.
         */
        private fun installServiceWorkerGuard(appContext: Context) {
            if (!serviceWorkerGuardInstalled.compareAndSet(false, true)) return
            try {
                val swController = ServiceWorkerController.getInstance()
                swController.serviceWorkerWebSettings.apply {
                    allowContentAccess = false
                    allowFileAccess = false
                }
                swController.setServiceWorkerClient(object : ServiceWorkerClient() {
                    override fun shouldInterceptRequest(request: WebResourceRequest?): WebResourceResponse? {
                        val reqUrl = request?.url?.toString() ?: return forbidden()
                        if (!GoogleVerificationPolicy.isResourceAllowed(reqUrl)) {
                            val shown = GoogleVerificationPolicy.describeForLog(reqUrl)
                            Log.i(TAG, "ServiceWorker blocked: $shown")
                            Layer3Audit.anotar(
                                appContext,
                                AUDIT_ORIGIN,
                                appContext.packageName,
                                "service-worker",
                                "SW blocked: $shown",
                                true
                            )
                            return forbidden()
                        }
                        return null
                    }
                })
            } catch (_: Throwable) {
                serviceWorkerGuardInstalled.set(false)
            }
        }
    }

    enum class Mode { MENU, SCAN, WEB }

    private var activeWebView: WebView? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private val mode = mutableStateOf(Mode.MENU)
    private val webUrl = mutableStateOf<String?>(null)
    private val hasSavedAccount = mutableStateOf(false)
    private val lastBlockedUrl = mutableStateOf<String?>(null)

    /** WebView state saved if the system killed the process (used only once). */
    private var pendingWebViewState: Bundle? = null
    private var pendingVideoPermissionRequest: PermissionRequest? = null

    private var lastSmsHandoffAt = 0L
    private var lastFidoHandoffAt = 0L
    private var lastBlockToastAt = 0L
    private var lastUnauthorizedBounceAt = 0L
    private var unauthorizedBounceBurst = 0
    private var verificationCompleted = false
    private val auditLock = Any()
    private val auditedKeys = HashSet<String>()
    private var auditedResources = 0

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        handleCameraPermissionResult(granted)
    }

    private fun clearPendingVideoPermissionRequest() {
        val pending = pendingVideoPermissionRequest ?: return
        pendingVideoPermissionRequest = null
        try {
            pending.deny()
        } catch (_: Exception) {
        }
    }

    private fun handleCameraPermissionResult(granted: Boolean) {
        val req = pendingVideoPermissionRequest ?: return
        pendingVideoPermissionRequest = null
        if (isFinishing || isDestroyed) {
            try {
                req.deny()
            } catch (_: Exception) {
            }
            return
        }
        val currentUrl = activeWebView?.url ?: webUrl.value
        val canGrant = (granted || hasCameraPermission(this)) &&
                !isCameraBlockedByPolicy(this) &&
                GoogleVerificationPolicy.isVideoCaptureAllowed(req.origin?.toString(), currentUrl)
        if (canGrant) {
            try {
                req.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
                Log.i(TAG, "Camera granted for video verification")
                audit("camera granted for video verification", blocked = false)
            } catch (e: Exception) {
                Log.w(TAG, "Error granting camera to the WebView: ${e.message}")
                try {
                    req.deny()
                } catch (_: Exception) {
                }
            }
        } else {
            try {
                req.deny()
            } catch (_: Exception) {
            }
            audit("camera denied for video verification", blocked = true)
            Toast.makeText(
                this,
                getString(R.string.ui_gv_camera_perm_needed),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    // Inactivity timeout: closes the screen after 30 minutes (keeps the saved session)
    private val safetyTimeoutRunnable = Runnable {
        if (!isFinishing && !isDestroyed) {
            flushWebCookies()
            Toast.makeText(this, getString(R.string.ui_gv_idle_closed), Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun resetSafetyTimeout() {
        mainHandler.removeCallbacks(safetyTimeoutRunnable)
        mainHandler.postDelayed(safetyTimeoutRunnable, SAFETY_TIMEOUT_MS)
    }

    private fun flushWebCookies() {
        try {
            CookieManager.getInstance().flush()
        } catch (_: Exception) {
        }
    }

    private fun refreshSessionState() {
        hasSavedAccount.value = try {
            val cm = CookieManager.getInstance()
            GoogleVerificationPolicy.hasGoogleAuthSessionCookie(cm.getCookie("https://accounts.google.com")) ||
                    GoogleVerificationPolicy.hasGoogleAuthSessionCookie(cm.getCookie("https://myaccount.google.com"))
        } catch (_: Exception) {
            false
        }
    }

    private fun signOutSavedAccount() {
        clearWebSessionData()
        hasSavedAccount.value = false
        lastBlockedUrl.value = null
        Toast.makeText(this, getString(R.string.ui_gv_signed_out), Toast.LENGTH_SHORT).show()
        audit("Google session closed by the user", blocked = false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        installServiceWorkerGuard(applicationContext)

        refreshSessionState()

        // Schedule the initial inactivity timeout (30 min, cookies are kept)
        resetSafetyTimeout()

        // 1) What the Intent carries (QR from the system camera, another Nivut screen).
        // 2) If the system killed the process with a verification open, resume that one.
        val fromIntent = extractVerificationUrl(intent)
        val savedUrl = savedInstanceState?.getString(STATE_URL)
            ?.takeIf { GoogleVerificationPolicy.isNavigationAllowed(it) }
        val savedMode = savedInstanceState?.getString(STATE_MODE)
            ?.let { name -> Mode.entries.firstOrNull { it.name == name } }
        val savedWebState = savedInstanceState?.getBundle(STATE_WEBVIEW)

        when {
            fromIntent != null -> {
                webUrl.value = fromIntent
                mode.value = Mode.WEB
            }
            savedMode == Mode.WEB && savedUrl != null -> {
                pendingWebViewState = savedWebState
                webUrl.value = savedUrl
                mode.value = Mode.WEB
            }
            savedMode == Mode.SCAN || intent?.getBooleanExtra(EXTRA_START_SCAN, false) == true -> {
                mode.value = Mode.SCAN
            }
            else -> mode.value = Mode.MENU
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when (mode.value) {
                    Mode.WEB -> {
                        val wv = activeWebView
                        if (wv != null && wv.canGoBack()) {
                            wv.goBack()
                        } else {
                            flushWebCookies()
                            refreshSessionState()
                            lastBlockedUrl.value = null
                            mode.value = Mode.MENU
                        }
                    }
                    Mode.SCAN -> mode.value = Mode.MENU
                    Mode.MENU -> finish()
                }
            }
        })

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFFFF9100),
                    background = Color(0xFF121212),
                    surface = Color(0xFF1E1E1E),
                    onPrimary = Color.Black,
                    onBackground = Color.White,
                    onSurface = Color.White
                )
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    val currentMode by mode
                    val currentUrl by webUrl
                    val savedAccount by hasSavedAccount
                    val blockedBanner by lastBlockedUrl
                    GoogleVerificationScreen(
                        mode = currentMode,
                        url = currentUrl,
                        hasSavedAccount = savedAccount,
                        lastBlockedUrl = blockedBanner,
                        onDismissBlockedBanner = { lastBlockedUrl.value = null },
                        onClose = {
                            flushWebCookies()
                            finish()
                        },
                        onStartScan = {
                            lastBlockedUrl.value = null
                            mode.value = Mode.SCAN
                        },
                        onBackToMenu = {
                            flushWebCookies()
                            refreshSessionState()
                            lastBlockedUrl.value = null
                            mode.value = Mode.MENU
                        },
                        onUrlReady = { url -> openVerification(url) },
                        onFidoReady = { fidoUri -> handOffFidoPasskey(fidoUri) },
                        onOpenWebApproval = { openVerification(GoogleVerificationPolicy.WEB_APPROVAL_URL) },
                        onOpenDeviceCode = { openVerification(GoogleVerificationPolicy.DEVICE_CODE_URL) },
                        onSignOut = { signOutSavedAccount() },
                        webViewHost = webViewHost
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshSessionState()
    }

    override fun onPause() {
        flushWebCookies()
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        resetSafetyTimeout() // Restart the timer on a new challenge
        val newUrl = extractVerificationUrl(intent)
        when {
            newUrl != null -> openVerification(newUrl)
            intent.getBooleanExtra(EXTRA_START_SCAN, false) -> {
                lastBlockedUrl.value = null
                mode.value = Mode.SCAN
            }
        }
    }

    /**
     * Single entry point to the page. A new QR arriving through `onNewIntent` while the
     * viewer is on the start screen (no WebView) must open the page instead of trying to
     * load it into a WebView that does not exist.
     */
    private fun openVerification(url: String) {
        if (!GoogleVerificationPolicy.isEntryUrlAllowed(url)) return
        resetSafetyTimeout()
        verificationCompleted = false
        lastBlockedUrl.value = null
        val wv = activeWebView
        if (mode.value == Mode.WEB && wv != null) {
            webUrl.value = url
            wv.loadUrl(url)
        } else {
            webUrl.value = url
            mode.value = Mode.WEB
        }
    }

    private fun extractVerificationUrl(intent: Intent?): String? {
        if (intent == null) return null
        val dataString = intent.dataString
        if (!dataString.isNullOrBlank() && GoogleVerificationPolicy.isEntryUrlAllowed(dataString)) {
            return dataString
        }
        val extraUrl = intent.getStringExtra(EXTRA_VERIFICATION_URL)
        if (!extraUrl.isNullOrBlank() && GoogleVerificationPolicy.isEntryUrlAllowed(extraUrl)) {
            return extraUrl
        }
        return null
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_MODE, mode.value.name)
        val wv = activeWebView
        val url = (wv?.url ?: webUrl.value)?.takeIf { GoogleVerificationPolicy.isNavigationAllowed(it) }
        if (url != null) outState.putString(STATE_URL, url)
        if (wv != null) {
            try {
                val b = Bundle()
                if (wv.saveState(b) != null) outState.putBundle(STATE_WEBVIEW, b)
            } catch (_: Exception) {
            }
        }
    }

    private fun clearWebSessionData() {
        try {
            activeWebView?.clearHistory()
            val cookies = CookieManager.getInstance()
            cookies.removeAllCookies { cookies.flush() }
            WebStorage.getInstance().deleteAllData()
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        clearPendingVideoPermissionRequest()
        flushWebCookies()
        activeWebView?.let { destroyWebView(it, removeFromParent = true) }
        activeWebView = null
        super.onDestroy()
    }

    /**
     * Idempotent: Compose (`onRelease`, when leaving the screen) and `onDestroy` may both
     * call it, in any order. From Compose the WebView is not removed from its container:
     * that container belongs to Compose, which tears it down itself.
     * Cookies and cache are kept to preserve the user's Google session.
     */
    private fun destroyWebView(wv: WebView, removeFromParent: Boolean = false) {
        if (wv.tag == WEBVIEW_DESTROYED) return
        wv.tag = WEBVIEW_DESTROYED
        try {
            wv.stopLoading()
        } catch (_: Exception) {
        }
        if (removeFromParent) {
            try {
                (wv.parent as? ViewGroup)?.removeView(wv)
            } catch (_: Exception) {
            }
        }
        try {
            wv.destroy()
        } catch (_: Exception) {
        }
    }

    // ── What the WebView asks of the Activity ──

    private val webViewHost = object : VerificationWebViewHost {
        override fun takeSavedState(): Bundle? = pendingWebViewState.also { pendingWebViewState = null }

        override fun onWebViewCreated(webView: WebView) {
            activeWebView = webView
        }

        override fun onWebViewReleased(webView: WebView) {
            if (activeWebView === webView) activeWebView = null
            clearPendingVideoPermissionRequest()
            flushWebCookies()
            refreshSessionState()
            destroyWebView(webView)
        }

        override fun onPageLoaded(url: String?) {
            resetSafetyTimeout()
            flushWebCookies()
            refreshSessionState()
        }

        override fun onVerificationComplete() {
            // Both shouldOverrideUrlLoading and onPageFinished may report this for the same page.
            if (verificationCompleted) return
            verificationCompleted = true
            flushWebCookies()
            refreshSessionState()
            audit("verification finished", blocked = false)
            Toast.makeText(this@GoogleVerificationActivity, getString(R.string.ui_gv_done), Toast.LENGTH_LONG).show()
            mainHandler.postDelayed({
                if (!isFinishing && !isDestroyed) {
                    lastBlockedUrl.value = null
                    mode.value = Mode.MENU
                }
            }, 2500L)
        }

        override fun onNavigationBlocked(url: String?, where: String, isMainFrame: Boolean) {
            logBlocked(url, where)
            if (Looper.myLooper() == Looper.getMainLooper()) {
                if (isMainFrame) {
                    lastBlockedUrl.value = GoogleVerificationPolicy.describeForLog(url)
                }
                val now = SystemClock.elapsedRealtime()
                if (now - lastBlockToastAt > BLOCK_TOAST_DEBOUNCE_MS) {
                    lastBlockToastAt = now
                    Toast.makeText(this@GoogleVerificationActivity, getString(R.string.ui_gv_nav_blocked), Toast.LENGTH_SHORT).show()
                }
            }
        }

        override fun onResourceBlocked(url: String?, mainFrame: Boolean) {
            // Runs on a WebView thread: only logcat and the audit log (which is thread-safe).
            if (mainFrame) {
                logBlocked(url, "page (before loading)")
                val shown = GoogleVerificationPolicy.describeForLog(url)
                mainHandler.post { lastBlockedUrl.value = shown }
                return
            }
            val shown = GoogleVerificationPolicy.describeForLog(url)
            Log.i(TAG, "Subresource blocked: $shown")
            audit("subresource blocked: $shown", blocked = true, resource = true)
        }

        override fun onUnauthorizedPageStarted(url: String?) {
            logBlocked(url, "page")
            lastBlockedUrl.value = GoogleVerificationPolicy.describeForLog(url)
            val now = SystemClock.elapsedRealtime()
            if (now - lastBlockToastAt > BLOCK_TOAST_DEBOUNCE_MS) {
                lastBlockToastAt = now
                Toast.makeText(this@GoogleVerificationActivity, getString(R.string.ui_gv_nav_unauthorized), Toast.LENGTH_SHORT).show()
            }
            unauthorizedBounceBurst = if (now - lastUnauthorizedBounceAt < 3000L) {
                unauthorizedBounceBurst + 1
            } else {
                1
            }
            lastUnauthorizedBounceAt = now

            val wv = activeWebView
            val safeIdx = if (wv != null && unauthorizedBounceBurst < 2) {
                try {
                    val list = wv.copyBackForwardList()
                    var found = -1
                    for (i in (list.currentIndex - 1) downTo 0) {
                        val candidate = list.getItemAtIndex(i)?.url
                        if (candidate != null &&
                            candidate != "about:blank" &&
                            GoogleVerificationPolicy.isNavigationAllowed(candidate)
                        ) {
                            found = i
                            break
                        }
                    }
                    found to list.currentIndex
                } catch (_: Exception) {
                    -1 to 0
                }
            } else {
                -1 to 0
            }

            if (wv != null && safeIdx.first >= 0) {
                wv.goBackOrForward(safeIdx.first - safeIdx.second)
            } else {
                try {
                    wv?.stopLoading()
                    wv?.loadUrl("about:blank")
                } catch (_: Exception) {
                }
                flushWebCookies()
                refreshSessionState()
                mode.value = Mode.MENU
            }
        }

        override fun onSmsRequested(sms: GoogleVerificationPolicy.SmsHandoff) {
            handOffSms(sms)
        }

        override fun onInvalidSmsRequest(url: String?, reason: String) {
            // The shape (not the content): if Google changes the format, this shows which one it used.
            val shape = GoogleVerificationPolicy.describeSmsShapeForLog(url)
            Log.w(TAG, "SMS request rejected ($reason): $shape")
            audit("SMS rejected: $reason · $shape", blocked = true)
            Toast.makeText(this@GoogleVerificationActivity, getString(R.string.ui_gv_sms_ignored), Toast.LENGTH_LONG).show()
        }

        override fun onVideoCapturePermissionRequested(request: PermissionRequest, pageUrl: String?) {
            if (!GoogleVerificationPolicy.isVideoCaptureAllowed(request.origin?.toString(), pageUrl)) {
                try {
                    request.deny()
                } catch (_: Exception) {
                }
                return
            }
            if (isCameraBlockedByPolicy(this@GoogleVerificationActivity)) {
                try {
                    request.deny()
                } catch (_: Exception) {
                }
                Log.w(TAG, "Camera for video verification blocked by administrator policy")
                audit("camera for video verification blocked by policy", blocked = true)
                Toast.makeText(
                    this@GoogleVerificationActivity,
                    getString(R.string.ui_gv_camera_blocked),
                    Toast.LENGTH_LONG
                ).show()
                return
            }
            val extraResources = request.resources
                ?.filter { it != PermissionRequest.RESOURCE_VIDEO_CAPTURE }
                .orEmpty()
            if (extraResources.isNotEmpty()) {
                Log.i(TAG, "Only the camera is granted (other resources ignored: ${extraResources.joinToString(",")})")
            }
            val grantedAlready = hasCameraPermission(this@GoogleVerificationActivity) ||
                    (selfGrantCameraIfDeviceOwner(this@GoogleVerificationActivity) &&
                            hasCameraPermission(this@GoogleVerificationActivity))
            if (grantedAlready) {
                try {
                    request.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
                    Log.i(TAG, "Camera granted for video verification")
                    audit("camera granted for video verification", blocked = false)
                } catch (e: Exception) {
                    Log.w(TAG, "Could not grant the camera to the WebView: ${e.message}")
                    try {
                        request.deny()
                    } catch (_: Exception) {
                    }
                }
            } else {
                clearPendingVideoPermissionRequest()
                pendingVideoPermissionRequest = request
                try {
                    cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                } catch (_: Exception) {
                    clearPendingVideoPermissionRequest()
                }
            }
        }

        override fun onPermissionRequestCanceled(request: PermissionRequest?) {
            if (request != null && pendingVideoPermissionRequest === request) {
                pendingVideoPermissionRequest = null
            }
        }

        override fun onPermissionDenied(originUrl: String?, resources: Array<String>?) {
            val originShown = GoogleVerificationPolicy.describeForLog(originUrl)
            val resShown = resources?.joinToString(",") ?: "(none)"
            Log.w(TAG, "WebView permission denied: origin=$originShown resources=$resShown")
            audit("WebView permission denied: $originShown", blocked = true)
        }

        override fun onRendererGone(crashed: Boolean) {
            Log.w(TAG, "The WebView renderer exited (crash=$crashed)")
            audit(if (crashed) "renderer exited because of an error" else "the system closed the renderer for lack of memory", blocked = false)
            Toast.makeText(
                this@GoogleVerificationActivity,
                getString(R.string.ui_gv_renderer_gone),
                Toast.LENGTH_LONG
            ).show()
            // Removing the WebView from the screen destroys it (onRelease); it is not reused.
            activeWebView = null
            mode.value = Mode.MENU
        }

        override fun onCloseRequested() {
            flushWebCookies()
            refreshSessionState()
            lastBlockedUrl.value = null
            mode.value = Mode.MENU
        }
    }

    /**
     * Opens Messages with the SMS Google prepared. Nothing is sent automatically: the user
     * sees the number and the text and taps Send. SEND_SMS is not needed (and Play restricts it).
     */
    private fun handOffSms(sms: GoogleVerificationPolicy.SmsHandoff) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastSmsHandoffAt < SMS_DEBOUNCE_MS) return
        lastSmsHandoffAt = now

        val um = getSystemService(Context.USER_SERVICE) as? UserManager
        if (um?.hasUserRestriction(UserManager.DISALLOW_SMS) == true) {
            Log.w(TAG, "Verification SMS requested while DISALLOW_SMS is set")
            audit("SMS requested but SMS is blocked (DISALLOW_SMS)", blocked = true)
            Toast.makeText(
                this,
                getString(R.string.ui_gv_sms_blocked),
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val intent = Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", sms.recipient, null)).apply {
            putExtra("sms_body", sms.body)
            val smsApp = try {
                Telephony.Sms.getDefaultSmsPackage(this@GoogleVerificationActivity)
            } catch (_: Exception) {
                null
            }
            if (!smsApp.isNullOrBlank()) setPackage(smsApp)
        }

        try {
            startActivity(intent)
            Log.i(TAG, "Verification SMS handed to Messages (${sms.body.length} characters)")
            audit("verification SMS opened in Messages", blocked = false)
            Toast.makeText(
                this,
                getString(R.string.ui_gv_sms_opened),
                Toast.LENGTH_LONG
            ).show()
        } catch (e: ActivityNotFoundException) {
            audit("SMS requested but there is no Messages app", blocked = true)
            Toast.makeText(this, getString(R.string.ui_gv_no_sms_app), Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Log.w(TAG, "Could not open Messages: ${e.message}")
            Toast.makeText(this, getString(R.string.ui_gv_sms_open_failed), Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Hands a Bluetooth Passkey QR (`fido:/<digits>`) exclusively to Google Play Services
     * (`com.google.android.gms`), which runs the native caBLE v2 dialog with Bluetooth LE and
     * biometric/PIN verification, without opening any browser or WebView.
     */
    private fun handOffFidoPasskey(rawFidoUri: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastFidoHandoffAt < FIDO_DEBOUNCE_MS) return
        lastFidoHandoffAt = now

        val validFido = GoogleVerificationPolicy.parseFidoHybridUri(rawFidoUri)
        if (validFido == null) {
            audit("FIDO Passkey rejected: invalid format", blocked = true)
            Toast.makeText(this, getString(R.string.ui_gv_passkey_invalid), Toast.LENGTH_SHORT).show()
            mode.value = Mode.MENU
            return
        }

        val um = getSystemService(Context.USER_SERVICE) as? UserManager
        if (um?.hasUserRestriction(UserManager.DISALLOW_BLUETOOTH) == true) {
            Log.w(TAG, "Bluetooth Passkey requested while DISALLOW_BLUETOOTH is set")
            audit("Bluetooth Passkey blocked by policy (DISALLOW_BLUETOOTH)", blocked = true)
            Toast.makeText(
                this,
                getString(R.string.ui_gv_bt_blocked),
                Toast.LENGTH_LONG
            ).show()
            mode.value = Mode.MENU
            return
        }

        val lowerIntent = Intent(Intent.ACTION_VIEW, Uri.parse(validFido).normalizeScheme()).apply {
            setPackage(GoogleVerificationPolicy.GMS_PACKAGE)
        }
        val targetIntent = if (lowerIntent.resolveActivity(packageManager) != null) {
            lowerIntent
        } else {
            val upperUri = "FIDO:/" + validFido.substringAfter(":/")
            val upperIntent = Intent(Intent.ACTION_VIEW, Uri.parse(upperUri)).apply {
                setPackage(GoogleVerificationPolicy.GMS_PACKAGE)
            }
            if (upperIntent.resolveActivity(packageManager) != null) upperIntent else null
        }

        if (targetIntent == null) {
            Log.w(TAG, "Google Play Services exposes no handler for FIDO Passkey")
            audit("Bluetooth Passkey unsupported by Google Play Services", blocked = true)
            Toast.makeText(
                this,
                getString(R.string.ui_gv_no_gms),
                Toast.LENGTH_LONG
            ).show()
            mode.value = Mode.MENU
            return
        }

        val km = getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
        val hasDeviceLock = try {
            km?.isDeviceSecure == true
        } catch (_: Exception) {
            true
        }

        try {
            startActivity(targetIntent)
            Log.i(TAG, "Bluetooth Passkey handed to Google Play Services")
            audit("Bluetooth Passkey handed to Google Play Services", blocked = false)
            Toast.makeText(
                this,
                if (hasDeviceLock) {
                    getString(R.string.ui_gv_passkey_confirm)
                } else {
                    getString(R.string.ui_gv_passkey_opening)
                },
                Toast.LENGTH_LONG
            ).show()
            mode.value = Mode.MENU
        } catch (e: ActivityNotFoundException) {
            audit("Bluetooth Passkey failed to open Google Play Services", blocked = true)
            Toast.makeText(this, getString(R.string.ui_gv_passkey_gms_failed), Toast.LENGTH_LONG).show()
            mode.value = Mode.MENU
        } catch (e: Exception) {
            Log.w(TAG, "Error launching Bluetooth Passkey: ${e.message}")
            Toast.makeText(this, getString(R.string.ui_gv_passkey_start_failed), Toast.LENGTH_LONG).show()
            mode.value = Mode.MENU
        }
    }

    private fun logBlocked(url: String?, where: String) {
        val shown = GoogleVerificationPolicy.describeForLog(url)
        Log.w(TAG, "Blocked ($where): $shown")
        audit("$where blocked: $shown", blocked = true)
    }

    /**
     * Writes to the Layer 3 audit log, capped per session so it is not flooded. Exact repeats
     * do not count: `Layer3Audit` already groups them.
     */
    private fun audit(reason: String, blocked: Boolean, resource: Boolean = false) {
        synchronized(auditLock) {
            if (reason !in auditedKeys) {
                if (auditedKeys.size >= MAX_AUDIT_PER_SESSION) return
                if (resource) {
                    if (auditedResources >= MAX_AUDIT_RESOURCES_PER_SESSION) return
                    auditedResources++
                }
                auditedKeys.add(reason)
            }
        }
        Layer3Audit.anotar(applicationContext, AUDIT_ORIGIN, packageName, "viewer", reason, blocked)
    }
}

private const val WEBVIEW_DESTROYED = "nivut_verif_destroyed"

/** What the WebView needs from the Activity: one interface instead of ten lambdas. */
interface VerificationWebViewHost {
    fun takeSavedState(): Bundle?
    fun onWebViewCreated(webView: WebView)
    fun onWebViewReleased(webView: WebView)
    fun onPageLoaded(url: String?)
    fun onVerificationComplete()
    fun onNavigationBlocked(url: String?, where: String, isMainFrame: Boolean)
    fun onResourceBlocked(url: String?, mainFrame: Boolean)
    fun onUnauthorizedPageStarted(url: String?)
    fun onSmsRequested(sms: GoogleVerificationPolicy.SmsHandoff)
    fun onInvalidSmsRequest(url: String?, reason: String)
    fun onVideoCapturePermissionRequested(request: PermissionRequest, pageUrl: String?)
    fun onPermissionRequestCanceled(request: PermissionRequest?)
    fun onPermissionDenied(originUrl: String?, resources: Array<String>?)
    fun onRendererGone(crashed: Boolean)
    fun onCloseRequested()
}

@Composable
fun GoogleVerificationScreen(
    mode: GoogleVerificationActivity.Mode,
    url: String?,
    hasSavedAccount: Boolean,
    lastBlockedUrl: String?,
    onDismissBlockedBanner: () -> Unit,
    onClose: () -> Unit,
    onStartScan: () -> Unit,
    onBackToMenu: () -> Unit,
    onUrlReady: (String) -> Unit,
    onFidoReady: (String) -> Unit = {},
    onOpenWebApproval: () -> Unit,
    onOpenDeviceCode: () -> Unit,
    onSignOut: () -> Unit,
    webViewHost: VerificationWebViewHost
) {
    var progress by remember { mutableFloatStateOf(0f) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF121212))
    ) {
        // ── Native top bar with secure-environment indicator ──
        Surface(
            color = Color(0xFF1A1A1A),
            tonalElevation = 4.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (mode != GoogleVerificationActivity.Mode.MENU) {
                        IconButton(onClick = onBackToMenu) {
                            Icon(
                                imageVector = Icons.Default.Home,
                                contentDescription = stringResource(R.string.ui_gv_home),
                                tint = Color(0xFFFFB74D)
                            )
                        }
                    }

                    IconButton(onClick = onClose) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(R.string.ui_close),
                            tint = Color.White
                        )
                    }

                    Spacer(modifier = Modifier.width(4.dp))

                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Default.Lock,
                                contentDescription = null,
                                tint = Color(0xFF00E676),
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.ui_gv_title),
                                color = Color.White,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        Text(
                            text = stringResource(if (hasSavedAccount) R.string.ui_gv_subtitle_saved else R.string.ui_gv_subtitle_confined),
                            color = if (hasSavedAccount) Color(0xFF81C784) else Color(0xFF9E9E9E),
                            fontSize = 12.sp
                        )
                    }

                    Box(
                        modifier = Modifier
                            .background(Color(0xFF263238), RoundedCornerShape(4.dp))
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.ui_gv_badge),
                            color = Color(0xFFFFB300),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                // Web loading progress bar
                if (mode == GoogleVerificationActivity.Mode.WEB && progress in 0.01f..0.99f) {
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier.fillMaxWidth(),
                        color = Color(0xFFFF9100),
                        trackColor = Color(0xFF2C2C2C)
                    )
                }

                // Compact notice with host/path (no query or tokens) when a link was blocked
                if (mode == GoogleVerificationActivity.Mode.WEB && !lastBlockedUrl.isNullOrBlank()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xFF3E1A1A))
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = null,
                            tint = Color(0xFFFF8A80),
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.ui_gv_blocked_banner, lastBlockedUrl.ltr()),
                            color = Color(0xFFFFCDD2),
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(
                            onClick = onDismissBlockedBanner,
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = stringResource(R.string.ui_gv_dismiss_notice),
                                tint = Color(0xFFFFCDD2),
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
        }

        // ── Content: WebView, scanner or start screen ──
        when {
            mode == GoogleVerificationActivity.Mode.WEB && url != null -> GoogleVerificationWebView(
                url = url,
                onProgressChanged = { progress = it },
                host = webViewHost
            )

            mode == GoogleVerificationActivity.Mode.SCAN -> GoogleQrScannerScreen(
                onVerificationUrl = onUrlReady,
                onFidoUri = onFidoReady,
                onCancel = onBackToMenu
            )

            else -> VerificationStartPanel(
                hasSavedAccount = hasSavedAccount,
                onStartScan = onStartScan,
                onUrlReady = onUrlReady,
                onFidoReady = onFidoReady,
                onOpenWebApproval = onOpenWebApproval,
                onOpenDeviceCode = onOpenDeviceCode,
                onSignOut = onSignOut
            )
        }
    }
}

@Composable
private fun VerificationStartPanel(
    hasSavedAccount: Boolean,
    onStartScan: () -> Unit,
    onUrlReady: (String) -> Unit,
    onFidoReady: (String) -> Unit,
    onOpenWebApproval: () -> Unit,
    onOpenDeviceCode: () -> Unit,
    onSignOut: () -> Unit
) {
    var inputUrl by remember { mutableStateOf("") }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var showManual by remember { mutableStateOf(false) }
    var confirmSignOut by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    val scanFocus = remember { FocusRequester() }

    // Keypad devices have nothing to tap: the scan button starts focused.
    LaunchedEffect(Unit) {
        try {
            scanFocus.requestFocus()
        } catch (_: Exception) {
        }
    }

    val manualErrorText = stringResource(R.string.ui_gv_manual_error)
    val submitManual: () -> Unit = {
        focusManager.clearFocus()
        val fidoUri = GoogleVerificationPolicy.parseFidoHybridUri(inputUrl)
        if (fidoUri != null) {
            onFidoReady(fidoUri)
        } else {
            val normalized = GoogleVerificationPolicy.normalizeManualInputUrl(inputUrl)
            if (normalized != null) {
                onUrlReady(normalized)
            } else {
                errorMessage = manualErrorText
            }
        }
    }

    if (confirmSignOut) {
        AlertDialog(
            onDismissRequest = { confirmSignOut = false },
            containerColor = Color(0xFF1E1E1E),
            titleContentColor = Color.White,
            textContentColor = Color(0xFFB0B0B0),
            title = { Text(stringResource(R.string.ui_gv_signout_title), fontWeight = FontWeight.Bold) },
            text = {
                Text(stringResource(R.string.ui_gv_signout_text))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmSignOut = false
                        onSignOut()
                    }
                ) {
                    Text(stringResource(R.string.ui_gv_signout), color = Color(0xFFFF5252), fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmSignOut = false }) {
                    Text(stringResource(R.string.ui_cancel), color = Color(0xFFB0B0B0))
                }
            }
        )
    }

    // Scrollable: on very small screens (≈320×426 dp) the card does not fit.
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // ── Saved-account status card ──
        Card(
            colors = CardDefaults.cardColors(
                containerColor = if (hasSavedAccount) Color(0xFF162B1E) else Color(0xFF1E1E1E)
            ),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = if (hasSavedAccount) Icons.Default.CheckCircle else Icons.Default.AccountCircle,
                        contentDescription = null,
                        tint = if (hasSavedAccount) Color(0xFF00E676) else Color(0xFFFFB74D),
                        modifier = Modifier.size(24.dp)
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(if (hasSavedAccount) R.string.ui_gv_account_saved else R.string.ui_gv_account_none),
                            color = Color.White,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = stringResource(
                                if (hasSavedAccount) R.string.ui_gv_account_saved_desc else R.string.ui_gv_account_none_desc
                            ),
                            color = Color(0xFFB0B0B0),
                            fontSize = 12.sp,
                            lineHeight = 16.sp
                        )
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                if (hasSavedAccount) {
                    TextButton(
                        onClick = { confirmSignOut = true },
                        modifier = Modifier.align(Alignment.End)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Logout,
                            contentDescription = null,
                            tint = Color(0xFFFF8A80),
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.ui_gv_signout_switch),
                            color = Color(0xFFFF8A80),
                            fontSize = 12.sp
                        )
                    }
                } else {
                    OutlinedButton(
                        onClick = onOpenWebApproval,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.AccountCircle,
                            contentDescription = null,
                            tint = Color(0xFFFFB74D),
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.ui_gv_signin),
                            color = Color(0xFFFFB74D),
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // ── Main verification card ──
        Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFF1E1E1E)),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    imageVector = Icons.Default.QrCodeScanner,
                    contentDescription = null,
                    tint = Color(0xFFFF9100),
                    modifier = Modifier.size(44.dp)
                )

                Spacer(modifier = Modifier.height(10.dp))

                Text(
                    text = stringResource(R.string.ui_gv_title),
                    color = Color.White,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold
                )

                Spacer(modifier = Modifier.height(6.dp))

                Text(
                    text = stringResource(R.string.ui_gv_intro),
                    color = Color(0xFFB0B0B0),
                    fontSize = 13.sp,
                    lineHeight = 19.sp
                )

                Spacer(modifier = Modifier.height(16.dp))

                Button(
                    onClick = onStartScan,
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(scanFocus),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFF9100)),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.QrCodeScanner,
                        contentDescription = null,
                        tint = Color.Black,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.ui_gv_scan_qr),
                        color = Color.Black,
                        fontWeight = FontWeight.Bold
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                Button(
                    onClick = onOpenWebApproval,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1565C0)),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.VerifiedUser,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.ui_gv_approve_other),
                        color = Color.White,
                        fontWeight = FontWeight.Bold
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                OutlinedButton(
                    onClick = onOpenDeviceCode,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Devices,
                        contentDescription = null,
                        tint = Color(0xFFCFD8DC),
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.ui_gv_enter_code, "google.com/device".ltr()),
                        color = Color(0xFFCFD8DC),
                        fontSize = 13.sp
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                Text(
                    text = stringResource(R.string.ui_gv_confined_note),
                    color = Color(0xFF9E9E9E),
                    fontSize = 12.sp,
                    lineHeight = 16.sp
                )

                Spacer(modifier = Modifier.height(6.dp))

                TextButton(onClick = { showManual = !showManual }) {
                    Text(
                        text = stringResource(if (showManual) R.string.ui_gv_hide_link else R.string.ui_gv_paste_link),
                        color = Color(0xFFFFB74D),
                        fontSize = 13.sp
                    )
                }

                AnimatedVisibility(visible = showManual) {
                    Column {
                        OutlinedTextField(
                            value = inputUrl,
                            onValueChange = {
                                inputUrl = it
                                errorMessage = null
                            },
                            label = { Text(stringResource(R.string.ui_gv_link_label)) },
                            placeholder = { Text(stringResource(R.string.ui_gv_link_placeholder)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Uri,
                                imeAction = ImeAction.Go
                            ),
                            keyboardActions = KeyboardActions(onGo = { submitManual() }),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = Color(0xFFFF9100),
                                unfocusedBorderColor = Color(0xFF424242),
                                focusedLabelColor = Color(0xFFFF9100),
                                cursorColor = Color(0xFFFF9100)
                            )
                        )

                        if (errorMessage != null) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Default.Warning,
                                    contentDescription = null,
                                    tint = Color(0xFFFF5252),
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = errorMessage ?: "",
                                    color = Color(0xFFFF5252),
                                    fontSize = 12.sp
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(12.dp))

                        Button(
                            onClick = submitManual,
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF424242)),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.ui_gv_open_link),
                                color = Color.White,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }
    }
}

// Standard Android system ids for clipboard edit actions
private val ALLOWED_EDIT_ACTION_IDS = setOf(
    android.R.id.copy,
    android.R.id.paste,
    android.R.id.cut,
    android.R.id.selectAll
)

/**
 * Cut/Copy/Paste/Select all titles in the device language, as Android defines them.
 * Chromium builds its menu with its OWN ids (`select_action_menu_copy`…) but with THESE
 * titles, so comparing titles is the only way to recognize its items in any language
 * without maintaining a word list.
 */
private fun editActionTitles(context: Context): Set<String> {
    val out = HashSet<String>()
    for (res in intArrayOf(android.R.string.copy, android.R.string.paste, android.R.string.cut, android.R.string.selectAll)) {
        try {
            out.add(context.getString(res).trim())
        } catch (_: Exception) {
        }
    }
    return out
}

/**
 * A selection-menu item survives only if it is a clipboard edit action. Items carrying an
 * `Intent` (Translate, Search, "Open with…", `textAssist` smart actions) open ANOTHER app,
 * which must never happen here.
 */
private fun isAllowedEditItem(item: android.view.MenuItem, allowedTitles: Set<String>): Boolean {
    if (item.intent != null) return false
    if (item.itemId == android.R.id.textAssist) return false
    if (item.itemId in ALLOWED_EDIT_ACTION_IDS) return true
    val title = item.title?.toString()?.trim() ?: return false
    return title in allowedTitles
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun GoogleVerificationWebView(
    url: String,
    onProgressChanged: (Float) -> Unit,
    host: VerificationWebViewHost
) {
    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { context ->
            val editTitles = editActionTitles(context)

            val webView = object : WebView(context) {
                override fun startActionMode(callback: android.view.ActionMode.Callback?): android.view.ActionMode? {
                    return wrapActionModeCallback(callback)?.let { super.startActionMode(it) }
                }

                override fun startActionMode(callback: android.view.ActionMode.Callback?, type: Int): android.view.ActionMode? {
                    return wrapActionModeCallback(callback)?.let { super.startActionMode(it, type) }
                }

                /**
                 * Intercepts the text-selection menu and keeps ONLY the clipboard options
                 * (Copy/Paste/Cut/Select all), removing "Web search", "Share", "Translate",
                 * etc. regardless of the device language.
                 */
                private fun wrapActionModeCallback(callback: android.view.ActionMode.Callback?): android.view.ActionMode.Callback? {
                    if (callback == null) return null
                    // Callback2 (not plain Callback): keeps the floating toolbar next to the
                    // selected text instead of at the top of the screen (onGetContentRect).
                    return object : android.view.ActionMode.Callback2() {
                        override fun onGetContentRect(mode: android.view.ActionMode?, view: View?, outRect: android.graphics.Rect?) {
                            if (callback is android.view.ActionMode.Callback2) {
                                callback.onGetContentRect(mode, view, outRect)
                            } else {
                                super.onGetContentRect(mode, view, outRect)
                            }
                        }

                        override fun onCreateActionMode(mode: android.view.ActionMode?, menu: android.view.Menu?): Boolean {
                            val res = callback.onCreateActionMode(mode, menu)
                            menu?.let { filterMenu(it) }
                            return res
                        }

                        override fun onPrepareActionMode(mode: android.view.ActionMode?, menu: android.view.Menu?): Boolean {
                            val res = callback.onPrepareActionMode(mode, menu)
                            menu?.let { filterMenu(it) }
                            return res
                        }

                        override fun onActionItemClicked(mode: android.view.ActionMode?, item: android.view.MenuItem?): Boolean {
                            if (item == null || !isAllowedEditItem(item, editTitles)) {
                                return true // Consume without running an external search
                            }
                            return callback.onActionItemClicked(mode, item)
                        }

                        override fun onDestroyActionMode(mode: android.view.ActionMode?) {
                            callback.onDestroyActionMode(mode)
                        }
                    }
                }

                private fun filterMenu(m: android.view.Menu) {
                    for (i in m.size() - 1 downTo 0) {
                        if (i >= m.size()) continue
                        val item = m.getItem(i)
                        if (!isAllowedEditItem(item, editTitles)) {
                            // Hide instead of removing by id: Chromium may repeat ids and
                            // `removeItem` would remove the FIRST item with that id, not this one.
                            item.isVisible = false
                            item.isEnabled = false
                        }
                    }
                }
            }

            webView.apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )

                // Google autofill: its menu has "Manage passwords", which opens Google's
                // password manager. It is not needed here.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
                }

                try {
                    val cm = CookieManager.getInstance()
                    cm.setAcceptCookie(true)
                    // Safe because shouldInterceptRequest strictly blocks every host outside the
                    // Google verification allowlist; it keeps SSO between accounts.google.com,
                    // myaccount.google.com, gds.google.com and reCAPTCHA from getting stuck.
                    cm.setAcceptThirdPartyCookies(this, true)
                } catch (_: Exception) {
                }

                // ── WebView security settings ──
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = false
                    setSupportMultipleWindows(false)
                    javaScriptCanOpenWindowsAutomatically = false
                    allowFileAccess = false
                    allowContentAccess = false
                    allowFileAccessFromFileURLs = false
                    allowUniversalAccessFromFileURLs = false
                    setGeolocationEnabled(false)
                    mediaPlaybackRequiresUserGesture = false

                    val defaultUa = try {
                        WebSettings.getDefaultUserAgent(context)
                    } catch (_: Exception) {
                        null
                    }
                    // Chrome for Android with the device's REAL WebView version.
                    // See chromeLikeUserAgent.
                    userAgentString = GoogleVerificationPolicy.chromeLikeUserAgent(defaultUa)
                    cacheMode = WebSettings.LOAD_DEFAULT
                    mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW

                    // Hide X-Requested-With and align Client Hints with real Chrome to avoid
                    // login / video-verification blocks such as "insecure browser".
                    try {
                        if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
                            WebSettingsCompat.setRequestedWithHeaderOriginAllowList(this, emptySet())
                        }
                        if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
                            val majorStr = GoogleVerificationPolicy.extractChromeMajorVersion(defaultUa).toString()
                            val fullVersion = "$majorStr.0.0.0"
                            val brands = listOf(
                                UserAgentMetadata.BrandVersion.Builder()
                                    .setBrand("Chromium")
                                    .setMajorVersion(majorStr)
                                    .setFullVersion(fullVersion)
                                    .build(),
                                UserAgentMetadata.BrandVersion.Builder()
                                    .setBrand("Google Chrome")
                                    .setMajorVersion(majorStr)
                                    .setFullVersion(fullVersion)
                                    .build()
                            )
                            val metadata = UserAgentMetadata.Builder()
                                .setBrandVersionList(brands)
                                .setFullVersion(fullVersion)
                                .setPlatform("Android")
                                .setMobile(true)
                                .build()
                            WebSettingsCompat.setUserAgentMetadata(this, metadata)
                        }
                    } catch (_: Exception) {
                    }
                }

                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        val req = request ?: return true
                        val reqUrl = req.url?.toString() ?: return true
                        val scheme = req.url?.scheme?.lowercase(java.util.Locale.ROOT)

                        // 0. The SMS of the QR verification: not navigation but a separate request,
                        //    accepted only from /devicephoneverification. It may arrive as
                        //    `sms:`/`smsto:` or as an SMS `intent:`; any other `intent:` is
                        //    still blocked further down.
                        val intentSms = if (scheme == "intent") GoogleVerificationPolicy.parseSmsHandoff(reqUrl) else null
                        if (scheme == "sms" || scheme == "smsto" || intentSms != null) {
                            if (!GoogleVerificationPolicy.isSmsHandoffContext(view?.url)) {
                                host.onInvalidSmsRequest(reqUrl, "outside the QR verification")
                                return true
                            }
                            val sms = intentSms ?: GoogleVerificationPolicy.parseSmsHandoff(reqUrl)
                            if (sms == null) {
                                host.onInvalidSmsRequest(reqUrl, "invalid format")
                            } else {
                                host.onSmsRequested(sms)
                            }
                            return true
                        }

                        // 1. REQUIRED: validate strictly before anything else
                        val navAllowed = if (req.isForMainFrame) {
                            GoogleVerificationPolicy.isNavigationAllowed(reqUrl)
                        } else {
                            GoogleVerificationPolicy.isSubframeNavigationAllowed(reqUrl)
                        }
                        if (!navAllowed) {
                            host.onNavigationBlocked(
                                reqUrl,
                                if (req.isForMainFrame) "navigation" else "frame",
                                isMainFrame = req.isForMainFrame
                            )
                            return true
                        }

                        // 2. Only if the navigation is valid, check whether it completed successfully
                        if (req.isForMainFrame && GoogleVerificationPolicy.isVerificationSuccess(reqUrl)) {
                            host.onVerificationComplete()
                            return false // Allow rendering the success page on accounts.google.com
                        }

                        // 3. Allow it inside the WebView
                        return false
                    }

                    override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                        val reqUrl = request?.url?.toString() ?: return null

                        // Defense in depth: main frame
                        if (request.isForMainFrame) {
                            if (!GoogleVerificationPolicy.isNavigationAllowed(reqUrl)) {
                                host.onResourceBlocked(reqUrl, mainFrame = true)
                                return forbidden()
                            }
                        } else {
                            // Subresources (scripts, css, images, XHR, frames)
                            if (!GoogleVerificationPolicy.isResourceAllowed(reqUrl)) {
                                host.onResourceBlocked(reqUrl, mainFrame = false)
                                return forbidden()
                            }
                        }

                        return super.shouldInterceptRequest(view, request)
                    }

                    override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                        // NEVER ignore SSL errors
                        handler?.cancel()
                        Toast.makeText(context, context.getString(R.string.ui_gv_ssl_error), Toast.LENGTH_SHORT).show()
                    }

                    override fun onPageStarted(view: WebView?, startingUrl: String?, favicon: android.graphics.Bitmap?) {
                        super.onPageStarted(view, startingUrl, favicon)
                        // Guard against POST or internal redirects not caught by shouldOverrideUrlLoading
                        if (startingUrl != null && !GoogleVerificationPolicy.isNavigationAllowed(startingUrl)) {
                            view?.stopLoading()
                            host.onUnauthorizedPageStarted(startingUrl)
                        }
                    }

                    override fun onPageCommitVisible(view: WebView?, committedUrl: String?) {
                        super.onPageCommitVisible(view, committedUrl)
                        if (committedUrl != null && !GoogleVerificationPolicy.isNavigationAllowed(committedUrl)) {
                            view?.stopLoading()
                            view?.loadUrl("about:blank")
                            host.onUnauthorizedPageStarted(committedUrl)
                        }
                    }

                    override fun doUpdateVisitedHistory(view: WebView?, visitedUrl: String?, isReload: Boolean) {
                        super.doUpdateVisitedHistory(view, visitedUrl, isReload)
                        if (visitedUrl != null && !GoogleVerificationPolicy.isNavigationAllowed(visitedUrl)) {
                            view?.stopLoading()
                            host.onUnauthorizedPageStarted(visitedUrl)
                        }
                    }

                    override fun onPageFinished(view: WebView?, finishedUrl: String?) {
                        super.onPageFinished(view, finishedUrl)
                        host.onPageLoaded(finishedUrl)
                        if (GoogleVerificationPolicy.isVerificationSuccess(finishedUrl)) {
                            host.onVerificationComplete()
                        }
                    }

                    /**
                     * The renderer died (crash or killed by the system for memory). If `true` is
                     * not returned, Android kills the WHOLE Nivut process, which is the same
                     * one as the VPN and Accessibility. API 26+.
                     */
                    override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                        val crashed = try {
                            detail?.didCrash() == true
                        } catch (_: Exception) {
                            false
                        }
                        host.onRendererGone(crashed)
                        return true
                    }
                }

                webChromeClient = object : WebChromeClient() {
                    override fun onProgressChanged(view: WebView?, newProgress: Int) {
                        onProgressChanged(newProgress / 100f)
                    }

                    override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?): Boolean {
                        // Strictly block popups and window.open
                        return false
                    }

                    override fun onCloseWindow(window: WebView?) {
                        // The Google page asked to close itself (window.close()).
                        host.onCloseRequested()
                    }

                    override fun onGeolocationPermissionsShowPrompt(origin: String?, callback: android.webkit.GeolocationPermissions.Callback?) {
                        callback?.invoke(origin, false, false)
                    }

                    override fun onPermissionRequest(request: PermissionRequest?) {
                        val req = request ?: return
                        val wantsVideo = req.resources?.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE) == true
                        val currentPageUrl = this@apply.url
                        if (wantsVideo && GoogleVerificationPolicy.isVideoCaptureAllowed(req.origin?.toString(), currentPageUrl)) {
                            host.onVideoCapturePermissionRequested(req, currentPageUrl)
                        } else {
                            try {
                                req.deny()
                            } catch (_: Exception) {
                            }
                            host.onPermissionDenied(req.origin?.toString(), req.resources)
                        }
                    }

                    override fun onPermissionRequestCanceled(request: PermissionRequest?) {
                        host.onPermissionRequestCanceled(request)
                    }

                    override fun onShowFileChooser(
                        webView: WebView?,
                        filePathCallback: android.webkit.ValueCallback<Array<Uri>>?,
                        fileChooserParams: FileChooserParams?
                    ): Boolean {
                        // Cancel AND return true: with `false` Android answers again on its own
                        // and the page receives two answers.
                        filePathCallback?.onReceiveValue(null)
                        return true
                    }

                    override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                        result?.cancel()
                        return true
                    }

                    override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                        result?.cancel()
                        return true
                    }

                    override fun onJsPrompt(
                        view: WebView?,
                        url: String?,
                        message: String?,
                        defaultValue: String?,
                        result: JsPromptResult?
                    ): Boolean {
                        result?.cancel()
                        return true
                    }
                }

                setDownloadListener { downloadUrl, _, _, _, _ ->
                    host.onNavigationBlocked(downloadUrl, "download", isMainFrame = true)
                    Toast.makeText(context, context.getString(R.string.ui_gv_download_blocked), Toast.LENGTH_SHORT).show()
                }

                host.onWebViewCreated(this)

                val saved = host.takeSavedState()
                val restored = if (saved != null) {
                    try {
                        restoreState(saved) != null
                    } catch (_: Exception) {
                        false
                    }
                } else {
                    false
                }
                if (!restored) loadUrl(url)
            }
        },
        onRelease = { wv -> host.onWebViewReleased(wv) }
    )
}

private fun forbidden(): WebResourceResponse =
    WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", emptyMap(), null)

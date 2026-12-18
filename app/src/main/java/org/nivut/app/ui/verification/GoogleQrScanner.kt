package org.nivut.app.ui.verification

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.UserManager
import android.util.Log
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import org.nivut.app.ui.theme.mikudColors
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import org.nivut.app.R
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.nivut.app.mdm.GoogleVerificationPolicy
import org.nivut.app.mdm.Layer3Audit
import org.nivut.app.util.QrLuminanceDecoder
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.delay

/**
 * The confined viewer's own QR scanner.
 *
 * Why the system camera is not enough:
 *  - On Android 12+ a web link goes to the DEFAULT BROWSER unless the app is approved for that
 *    domain. Nivut cannot verify `accounts.google.com`, so the camera opened the suspended
 *    browser ("app paused by the administrator") and the Manifest `intent-filter` was never
 *    used. It can be approved by hand over ADB (`pm set-app-links-user-selection`), but that
 *    does not scale to a fleet.
 *  - Several fleet devices (keypad phones, Go editions) have no QR reader in the camera.
 *
 * What it does: CameraX + ZXing ([QrLuminanceDecoder]), no Google services and no network.
 * It only accepts a link that [GoogleVerificationPolicy.isNavigationAllowed] lets through;
 * any other QR is ignored with a notice and scanning continues. The image is never stored:
 * each frame is analyzed and discarded.
 *
 * Camera permission: Nivut is Device Owner, so it grants itself the permission (same
 * mechanism as `PolicyManager.autoGrantDeclaredPermissions`). If the camera is disabled by
 * administrator policy it is NOT touched: the user is told instead.
 */
private const val TAG = "NivutVerif"

/** Minimum gap between decode attempts: decoding 720p takes 50-100 ms on a Snapdragon 215. */
private const val MIN_DECODE_INTERVAL_MS = 120L

/** Every N attempts, decode with more effort (and with inverted colors). */
private const val TRY_HARDER_EVERY = 4

/** Avoids repeating the "this QR is not from Google" notice on every frame. */
private const val REJECT_NOTICE_MS = 2500L

@Composable
fun GoogleQrScannerScreen(
    onVerificationUrl: (String) -> Unit,
    onFidoUri: (String) -> Unit = {},
    onCancel: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentOnUrl by rememberUpdatedState(onVerificationUrl)
    val currentOnFido by rememberUpdatedState(onFidoUri)

    val blockedByPolicy = remember { isCameraBlockedByPolicy(context) }
    var hasPermission by remember { mutableStateOf(hasCameraPermission(context)) }
    var permissionAsked by remember { mutableStateOf(false) }
    var cameraError by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasPermission = granted || hasCameraPermission(context)
    }

    LaunchedEffect(blockedByPolicy) {
        if (blockedByPolicy || hasPermission) return@LaunchedEffect
        // 1) Device Owner: grants it to itself, no dialog.
        if (selfGrantCameraIfDeviceOwner(context) && hasCameraPermission(context)) {
            hasPermission = true
            return@LaunchedEffect
        }
        // 2) Otherwise, the normal system dialog (once per screen).
        if (!permissionAsked) {
            permissionAsked = true
            try {
                permissionLauncher.launch(Manifest.permission.CAMERA)
            } catch (e: Exception) {
                cameraError = context.getString(R.string.ui_qr_permission_request_failed)
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        when {
            blockedByPolicy -> ScannerMessage(
                text = stringResource(R.string.ui_qr_blocked),
                onCancel = onCancel
            )

            !hasPermission -> {
                val retry: () -> Unit = {
                    if (selfGrantCameraIfDeviceOwner(context) && hasCameraPermission(context)) {
                        hasPermission = true
                    } else {
                        try {
                            permissionLauncher.launch(Manifest.permission.CAMERA)
                        } catch (_: Exception) {
                        }
                    }
                }
                ScannerMessage(
                    text = if (permissionAsked) {
                        stringResource(R.string.ui_qr_no_permission)
                    } else {
                        stringResource(R.string.ui_qr_preparing)
                    },
                    onCancel = onCancel,
                    onRetry = if (permissionAsked) retry else null
                )
            }

            cameraError != null -> ScannerMessage(
                text = cameraError ?: "",
                onCancel = onCancel
            )

            else -> {
                val previewView = remember {
                    PreviewView(context).apply {
                        scaleType = PreviewView.ScaleType.FILL_CENTER
                        // TextureView: the mode that works best with Compose and older devices
                        // (SurfaceView sometimes turns black inside AndroidView).
                        implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                        keepScreenOn = true
                    }
                }

                AndroidView(
                    factory = { previewView },
                    modifier = Modifier.fillMaxSize()
                )

                DisposableEffect(lifecycleOwner) {
                    val mainHandler = Handler(Looper.getMainLooper())
                    val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()
                    val delivered = AtomicBoolean(false)
                    // If the user cancels before CameraX finishes starting, the callback still
                    // arrives: without this flag the camera stayed bound to the Activity
                    // (on, with no preview) until the viewer was closed.
                    val disposed = AtomicBoolean(false)
                    var provider: ProcessCameraProvider? = null
                    val providerFuture = ProcessCameraProvider.getInstance(context)

                    providerFuture.addListener({
                        if (disposed.get()) return@addListener
                        try {
                            val p = providerFuture.get()
                            provider = p

                            val selector = pickCamera(p)
                            if (selector == null) {
                                cameraError = context.getString(R.string.ui_qr_no_camera)
                                return@addListener
                            }

                            val preview = Preview.Builder().build()
                            preview.setSurfaceProvider(previewView.surfaceProvider)

                            val analysis = ImageAnalysis.Builder()
                                .setResolutionSelector(
                                    ResolutionSelector.Builder()
                                        .setResolutionStrategy(
                                            ResolutionStrategy(
                                                Size(1280, 720),
                                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                                            )
                                        )
                                        .build()
                                )
                                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                .build()

                            val appContext = context.applicationContext
                            analysis.setAnalyzer(
                                analysisExecutor,
                                QrFrameAnalyzer(
                                    context = appContext,
                                    delivered = delivered,
                                    onAccepted = { url -> mainHandler.post { currentOnUrl(url) } },
                                    onFido = { fidoUri -> mainHandler.post { currentOnFido(fidoUri) } },
                                    onRejected = { raw, msg ->
                                        if (isGoogleDomainQr(raw)) {
                                            val candidate = if ("://" in raw) raw else "https://$raw"
                                            val shown = GoogleVerificationPolicy.describeForLog(candidate)
                                            Layer3Audit.anotar(
                                                appContext,
                                                "verificacion-google",
                                                appContext.packageName,
                                                "qr-scanner",
                                                "Google QR rejected: $shown",
                                                true
                                            )
                                        }
                                        mainHandler.post { notice = msg }
                                    }
                                )
                            )

                            p.unbindAll()
                            p.bindToLifecycle(lifecycleOwner, selector, preview, analysis)
                        } catch (e: Exception) {
                            Log.w(TAG, "Could not open the camera: ${e.javaClass.simpleName}: ${e.message}")
                            cameraError = context.getString(R.string.ui_qr_open_failed, e.javaClass.simpleName)
                        }
                    }, ContextCompat.getMainExecutor(context))

                    onDispose {
                        disposed.set(true)
                        try {
                            provider?.unbindAll()
                        } catch (_: Exception) {
                        }
                        analysisExecutor.shutdown()
                        mainHandler.removeCallbacksAndMessages(null)
                    }
                }

                LaunchedEffect(notice) {
                    if (notice != null) {
                        delay(REJECT_NOTICE_MS + 2000L)
                        notice = null
                    }
                }

                ScannerOverlay(notice = notice, onCancel = onCancel)
            }
        }
    }
}

/**
 * Analyzes each frame. Runs on its own thread (never the main one) and ALWAYS closes the
 * frame: an unclosed `ImageProxy` stalls the whole camera.
 */
private class QrFrameAnalyzer(
    private val context: Context,
    private val delivered: AtomicBoolean,
    private val onAccepted: (String) -> Unit,
    private val onFido: (String) -> Unit,
    private val onRejected: (String, String) -> Unit
) : ImageAnalysis.Analyzer {

    private var buffer = ByteArray(0)
    private var lastAttemptAt = 0L
    private var attempts = 0
    private var lastRejectNoticeAt = 0L

    override fun analyze(image: ImageProxy) {
        try {
            if (delivered.get()) return
            val now = SystemClock.elapsedRealtime()
            if (now - lastAttemptAt < MIN_DECODE_INTERVAL_MS) return
            lastAttemptAt = now

            val plane = image.planes.firstOrNull() ?: return
            val width = image.width
            val height = image.height
            val rowStride = plane.rowStride
            if (width <= 0 || height <= 0 || rowStride < width) return

            val needed = rowStride * height
            if (buffer.size < needed) buffer = ByteArray(needed)
            val src = plane.buffer
            src.rewind()
            val count = minOf(src.remaining(), needed)
            if (count < rowStride * (height - 1) + width) return
            src.get(buffer, 0, count)

            attempts++
            val text = QrLuminanceDecoder.decode(
                buffer, rowStride, width, height,
                tryHarder = attempts % TRY_HARDER_EVERY == 0
            ) ?: return

            val trimmed = text.trim()
            val fidoUri = GoogleVerificationPolicy.parseFidoHybridUri(trimmed)
            if (fidoUri != null) {
                if (delivered.compareAndSet(false, true)) {
                    Log.i(TAG, "FIDO passkey QR accepted: ${GoogleVerificationPolicy.describeForLog(fidoUri)}")
                    onFido(fidoUri)
                }
                return
            }
            val normalized = GoogleVerificationPolicy.normalizeManualInputUrl(trimmed)
            if (normalized != null) {
                if (delivered.compareAndSet(false, true)) {
                    Log.i(TAG, "QR accepted: ${GoogleVerificationPolicy.describeForLog(normalized)}")
                    onAccepted(normalized)
                }
            } else if (now - lastRejectNoticeAt > REJECT_NOTICE_MS) {
                lastRejectNoticeAt = now
                val forLog = if ("://" in trimmed) trimmed else "https://$trimmed"
                Log.i(TAG, "QR ignored: ${GoogleVerificationPolicy.describeForLog(forLog)}")
                onRejected(trimmed, rejectionMessage(context, trimmed))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error reading a frame: ${e.message}")
        } finally {
            image.close()
        }
    }
}

private fun isGoogleDomainQr(text: String): Boolean {
    val withScheme = if ("://" in text) text else "https://$text"
    val parsed = GoogleVerificationPolicy.parseStrictUri(withScheme) ?: return false
    val host = parsed.host ?: return false
    return host == "g.co" ||
            host == "google.com" ||
            host.endsWith(".google.com") ||
            host.endsWith(".app.google")
}

private fun rejectionMessage(context: Context, text: String): String {
    val lower = text.lowercase(Locale.ROOT)
    return when {
        lower.startsWith("fido:") ->
            context.getString(R.string.ui_qr_reject_fido)
        isGoogleDomainQr(text) ->
            context.getString(R.string.ui_qr_reject_google)
        else ->
            context.getString(R.string.ui_qr_reject_other)
    }
}

@Composable
private fun ScannerOverlay(notice: String?, onCancel: () -> Unit) {
    BoxWithConstraints(
        modifier = Modifier.fillMaxSize()
    ) {
        val outerPad = if (maxHeight < 280.dp) 8.dp else 16.dp
        val reticleSize = minOf(
            (maxWidth - outerPad * 2) * 0.65f,
            (maxHeight - outerPad * 2 - 136.dp).coerceAtLeast(88.dp)
        ).coerceIn(88.dp, 220.dp)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(outerPad),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = stringResource(R.string.ui_qr_aim),
                color = Color.White,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xAA000000), RoundedCornerShape(8.dp))
                    .padding(10.dp)
            )

            Box(
                modifier = Modifier
                    .size(reticleSize)
                    .border(3.dp, mikudColors().acc, RoundedCornerShape(16.dp))
            )

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (notice != null) {
                    Text(
                        text = notice,
                        color = mikudColors().acc,
                        fontSize = 13.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xCC000000), RoundedCornerShape(8.dp))
                            .padding(10.dp)
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                }
                Button(
                    onClick = onCancel,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF424242)),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text(stringResource(R.string.ui_cancel), color = Color.White)
                }
            }
        }
    }
}

@Composable
private fun ScannerMessage(text: String, onCancel: () -> Unit, onRetry: (() -> Unit)? = null) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = Icons.Default.Warning,
            contentDescription = null,
            tint = mikudColors().acc,
            modifier = Modifier.size(40.dp)
        )
        Spacer(modifier = Modifier.height(12.dp))
        Text(text = text, color = Color.White, fontSize = 15.sp, textAlign = TextAlign.Center)
        Spacer(modifier = Modifier.height(20.dp))
        if (onRetry != null) {
            Button(
                onClick = onRetry,
                colors = ButtonDefaults.buttonColors(containerColor = mikudColors().acc),
                shape = RoundedCornerShape(8.dp)
            ) {
                Text(stringResource(R.string.ui_retry), color = mikudColors().onAcc, fontWeight = FontWeight.Bold)
            }
            Spacer(modifier = Modifier.height(8.dp))
        }
        Button(
            onClick = onCancel,
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF424242)),
            shape = RoundedCornerShape(8.dp)
        ) {
            Text(stringResource(R.string.ui_back), color = Color.White)
        }
    }
}

private fun pickCamera(provider: ProcessCameraProvider): CameraSelector? {
    val candidates = listOf(CameraSelector.DEFAULT_BACK_CAMERA, CameraSelector.DEFAULT_FRONT_CAMERA)
    for (selector in candidates) {
        try {
            if (provider.hasCamera(selector)) return selector
        } catch (_: Exception) {
        }
    }
    return null
}

internal fun hasCameraPermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

/**
 * The administrator can turn the camera off in two ways: `setCameraDisabled` (the classic one)
 * and, since Android 14, the `no_camera` restriction (`DISALLOW_CAMERA`, hidden in the SDK, hence
 * the literal, same as in `PolicyManager`). If either is set, the scanner leaves the camera alone.
 */
internal fun isCameraBlockedByPolicy(context: Context): Boolean = try {
    val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
    val um = context.getSystemService(Context.USER_SERVICE) as? UserManager
    (dpm?.getCameraDisabled(null) == true) || (um?.hasUserRestriction("no_camera") == true)
} catch (_: Exception) {
    false
}

internal fun selfGrantCameraIfDeviceOwner(context: Context): Boolean = try {
    val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
    if (dpm != null && dpm.isDeviceOwnerApp(context.packageName)) {
        val admin = ComponentName(context, org.nivut.app.receiver.NivutAdminReceiver::class.java)
        dpm.setPermissionGrantState(
            admin,
            context.packageName,
            Manifest.permission.CAMERA,
            DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
        )
    } else {
        false
    }
} catch (e: Exception) {
    Log.w(TAG, "Could not self-grant the camera: ${e.message}")
    false
}

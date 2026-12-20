package org.nivut.app.ui.emergency

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.res.stringResource
import org.nivut.app.R
import org.nivut.app.ui.theme.mikudColors
import org.nivut.app.mdm.DeviceRelease
import org.nivut.app.security.SosRelease
import org.nivut.app.security.LockoutState
import org.nivut.app.ui.verification.GoogleQrScannerScreen
import org.nivut.app.util.QrEncoder
import kotlinx.coroutines.delay
import androidx.lifecycle.repeatOnLifecycle
import java.util.concurrent.atomic.AtomicBoolean

class EmergencyActivity : ComponentActivity() {

    private val purging = AtomicBoolean(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Protect this screen from screenshots and screen recording.
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)

        setContent {
            EmergencyScreen(
                onPurgeSuccess = {
                    executeFullPurge()
                }
            )
        }
    }

    private fun executeFullPurge() {
        if (!purging.compareAndSet(false, true)) return
        val appCtx = applicationContext

        Toast.makeText(appCtx, appCtx.getString(R.string.ui_emerg_purge_start), Toast.LENGTH_LONG).show()

        Thread({
            val released = try {
                DeviceRelease.releaseAndPrepareUninstall(appCtx, promptUninstall = false)
            } catch (e: Exception) {
                e.printStackTrace()
                false
            }

            runOnUiThread {
                val msg = if (released) {
                    appCtx.getString(R.string.ui_emerg_purge_done)
                } else {
                    appCtx.getString(R.string.ui_emerg_purge_partial)
                }
                Toast.makeText(appCtx, msg, Toast.LENGTH_LONG).show()
                if (!isFinishing && !isDestroyed) {
                    finishAffinity()
                }
            }
        }, "EmergencyPurge").start()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EmergencyScreen(onPurgeSuccess: () -> Unit) {
    val context = LocalContext.current
    val mk = mikudColors()

    val configured = remember { SosRelease.isConfigured() }

    var showScanner by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf("") }
    var lockoutTimeRemaining by remember { mutableLongStateOf(0L) }

    // El desafío se genera una sola vez por pantalla (se persiste y se reutiliza mientras dure la
    // ventana). `refresh` fuerza regenerarlo ("desafío nuevo").
    var refresh by remember { mutableIntStateOf(0) }
    val challengeText = remember(configured, refresh) {
        if (configured) SosRelease.challengeText(context) else ""
    }
    val dictation = remember(configured, refresh) {
        if (configured) SosRelease.challengeDictation(context) else ""
    }
    val qr = remember(challengeText) {
        if (challengeText.isNotEmpty()) QrEncoder.encode(challengeText, 640) else null
    }

    fun updateLockoutState() {
        if (!configured) return
        when (val state = SosRelease.lockoutState(context)) {
            is LockoutState.Locked -> {
                lockoutTimeRemaining = state.remainingMs
                errorMessage = context.getString(R.string.ui_entry_blocked_secs, state.remainingMs / 1000)
            }
            LockoutState.Open -> {
                lockoutTimeRemaining = 0
                if (errorMessage.startsWith(context.getString(R.string.ui_entry_blocked))) {
                    errorMessage = ""
                }
            }
        }
    }

    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner, configured) {
        if (!configured) return@LaunchedEffect
        lifecycleOwner.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (true) {
                updateLockoutState()
                delay(if (lockoutTimeRemaining > 0) 1000L else 3000L)
            }
        }
    }

    fun handleResponse(scanned: String) {
        showScanner = false
        when (val r = SosRelease.verifyResponse(context, scanned)) {
            is SosRelease.Result.Success -> onPurgeSuccess()
            is SosRelease.Result.Locked -> {
                lockoutTimeRemaining = r.remainingMs
                errorMessage = context.getString(R.string.ui_entry_blocked_secs, r.remainingMs / 1000)
            }
            is SosRelease.Result.Failed -> {
                errorMessage = context.getString(
                    when (r.reason) {
                        SosRelease.FailReason.BAD_FORMAT -> R.string.ui_emerg_sos_err_format
                        SosRelease.FailReason.NO_CHALLENGE -> R.string.ui_emerg_sos_err_nochallenge
                        SosRelease.FailReason.NONCE_MISMATCH -> R.string.ui_emerg_sos_err_mismatch
                        SosRelease.FailReason.DEVICE_MISMATCH -> R.string.ui_emerg_sos_err_mismatch
                        SosRelease.FailReason.EXPIRED -> R.string.ui_emerg_sos_err_expired
                        SosRelease.FailReason.BAD_SIGNATURE -> R.string.ui_emerg_sos_err_signature
                        SosRelease.FailReason.NOT_CONFIGURED -> R.string.ui_emerg_sos_unavailable
                    }
                )
                // Una respuesta vencida ya rotó el desafío: refrescar lo que se muestra.
                if (r.reason == SosRelease.FailReason.EXPIRED) refresh++
            }
        }
    }

    if (showScanner) {
        GoogleQrScannerScreen(
            onVerificationUrl = { handleResponse(it) },
            onCancel = { showScanner = false }
        )
        return
    }

    val scrollState = rememberScrollState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(mk.gateBrush)
            .verticalScroll(scrollState)
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        // Header
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(top = 24.dp)
        ) {
            Text(
                text = stringResource(R.string.ui_emerg_title),
                color = mk.acc,
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = stringResource(R.string.ui_emerg_warning_title).uppercase(),
                color = Color.White,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.ui_emerg_warning),
                color = Color.LightGray,
                fontSize = 14.sp,
                textAlign = TextAlign.Center
            )
        }

        if (!configured) {
            // Build without a support public key: no emergency release is possible.
            Text(
                text = stringResource(R.string.ui_emerg_sos_unavailable),
                color = Color.White,
                fontSize = 14.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color.White.copy(alpha = 0.08f))
                    .padding(16.dp)
            )
        } else {
            Text(
                text = stringResource(R.string.ui_emerg_sos_instructions),
                color = Color.LightGray,
                fontSize = 13.sp,
                textAlign = TextAlign.Center
            )

            // Challenge QR
            if (qr != null) {
                Image(
                    bitmap = qr,
                    contentDescription = stringResource(R.string.ui_emerg_sos_challenge_label),
                    modifier = Modifier
                        .size(240.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color.White)
                        .padding(10.dp)
                )
            }

            // Dictation fallback (selectable so support can copy it).
            Text(
                text = stringResource(R.string.ui_emerg_sos_challenge_label),
                color = mk.acc,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold
            )
            SelectionContainer {
                Text(
                    text = dictation,
                    color = Color.White,
                    fontSize = 13.sp,
                    fontFamily = FontFamily.Monospace,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            TextButton(onClick = { refresh++ }, enabled = lockoutTimeRemaining <= 0) {
                Text(
                    text = stringResource(R.string.ui_emerg_sos_regenerate),
                    color = if (lockoutTimeRemaining <= 0) mk.acc else Color.Gray,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp
                )
            }

            if (errorMessage.isNotEmpty()) {
                Text(
                    text = errorMessage,
                    color = mk.acc,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center
                )
            }

            Button(
                onClick = { if (lockoutTimeRemaining <= 0) { errorMessage = ""; showScanner = true } },
                enabled = lockoutTimeRemaining <= 0,
                colors = ButtonDefaults.buttonColors(
                    containerColor = mk.acc,
                    contentColor = mk.onAcc,
                    disabledContainerColor = Color.Gray,
                    disabledContentColor = Color.DarkGray
                ),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
            ) {
                Text(
                    text = stringResource(R.string.ui_emerg_sos_scan_response),
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        TextButton(
            onClick = {
                try {
                    val dialIntent = android.content.Intent(android.content.Intent.ACTION_DIAL).apply {
                        addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(dialIntent)
                } catch (e: Exception) {
                    e.printStackTrace()
                    Toast.makeText(context, context.getString(R.string.ui_open_dialer_error), Toast.LENGTH_SHORT).show()
                }
            }
        ) {
            Text(
                text = "📞 " + stringResource(R.string.ui_emergency_call),
                color = Color.White,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp
            )
        }

        Spacer(modifier = Modifier.height(12.dp))
    }
}

package org.nivut.app.ui.auth

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.LayoutDirection
import org.nivut.app.R
import org.nivut.app.security.PinManager
import org.nivut.app.security.SessionManager
import org.nivut.app.ui.dashboard.DashboardActivity

class SetupPinActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        
        // Protect this screen from screenshots and screen recording
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)

        org.nivut.app.provisioning.RomAutoEnroll.seedPinIfNeeded(this)

        // Already configured: redirect to LoginActivity
        if (PinManager.isPinConfigured(this)) {
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
            return
        }

        // Block the back button
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Do nothing: setup cannot be skipped
            }
        })

        setContent {
            SetupPinScreen(
                onPinSet = { pin ->
                    PinManager.saveAdminPin(this, pin)
                    
                    Toast.makeText(this, getString(R.string.ui_setup_pin_set), Toast.LENGTH_SHORT).show()
                    SessionManager.openSession()
                    startActivity(Intent(this, DashboardActivity::class.java))
                    finish()
                }
            )
        }
    }
}

@Composable
fun SetupPinScreen(onPinSet: (String) -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var isDeviceOwner by remember {
        val dpm = context.getSystemService(android.content.Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
        mutableStateOf(dpm.isDeviceOwnerApp(context.packageName))
    }
    var showMultimediaDialog by remember { mutableStateOf(false) }

    var pin1 by remember { mutableStateOf("") }
    var pin2 by remember { mutableStateOf("") }
    var isConfirming by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf("") }
    
    val activePin = if (isConfirming) pin2 else pin1
    val headerText = stringResource(if (isConfirming) R.string.ui_setup_pin_confirm else R.string.ui_setup_pin_title)
    val subtext = stringResource(if (isConfirming) R.string.ui_setup_pin_confirm_hint else R.string.ui_setup_pin_hint)
    val pinLengthError = stringResource(R.string.ui_pin_length_error)
    val pinWeakError = stringResource(R.string.ui_pin_weak)
    val pinMismatchError = stringResource(R.string.ui_pin_mismatch)

    // Dark-mode colors
    val navyDark = Color(0xFF0E141B)
    val compacto = androidx.compose.ui.platform.LocalConfiguration.current.let { it.screenWidthDp < 360 || it.screenHeightDp < 600 }
    val navyMedium = Color(0xFF1A222C)
    val accentOrange = Color(0xFFF5C438)
    val alertRed = Color(0xFFF87171)

    val scrollState = rememberScrollState()
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(navyDark)
            .verticalScroll(scrollState)
            .focusRequester(focusRequester)
            .focusable()
            .onKeyEvent { keyEvent ->
                if (keyEvent.type == KeyEventType.KeyDown) {
                    errorMessage = ""
                    when (keyEvent.key) {
                        Key.Backspace -> {
                            if (isConfirming) {
                                if (pin2.isNotEmpty()) pin2 = pin2.dropLast(1)
                            } else {
                                if (pin1.isNotEmpty()) pin1 = pin1.dropLast(1)
                            }
                            true
                        }
                        Key.Enter, Key.NumPadEnter, Key.DirectionCenter -> {
                            if (!isConfirming) {
                                if (pin1.length !in 4..16) {
                                    errorMessage = pinLengthError
                                } else if (PinManager.isTrivialPin(pin1)) {
                                    // The physical-keyboard / Enter path must apply the same weak-PIN
                                    // check as the on-screen "OK" button.
                                    errorMessage = pinWeakError
                                } else {
                                    isConfirming = true
                                }
                            } else {
                                if (pin1 == pin2) {
                                    onPinSet(pin1)
                                } else {
                                    errorMessage = pinMismatchError
                                    isConfirming = false
                                    pin1 = ""
                                    pin2 = ""
                                }
                            }
                            true
                        }
                        Key.Escape -> {
                            if (isConfirming) pin2 = "" else pin1 = ""
                            true
                        }
                        else -> {
                            val codePoint = keyEvent.utf16CodePoint
                            if (codePoint > 0) {
                                val char = codePoint.toChar()
                                if (char.isDigit()) {
                                    if (isConfirming) {
                                        if (pin2.length < 16) pin2 += char
                                    } else {
                                        if (pin1.length < 16) pin1 += char
                                    }
                                    true
                                } else if (char == 'c' || char == 'C') {
                                    if (isConfirming) pin2 = "" else pin1 = ""
                                    true
                                } else {
                                    false
                                }
                            } else {
                                false
                            }
                        }
                    }
                } else {
                    false
                }
            }
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(if (compacto) 12.dp else 28.dp)
    ) {
        // Header
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(top = 24.dp)
        ) {
            Text(
                text = stringResource(R.string.ui_app_name),
                color = accentOrange,
                fontSize = 28.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = headerText,
                color = Color.White,
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = subtext,
                color = Color.LightGray,
                fontSize = 14.sp,
                textAlign = TextAlign.Center
            )
            // Visible error message
            if (errorMessage.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = errorMessage,
                    color = alertRed,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center
                )
            }
        }

        // PIN shown as discrete dots (adaptive for 2.8" screens)
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            val length = activePin.length
            val displayLength = if (length > 4) length else 4
            val dotSize = if (displayLength > 8) 10.dp else 14.dp
            val dotMargin = if (displayLength > 8) 2.dp else 4.dp
            for (i in 0 until displayLength) {
                val filled = i < length
                Box(
                    modifier = Modifier
                        .padding(horizontal = dotMargin)
                        .size(dotSize)
                        .clip(CircleShape)
                        .background(if (filled) accentOrange else navyMedium)
                )
            }
        }

        // Numeric keypad: always laid out left-to-right, even in RTL languages
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Column(
            modifier = Modifier.padding(bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            val keys = listOf(
                listOf("1", "2", "3"),
                listOf("4", "5", "6"),
                listOf("7", "8", "9"),
                listOf("C", "0", "OK")
            )

            keys.forEach { row ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    row.forEach { key ->
                        Button(
                            onClick = {
                                errorMessage = ""
                                when (key) {
                                    "C" -> {
                                        if (isConfirming) pin2 = "" else pin1 = ""
                                    }
                                    "OK" -> {
                                        if (!isConfirming) {
                                            if (pin1.length in 4..16) {
                                                if (PinManager.isTrivialPin(pin1)) {
                                                    errorMessage = pinWeakError
                                                } else {
                                                    isConfirming = true
                                                }
                                            } else {
                                                errorMessage = pinLengthError
                                            }
                                        } else {
                                            if (pin1 == pin2) {
                                                onPinSet(pin1)
                                            } else {
                                                errorMessage = pinMismatchError
                                                isConfirming = false
                                                pin1 = ""
                                                pin2 = ""
                                            }
                                        }
                                    }
                                    else -> {
                                        val current = if (isConfirming) pin2 else pin1
                                        if (current.length < 16) {
                                            if (isConfirming) pin2 += key else pin1 += key
                                        }
                                    }
                                }
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (key == "OK") accentOrange else navyMedium,
                                contentColor = if (key == "OK") navyDark else Color.White
                            ),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .size(if (compacto) 58.dp else 72.dp)
                                .padding(4.dp)
                        ) {
                            Text(
                                text = key,
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
            }
        }
        }

        if (!isDeviceOwner) {
            OutlinedButton(
                onClick = { showMultimediaDialog = true },
                colors = ButtonDefaults.outlinedButtonColors(contentColor = accentOrange),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = stringResource(R.string.ui_setup_easy_install),
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center
                )
            }
        }

        if (showMultimediaDialog) {
            org.nivut.app.ui.provisioning.MultimediaProvisioningDialog(
                onDismiss = { showMultimediaDialog = false },
                onActivated = {
                    isDeviceOwner = true
                    showMultimediaDialog = false
                    Toast.makeText(context, context.getString(R.string.ui_setup_device_owner_ok), Toast.LENGTH_LONG).show()
                }
            )
        }
    }
}

// isTrivialPin lives in PinManager (security/PinManager.kt) so it can be shared with the
// Dashboard's "Change administrator PIN" dialog and this screen's physical-keyboard handler.

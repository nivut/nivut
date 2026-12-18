package org.nivut.app.ui.auth

import android.content.Intent
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.app.PendingIntent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.content.Context
import kotlinx.coroutines.launch
import android.os.Handler
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.CircularProgressIndicator
import android.os.Looper
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.OnBackPressedCallback
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.LayoutDirection
import org.nivut.app.ui.ltr
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.nivut.app.R
import org.nivut.app.security.LockoutState
import org.nivut.app.security.LockoutStatus
import org.nivut.app.security.PinManager
import org.nivut.app.security.SessionManager
import org.nivut.app.ui.dashboard.DashboardActivity
import kotlinx.coroutines.delay
import androidx.lifecycle.repeatOnLifecycle

class LoginActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Records who started this process (the user opened the app).
        org.nivut.app.diag.DiagLog.firstEntry("screen LoginActivity")
        
        // Protect this screen from screenshots and screen recording
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)

        org.nivut.app.provisioning.RomAutoEnroll.seedPinIfNeeded(this)

        // No PIN yet: go to the setup screen
        if (!PinManager.isPinConfigured(this)) {
            startActivity(Intent(this, SetupPinActivity::class.java))
            finish()
            return
        }

        // Session already active: go straight to the Dashboard
        if (SessionManager.isActive()) {
            startActivity(Intent(this, DashboardActivity::class.java))
            finish()
            return
        }

        // Block the back button: the user cannot leave the login screen
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Do nothing
            }
        })

        setContent {
            LoginScreen(
                onLoginSuccess = {
                    SessionManager.openSession()
                    startActivity(Intent(this, DashboardActivity::class.java))
                    finish()
                }
            )
        }
    }

}

@Composable
fun LoginScreen(
    onLoginSuccess: () -> Unit
) {
    val context = LocalContext.current
    var showPinInput by remember { mutableStateOf(false) }
    var inputPin by remember { mutableStateOf("") }
    var lockoutTimeRemaining by remember { mutableLongStateOf(0L) }
    var warningText by remember { mutableStateOf("") }
    
    var showAppUpdateDialog by remember { mutableStateOf(false) }
    var updatableApps by remember { mutableStateOf<List<org.nivut.app.mdm.AppInfoData>>(emptyList()) }
    var isUpdatableLoading by remember { mutableStateOf(false) }
    var appUpdateSearch by remember { mutableStateOf("") }
    var accessibilityReady by remember { mutableStateOf(false) }
    val isOfflineRom = remember { org.nivut.app.provisioning.RomAutoEnroll.isOfflineRomMode() }

    var isDeviceOwner by remember {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        mutableStateOf(dpm.isDeviceOwnerApp(context.packageName))
    }
    var showMultimediaDialog by remember { mutableStateOf(false) }

    fun updateLockoutState() {
        when (val state = PinManager.getLockoutState(context)) {
            is LockoutState.Locked -> {
                lockoutTimeRemaining = state.remainingMs
                warningText = context.getString(R.string.ui_entry_blocked)
            }
            LockoutState.Open -> {
                lockoutTimeRemaining = 0
                if (warningText == context.getString(R.string.ui_entry_blocked)) {
                    warningText = ""
                }
            }
        }
    }

    // Refresh the failed-attempts lockout ONLY while the screen is visible.
    //
    // A plain `LaunchedEffect(Unit)` with `while (true)` is NOT stopped by Compose when the
    // screen goes to the background (pressing Home leaves the Activity alive but stopped),
    // so it would wake the main thread every 3 s for days and open the encrypted prefs each
    // time (see PrefsHelper). `repeatOnLifecycle(STARTED)` stops the loop when the screen is
    // left and restarts it, with an immediate refresh, on return.
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (true) {
                updateLockoutState()
                if (lockoutTimeRemaining > 0) {
                    delay(1000L)
                } else {
                    delay(3000L)
                }
            }
        }
    }

    // Dark-mode colors
    val navyDark = Color(0xFF0E141B)
    val compacto = androidx.compose.ui.platform.LocalConfiguration.current.let { it.screenWidthDp < 360 || it.screenHeightDp < 600 }
    val navyMedium = Color(0xFF1A222C)
    val accentOrange = Color(0xFFF5C438)
    val alertRed = Color(0xFFF87171)

    val scrollState = rememberScrollState()
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(showPinInput) {
        if (showPinInput) {
            delay(100L)
            try {
                focusRequester.requestFocus()
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    BackHandler(enabled = showPinInput) {
        showPinInput = false
        inputPin = ""
        warningText = ""
    }

    run {
        if (!showPinInput) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(navyDark)
                    .padding(24.dp)
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                // Top icon bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Emergency call: this screen blocks the Back button (see
                    // onBackPressedDispatcher in onCreate), so it needs a real way out
                    // to call emergency services.
                    if (!isOfflineRom) {
                        IconButton(
                            onClick = {
                                try {
                                    val dialIntent = Intent(Intent.ACTION_DIAL).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                    context.startActivity(dialIntent)
                                } catch (e: Exception) {
                                    e.printStackTrace()
                                }
                            },
                            modifier = Modifier
                                .size(48.dp)
                                .background(navyMedium.copy(alpha = 0.5f), shape = CircleShape)
                        ) {
                            Text("📞", fontSize = 18.sp)
                        }

                        Spacer(modifier = Modifier.width(8.dp))
                    }

                    // Settings icon
                    IconButton(
                        onClick = { showPinInput = true },
                        modifier = Modifier
                            .size(48.dp)
                            .background(navyMedium.copy(alpha = 0.5f), shape = CircleShape)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = stringResource(R.string.ui_settings_title),
                            tint = Color.White
                        )
                    }
                }

                Spacer(modifier = Modifier.height(24.dp))

                // Center logo
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.ic_logo),
                        contentDescription = stringResource(R.string.ui_logo_cd),
                        modifier = Modifier
                            .size(if (compacto) 84.dp else 132.dp)
                            .clip(RoundedCornerShape(24.dp))
                            .background(navyMedium)
                            .padding(20.dp)
                    )
                    Spacer(modifier = Modifier.height(24.dp))
                    Text(
                        text = stringResource(R.string.ui_app_name),
                        color = Color.White,
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.ui_login_active_protection),
                        color = Color(0xFF2ECC71),
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center
                    )
                }

                Spacer(modifier = Modifier.height(48.dp))

                // Buttons and version at the bottom
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val pInfo = try {
                        context.packageManager.getPackageInfo(context.packageName, 0)
                    } catch (e: Exception) {
                        null
                    }
                    val currentVersionName = pInfo?.versionName ?: "Unknown"
                    val currentVersionCode = if (pInfo != null) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            pInfo.longVersionCode.toInt()
                        } else {
                            @Suppress("DEPRECATION")
                            pInfo.versionCode
                        }
                    } else {
                        0
                    }
                    
                    if (!isOfflineRom) {
                        // Update apps installed from Google Play (screen covered; the
                        // Accessibility service drives the Play Store). Downloads nothing from other servers.
                        Button(
                            onClick = { showAppUpdateDialog = true },
                            colors = ButtonDefaults.buttonColors(containerColor = accentOrange, contentColor = navyDark),
                            modifier = Modifier.fillMaxWidth(0.85f),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.ui_login_update_apps),
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    if (!isDeviceOwner && !isOfflineRom) {
                        Button(
                            onClick = { showMultimediaDialog = true },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF2A3647),
                                contentColor = accentOrange
                            ),
                            modifier = Modifier.fillMaxWidth(0.85f),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.ui_setup_easy_install),
                                fontWeight = FontWeight.Bold,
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

                    Spacer(modifier = Modifier.height(8.dp))

                    // Version info
                    Text(
                        text = "${stringResource(R.string.ui_app_name)} " + "v$currentVersionName ($currentVersionCode)".ltr(),
                        color = Color.White.copy(alpha = 0.5f),
                        fontSize = 12.sp,
                        textAlign = TextAlign.Center
                    )
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(navyDark)
                    .verticalScroll(scrollState)
                    .focusRequester(focusRequester)
                    .focusable()
                    .onKeyEvent { keyEvent ->
                        if (keyEvent.type == KeyEventType.KeyDown) {
                            val isLocked = lockoutTimeRemaining > 0
                            if (isLocked) return@onKeyEvent false

                            when (keyEvent.key) {
                                Key.Backspace -> {
                                    if (inputPin.isNotEmpty()) {
                                        inputPin = inputPin.dropLast(1)
                                    }
                                    true
                                }
                                Key.Enter, Key.NumPadEnter, Key.DirectionCenter -> {
                                    if (inputPin.isNotEmpty()) {
                                        if (PinManager.verifyPin(context, inputPin)) {
                                            PinManager.resetAttempts(context)
                                            onLoginSuccess()
                                        } else {
                                            inputPin = ""
                                            when (val status = PinManager.recordFailedAttempt(context)) {
                                                LockoutStatus.LockedOut -> {
                                                    updateLockoutState()
                                                    Toast.makeText(context, context.getString(R.string.ui_login_locked_5m), Toast.LENGTH_LONG).show()
                                                }
                                                is LockoutStatus.Warning -> {
                                                    warningText = context.getString(R.string.ui_incorrect_pin_attempts, status.remainingAttempts)
                                                }
                                            }
                                        }
                                    }
                                    true
                                }
                                Key.Escape -> {
                                    inputPin = ""
                                    true
                                }
                                else -> {
                                    val codePoint = keyEvent.utf16CodePoint
                                    if (codePoint > 0) {
                                        val char = codePoint.toChar()
                                        if (char.isDigit()) {
                                            if (inputPin.length < 16) {
                                                inputPin += char
                                            }
                                            true
                                        } else if (char == 'c' || char == 'C') {
                                            inputPin = ""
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
                // Top bar with back button
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = { showPinInput = false },
                        modifier = Modifier
                            .size(48.dp)
                            .background(navyMedium.copy(alpha = 0.5f), shape = CircleShape)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.ui_back),
                            tint = Color.White
                        )
                    }

                    // Emergency call: the PIN screen blocks the system Back button, so it
                    // needs its own way out to emergency services.
                    if (!isOfflineRom) {
                        IconButton(
                            onClick = {
                                try {
                                    val dialIntent = Intent(Intent.ACTION_DIAL).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                    context.startActivity(dialIntent)
                                } catch (e: Exception) {
                                    e.printStackTrace()
                                }
                            },
                            modifier = Modifier
                                .size(48.dp)
                                .background(navyMedium.copy(alpha = 0.5f), shape = CircleShape)
                        ) {
                            Text("📞", fontSize = 18.sp)
                        }
                    }
                }

                // Header with logo
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(top = 24.dp)
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.ic_logo),
                        contentDescription = stringResource(R.string.ui_logo_cd),
                        modifier = Modifier
                            .size(if (compacto) 64.dp else 96.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(navyMedium)
                            .padding(12.dp)
                    )
                    
                    Spacer(modifier = Modifier.height(16.dp))
                    
                    Text(
                        text = stringResource(R.string.ui_app_name),
                        color = Color.White,
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    
                    if (lockoutTimeRemaining > 0) {
                        val sec = (lockoutTimeRemaining / 1000) % 60
                        val min = (lockoutTimeRemaining / 1000 / 60)
                        Text(
                            text = stringResource(R.string.ui_login_try_again_in, "%02d:%02d".format(min, sec)),
                            color = alertRed,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center
                        )
                    } else {
                        Text(
                            text = stringResource(R.string.ui_login_enter_pin),
                            color = Color.LightGray,
                            fontSize = 16.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                    
                    if (warningText.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = warningText,
                            color = if (lockoutTimeRemaining > 0) alertRed else accentOrange,
                            fontSize = 14.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                }

                // PIN dots (adaptive for small 2.8" screens with long PINs)
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val length = inputPin.length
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
                                val isLocked = lockoutTimeRemaining > 0
                                Button(
                                    onClick = {
                                        if (isLocked) return@Button
                                        when (key) {
                                            "C" -> inputPin = ""
                                            "OK" -> {
                                                if (inputPin.isNotEmpty()) {
                                                    if (PinManager.verifyPin(context, inputPin)) {
                                                        PinManager.resetAttempts(context)
                                                        onLoginSuccess()
                                                    } else {
                                                        inputPin = ""
                                                        when (val status = PinManager.recordFailedAttempt(context)) {
                                                            LockoutStatus.LockedOut -> {
                                                                updateLockoutState()
                                                                Toast.makeText(context, context.getString(R.string.ui_login_locked_5m), Toast.LENGTH_LONG).show()
                                                            }
                                                            is LockoutStatus.Warning -> {
                                                                warningText = context.getString(R.string.ui_incorrect_pin_attempts, status.remainingAttempts)
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                            else -> {
                                                if (inputPin.length < 16) {
                                                    inputPin += key
                                                }
                                            }
                                        }
                                    },
                                    enabled = !isLocked,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = if (key == "OK") accentOrange else navyMedium,
                                        contentColor = if (key == "OK") navyDark else Color.White,
                                        disabledContainerColor = navyMedium.copy(alpha = 0.3f),
                                        disabledContentColor = Color.Gray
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
            }
        }
    }

    // ── Update apps through Google Play (before the PIN) ──
    LaunchedEffect(showAppUpdateDialog) {
        if (!showAppUpdateDialog) {
            appUpdateSearch = ""
            return@LaunchedEffect
        }
        isUpdatableLoading = true
        updatableApps = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try {
                org.nivut.app.mdm.AppController(context)
                    .getUserApps(loadIcon = false)
                    .filter { !it.isCritical && it.appType != "Sistema" }
            } catch (e: Exception) {
                emptyList()
            }
        }
        isUpdatableLoading = false

        // `instance` is a static field, not observable Compose state: reading it once would
        // leave the buttons disabled if the accessibility service connects while the dialog
        // is already open. It is re-read while the dialog is visible.
        while (true) {
            accessibilityReady = org.nivut.app.service.NivutAccessibilityService.instance != null
            delay(1500L)
        }
    }

    if (showAppUpdateDialog) {
        val filtered = remember(updatableApps, appUpdateSearch) {
            val q = appUpdateSearch.trim().lowercase()
            if (q.isEmpty()) updatableApps
            else updatableApps.filter {
                it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
            }
        }

        AlertDialog(
            onDismissRequest = { showAppUpdateDialog = false },
            title = {
                Text(
                    text = stringResource(R.string.ui_login_update_apps),
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 20.sp
                )
            },
            text = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = stringResource(R.string.ui_login_update_desc),
                        color = Color.White.copy(alpha = 0.65f),
                        fontSize = 12.sp
                    )
                    Spacer(modifier = Modifier.height(10.dp))

                    if (!accessibilityReady) {
                        Text(
                            text = stringResource(R.string.ui_login_update_no_a11y),
                            color = Color(0xFFE67E22),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                    }

                    OutlinedTextField(
                        value = appUpdateSearch,
                        onValueChange = { appUpdateSearch = it },
                        singleLine = true,
                        placeholder = {
                            Text(
                                stringResource(R.string.ui_search_app),
                                color = Color.Gray
                            )
                        },
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = accentOrange,
                            unfocusedBorderColor = Color.White.copy(alpha = 0.4f),
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(10.dp))

                    val updateListMaxHeight = (androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp * 0.42f)
                        .dp
                        .coerceIn(120.dp, 300.dp)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 120.dp, max = updateListMaxHeight),
                        contentAlignment = Alignment.Center
                    ) {
                        if (isUpdatableLoading) {
                            CircularProgressIndicator(color = accentOrange)
                        } else if (filtered.isEmpty()) {
                            Text(
                                text = stringResource(R.string.ui_no_apps_found),
                                color = Color.White.copy(alpha = 0.7f),
                                textAlign = TextAlign.Center
                            )
                        } else {
                            androidx.compose.foundation.lazy.LazyColumn(
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                items(filtered.size) { index ->
                                    val app = filtered[index]
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .background(navyMedium.copy(alpha = 0.5f), shape = RoundedCornerShape(12.dp))
                                            .padding(12.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(app.label, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                                            Spacer(modifier = Modifier.height(2.dp))
                                            Text(app.packageName.ltr(), color = Color.White.copy(alpha = 0.6f), fontSize = 11.sp)
                                        }
                                        Button(
                                            onClick = {
                                                val error = org.nivut.app.util.UpdateFlowManager.start(
                                                    context = context,
                                                    packageName = app.packageName,
                                                    source = org.nivut.app.util.UpdateFlowManager.SOURCE_LOCAL,
                                                    cancelable = true
                                                )
                                                if (error != null) {
                                                    Toast.makeText(context, error, Toast.LENGTH_LONG).show()
                                                } else {
                                                    showAppUpdateDialog = false
                                                }
                                            },
                                            enabled = accessibilityReady,
                                            colors = ButtonDefaults.buttonColors(
                                                containerColor = accentOrange,
                                                contentColor = navyDark,
                                                disabledContainerColor = Color.White.copy(alpha = 0.1f),
                                                disabledContentColor = Color.White.copy(alpha = 0.4f)
                                            ),
                                            shape = RoundedCornerShape(8.dp),
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                        ) {
                                            Text(
                                                text = stringResource(R.string.ui_update),
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showAppUpdateDialog = false }) {
                    Text(
                        text = stringResource(R.string.ui_close),
                        color = accentOrange,
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            containerColor = navyDark,
            shape = RoundedCornerShape(18.dp)
        )
    }
}

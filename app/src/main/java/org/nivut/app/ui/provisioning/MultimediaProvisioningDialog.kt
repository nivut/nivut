package org.nivut.app.ui.provisioning

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import org.nivut.app.R
import org.nivut.app.ui.ltr
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import org.nivut.app.provisioning.LocalProvisioningProbe
import org.nivut.app.provisioning.MultimediaDeviceOwnerActivator
import org.nivut.app.provisioning.adb.AdbPairingNotificationService
import org.nivut.app.provisioning.adb.ClassicAdbChannelOpener
import org.nivut.app.provisioning.adb.WirelessDebugLocator
import org.nivut.app.provisioning.adb.WirelessProvisioningState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

private val provisioningScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

@Composable
fun MultimediaProvisioningDialog(
    onDismiss: () -> Unit,
    onActivated: () -> Unit
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val scope = rememberCoroutineScope()
    val dialogAlive = remember { AtomicBoolean(true) }
    val currentOnActivated by rememberUpdatedState(onActivated)

    DisposableEffect(Unit) {
        onDispose { dialogAlive.set(false) }
    }

    var probeReport by remember { mutableStateOf<LocalProvisioningProbe.Report?>(null) }
    var isBusy by remember { mutableStateOf(false) }
    var isWaitingForToggle by remember { mutableStateOf(false) }
    var showAuthPromptNotice by remember { mutableStateOf(false) }
    var statusTitle by remember { mutableStateOf(context.getString(R.string.ui_mm_analyzing)) }
    var statusDetail by remember { mutableStateOf("") }
    var errorDetail by remember { mutableStateOf("") }
    var pendingRestore by remember {
        mutableStateOf(MultimediaDeviceOwnerActivator.getPendingRestorePackages(context))
    }
    val wirelessState by WirelessProvisioningState.snapshot.collectAsState()
    var manualCodeInput by remember { mutableStateOf("") }
    var manualPortInput by remember { mutableStateOf("") }
    var lastAutoFilledPort by remember { mutableStateOf<String?>(null) }

    fun launchWirelessPairingFlow() {
        AdbPairingNotificationService.start(
            appContext,
            WirelessProvisioningState.Mode.ACTIVATE_DEVICE_OWNER
        )
        AdbPairingNotificationService.openDeveloperSettings(context)
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        // Even if the user denies notifications, start the service and offer manual entry in this dialog.
        launchWirelessPairingFlow()
    }

    val navyDark = Color(0xFF0E141B)
    val navyCard = Color(0xFF1A222C)
    val accentGold = Color(0xFFF5C438)
    val okGreen = Color(0xFF2ECC71)
    val alertRed = Color(0xFFF87171)

    fun refreshProbe() {
        scope.launch {
            isBusy = true
            val rep = LocalProvisioningProbe.run(context)
            probeReport = rep
            pendingRestore = MultimediaDeviceOwnerActivator.getPendingRestorePackages(context)
            statusTitle = when (rep.recommendedPath) {
                LocalProvisioningProbe.RecommendedPath.ALREADY_ACTIVE ->
                    context.getString(R.string.ui_mm_already_owner)
                LocalProvisioningProbe.RecommendedPath.ROOT_SU ->
                    context.getString(R.string.ui_mm_root)
                LocalProvisioningProbe.RecommendedPath.LOCAL_ADB_READY ->
                    context.getString(R.string.ui_mm_adb_ready, rep.adbOpenPort)
                LocalProvisioningProbe.RecommendedPath.NEEDS_ADB_SETUP ->
                    context.getString(R.string.ui_mm_needs_adb)
            }
            isBusy = false
            if (rep.isAlreadyDeviceOwner) {
                currentOnActivated()
            }
        }
    }

    fun runActivation(port: Int? = null) {
        provisioningScope.launch {
            withContext(Dispatchers.Main) {
                if (!dialogAlive.get()) return@withContext
                isBusy = true
                errorDetail = ""
                showAuthPromptNotice = false
                statusTitle = context.getString(R.string.ui_mm_activating)
                statusDetail = context.getString(R.string.ui_mm_activating_detail)
            }

            val outcome = MultimediaDeviceOwnerActivator.activate(
                context = appContext,
                preferredAdbPort = port,
                onAdbAuthPrompt = {
                    if (dialogAlive.get()) {
                        showAuthPromptNotice = true
                    }
                }
            )
            val refreshedPending = MultimediaDeviceOwnerActivator.getPendingRestorePackages(appContext)
            withContext(Dispatchers.Main) {
                if (!dialogAlive.get()) return@withContext
                pendingRestore = refreshedPending
                when (outcome) {
                    is MultimediaDeviceOwnerActivator.Outcome.Activated -> {
                        statusTitle = context.getString(R.string.ui_mm_activated, outcome.channel)
                        statusDetail = if (outcome.temporarilyDisabledPackages.isEmpty()) {
                            context.getString(R.string.ui_mm_owner_active)
                        } else {
                            context.getString(R.string.ui_mm_owner_active_restored, outcome.temporarilyDisabledPackages.size)
                        }
                        isBusy = false
                        currentOnActivated()
                    }
                    is MultimediaDeviceOwnerActivator.Outcome.Failed -> {
                        statusTitle = context.getString(R.string.ui_mm_failed)
                        statusDetail = outcome.reason
                        errorDetail = outcome.technicalDetail
                        isBusy = false
                    }
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        refreshProbe()
    }

    LaunchedEffect(wirelessState.pairingPort) {
        val detectedPort = wirelessState.pairingPort?.toString()
        if (detectedPort != null && (manualPortInput.isBlank() || manualPortInput == lastAutoFilledPort)) {
            manualPortInput = detectedPort
            lastAutoFilledPort = detectedPort
        } else if (detectedPort == null && manualPortInput == lastAutoFilledPort) {
            manualPortInput = ""
            lastAutoFilledPort = null
        }
    }

    LaunchedEffect(wirelessState.phase) {
        if (wirelessState.phase == WirelessProvisioningState.Phase.SUCCEEDED &&
            wirelessState.mode == WirelessProvisioningState.Mode.ACTIVATE_DEVICE_OWNER
        ) {
            refreshProbe()
        }
    }

    Dialog(
        onDismissRequest = { if (!isBusy) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .wrapContentHeight(),
            shape = RoundedCornerShape(24.dp),
            color = navyDark
        ) {
            Column(
                modifier = Modifier
                    .padding(20.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = stringResource(R.string.ui_setup_easy_install),
                    color = accentGold,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold
                )

                Text(
                    text = stringResource(R.string.ui_mm_intro),
                    color = Color.White.copy(alpha = 0.8f),
                    fontSize = 13.sp
                )

                // Current status card
                Card(
                    colors = CardDefaults.cardColors(containerColor = navyCard),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = statusTitle,
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp
                        )
                        if (statusDetail.isNotEmpty()) {
                            Text(
                                text = statusDetail,
                                color = Color.White.copy(alpha = 0.8f),
                                fontSize = 13.sp
                            )
                        }
                        if (showAuthPromptNotice) {
                            Text(
                                text = stringResource(R.string.ui_mm_auth_notice),
                                color = accentGold,
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp
                            )
                        }
                        if (errorDetail.isNotEmpty()) {
                            Text(
                                text = stringResource(R.string.ui_mm_tech_detail, errorDetail),
                                color = alertRed,
                                fontSize = 12.sp
                            )
                        }
                        val rep = probeReport
                        if (rep != null) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = stringResource(
                                    R.string.ui_mm_probe_summary,
                                    stringResource(if (rep.rootAvailable) R.string.ui_yes else R.string.ui_no),
                                    rep.adbOpenPort?.toString() ?: stringResource(R.string.ui_mm_port_closed),
                                    stringResource(
                                        if (!rep.wirelessDebugSupported) R.string.ui_mm_wireless_old
                                        else if (rep.wirelessDebugEnabled) R.string.ui_mm_wireless_on
                                        else R.string.ui_mm_wireless_off
                                    )
                                ),
                                color = Color.White.copy(alpha = 0.65f),
                                fontSize = 12.sp
                            )
                        }
                    }
                }

                // Security alert if any account package is still pending restoration
                if (pendingRestore.isNotEmpty()) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF7B241C)),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.ui_mm_restore_pending, pendingRestore.size),
                                color = Color.White,
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp
                            )
                            Button(
                                onClick = {
                                    provisioningScope.launch {
                                        withContext(Dispatchers.Main) {
                                            if (dialogAlive.get()) isBusy = true
                                        }
                                        val rem = MultimediaDeviceOwnerActivator.restoreAccounts(appContext)
                                        withContext(Dispatchers.Main) {
                                            if (!dialogAlive.get()) return@withContext
                                            pendingRestore = rem.toSet()
                                            isBusy = false
                                        }
                                    }
                                },
                                enabled = !isBusy,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = accentGold,
                                    contentColor = navyDark
                                ),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(stringResource(R.string.ui_mm_restore_btn), fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }

                if (isBusy) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(color = accentGold, modifier = Modifier.size(28.dp))
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = stringResource(
                                if (isWaitingForToggle) R.string.ui_mm_waiting_toggle else R.string.ui_mm_processing
                            ),
                            color = Color.White,
                            fontSize = 13.sp
                        )
                    }
                }

                // Main button: activate now
                Button(
                    onClick = { runActivation() },
                    enabled = !isBusy,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = accentGold,
                        contentColor = navyDark
                    ),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = stringResource(R.string.ui_mm_activate_btn),
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp
                    )
                }

                // Native wireless ADB pairing (Android 11+, no PC or port 5555 needed)
                if (WirelessDebugLocator.isSupported()) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = navyCard),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.ui_mm_wireless_title),
                                color = accentGold,
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp
                            )
                            Text(
                                text = stringResource(R.string.ui_mm_wireless_steps),
                                color = Color.White.copy(alpha = 0.82f),
                                fontSize = 12.sp
                            )

                            if (wirelessState.statusMessage.isNotBlank() &&
                                wirelessState.mode == WirelessProvisioningState.Mode.ACTIVATE_DEVICE_OWNER
                            ) {
                                Text(
                                    text = wirelessState.statusMessage,
                                    color = when (wirelessState.phase) {
                                        WirelessProvisioningState.Phase.SUCCEEDED -> okGreen
                                        WirelessProvisioningState.Phase.ERROR -> alertRed
                                        else -> Color.White
                                    },
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 12.sp
                                )
                            }
                            if (!wirelessState.errorMessage.isNullOrBlank() &&
                                wirelessState.mode == WirelessProvisioningState.Mode.ACTIVATE_DEVICE_OWNER
                            ) {
                                Text(
                                    text = wirelessState.errorMessage!!,
                                    color = alertRed,
                                    fontSize = 11.sp
                                )
                            }

                            Button(
                                onClick = {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                        ContextCompat.checkSelfPermission(
                                            context,
                                            Manifest.permission.POST_NOTIFICATIONS
                                        ) != PackageManager.PERMISSION_GRANTED
                                    ) {
                                        notificationPermissionLauncher.launch(
                                            Manifest.permission.POST_NOTIFICATIONS
                                        )
                                    } else {
                                        launchWirelessPairingFlow()
                                    }
                                },
                                enabled = !isBusy,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = accentGold,
                                    contentColor = navyDark
                                ),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = stringResource(R.string.ui_mm_pair_start),
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp
                                )
                            }

                            if (wirelessState.serviceRunning &&
                                wirelessState.mode == WirelessProvisioningState.Mode.ACTIVATE_DEVICE_OWNER
                            ) {
                                Text(
                                    text = stringResource(R.string.ui_mm_split_alt),
                                    color = Color.White.copy(alpha = 0.7f),
                                    fontSize = 11.sp
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    OutlinedTextField(
                                        value = manualCodeInput,
                                        onValueChange = { value ->
                                            if (value.length <= 6 && value.all { it.isDigit() }) {
                                                manualCodeInput = value
                                            }
                                        },
                                        label = { Text(stringResource(R.string.ui_mm_code_label), fontSize = 11.sp) },
                                        singleLine = true,
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                        colors = OutlinedTextFieldDefaults.colors(
                                            focusedTextColor = Color.White,
                                            unfocusedTextColor = Color.White,
                                            focusedBorderColor = accentGold,
                                            unfocusedBorderColor = Color.White.copy(alpha = 0.35f)
                                        ),
                                        modifier = Modifier.weight(1.2f)
                                    )
                                    OutlinedTextField(
                                        value = manualPortInput,
                                        onValueChange = { value ->
                                            if (value.length <= 5 && value.all { it.isDigit() }) {
                                                manualPortInput = value
                                            }
                                        },
                                        label = { Text(stringResource(R.string.ui_mm_port_label), fontSize = 11.sp) },
                                        singleLine = true,
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                        colors = OutlinedTextFieldDefaults.colors(
                                            focusedTextColor = Color.White,
                                            unfocusedTextColor = Color.White,
                                            focusedBorderColor = accentGold,
                                            unfocusedBorderColor = Color.White.copy(alpha = 0.35f)
                                        ),
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Button(
                                        onClick = {
                                            val parsedPort = manualPortInput.toIntOrNull()
                                            AdbPairingNotificationService.submitCode(
                                                context = appContext,
                                                code = manualCodeInput,
                                                manualPort = parsedPort
                                            )
                                        },
                                        enabled = manualCodeInput.isNotBlank(),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = Color(0xFF27AE60),
                                            contentColor = Color.White
                                        ),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text(stringResource(R.string.ui_mm_pair_and_activate), fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    }
                                    TextButton(
                                        onClick = { AdbPairingNotificationService.stop(appContext) }
                                    ) {
                                        Text(stringResource(R.string.ui_mm_stop), color = alertRed, fontSize = 12.sp)
                                    }
                                }
                                if (wirelessState.connectPort != null) {
                                    TextButton(
                                        onClick = { AdbPairingNotificationService.connectExisting(appContext) },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(
                                            stringResource(R.string.ui_mm_connect_existing, wirelessState.connectPort!!),
                                            color = accentGold,
                                            fontSize = 11.sp
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Guided step to open port 5555 without a PC
                Card(
                    colors = CardDefaults.cardColors(containerColor = navyCard),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.ui_mm_port_help_title),
                            color = accentGold,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp
                        )
                        Text(
                            text = stringResource(R.string.ui_mm_port_help_steps),
                            color = Color.White.copy(alpha = 0.8f),
                            fontSize = 12.sp
                        )
                        Button(
                            onClick = {
                                provisioningScope.launch {
                                    withContext(Dispatchers.Main) {
                                        if (!dialogAlive.get()) return@withContext
                                        isBusy = true
                                        isWaitingForToggle = true
                                        statusTitle = context.getString(R.string.ui_mm_preparing_tcp)
                                    }
                                    when (val prep = ClassicAdbChannelOpener.prepareClassicPort(appContext, 5555)) {
                                        is ClassicAdbChannelOpener.PrepOutcome.AlreadyOpen -> {
                                            withContext(Dispatchers.Main) {
                                                if (dialogAlive.get()) isWaitingForToggle = false
                                            }
                                            runActivation(prep.port)
                                        }
                                        is ClassicAdbChannelOpener.PrepOutcome.OpenedViaRoot -> {
                                            withContext(Dispatchers.Main) {
                                                if (dialogAlive.get()) isWaitingForToggle = false
                                            }
                                            runActivation(prep.port)
                                        }
                                        is ClassicAdbChannelOpener.PrepOutcome.WaitingForUsbDebuggingToggle -> {
                                            withContext(Dispatchers.Main) {
                                                if (!dialogAlive.get()) return@withContext
                                                statusTitle = context.getString(R.string.ui_mm_toggle_title)
                                                statusDetail = context.getString(R.string.ui_mm_toggle_detail)
                                                AdbPairingNotificationService.openDeveloperSettings(context)
                                            }
                                            val opened = ClassicAdbChannelOpener.waitForLoopbackPort(
                                                port = prep.port,
                                                timeoutMs = 300_000L
                                            )
                                            withContext(Dispatchers.Main) {
                                                if (dialogAlive.get()) isWaitingForToggle = false
                                            }
                                            if (opened) {
                                                runActivation(prep.port)
                                            } else {
                                                withContext(Dispatchers.Main) {
                                                    if (!dialogAlive.get()) return@withContext
                                                    statusTitle = context.getString(R.string.ui_mm_timeout)
                                                    statusDetail = context.getString(R.string.ui_mm_timeout_detail)
                                                    isBusy = false
                                                }
                                            }
                                        }
                                    }
                                }
                            },
                            enabled = !isBusy,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF2A3647),
                                contentColor = Color.White
                            ),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = stringResource(R.string.ui_mm_prepare_btn),
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 13.sp
                            )
                        }
                    }
                }

                // Bottom button row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    TextButton(
                        onClick = { refreshProbe() },
                        enabled = !isBusy
                    ) {
                        Text(stringResource(R.string.ui_mm_recheck), color = accentGold)
                    }
                    TextButton(
                        onClick = onDismiss,
                        enabled = !isBusy
                    ) {
                        Text(stringResource(R.string.ui_close), color = Color.White.copy(alpha = 0.8f))
                    }
                }
            }
        }
    }
}

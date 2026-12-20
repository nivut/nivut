package org.nivut.app.ui.dashboard

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.material3.TabRowDefaults.tabIndicatorOffset
import androidx.compose.ui.draw.scale
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import org.nivut.app.ui.theme.mikudColors
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import org.nivut.app.mdm.AppController
import org.nivut.app.mdm.AppInfoData
import org.nivut.app.mdm.EmbeddedBrowserDetector
import org.nivut.app.mdm.EnrollmentProfiles
import org.nivut.app.mdm.PolicyManager
import org.nivut.app.mdm.WatermarkConfig
import org.nivut.app.service.WatermarkService
import org.nivut.app.mdm.PolicySpec
import org.nivut.app.provisioning.LocalProvisioningProbe
import org.nivut.app.provisioning.adb.AdbPairingNotificationService
import org.nivut.app.provisioning.adb.WirelessDebugLocator
import org.nivut.app.provisioning.adb.WirelessProvisioningState
import org.nivut.app.security.SessionManager
import org.nivut.app.util.PrefsHelper
import androidx.annotation.StringRes
import androidx.compose.ui.res.stringResource
import org.nivut.app.R
import org.nivut.app.ui.ltr
import org.nivut.app.dns.*
import org.nivut.app.NivutApplication
import java.text.Normalizer
import java.util.Locale

class DashboardActivity : ComponentActivity() {

    companion object {
        private const val INTERNAL_FLOW_TTL_MS = 60_000L

        @Volatile
        private var internalFlowActive: Boolean = false

        @Volatile
        private var internalFlowSetAtElapsedMs: Long = 0L

        var isLaunchingInternalFlow: Boolean
            get() {
                if (!internalFlowActive) return false
                val elapsed = android.os.SystemClock.elapsedRealtime() - internalFlowSetAtElapsedMs
                if (elapsed < 0L || elapsed > INTERNAL_FLOW_TTL_MS) {
                    internalFlowActive = false
                    internalFlowSetAtElapsedMs = 0L
                    return false
                }
                return true
            }
            set(value) {
                internalFlowActive = value
                internalFlowSetAtElapsedMs = if (value) android.os.SystemClock.elapsedRealtime() else 0L
            }
    }

    private val vpnUiRefreshTick = mutableIntStateOf(0)

    private fun bumpVpnUiRefresh() {
        vpnUiRefreshTick.intValue++
        try {
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                { vpnUiRefreshTick.intValue++ },
                850L
            )
        } catch (_: Exception) { }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Records which screen started this process.
        org.nivut.app.diag.DiagLog.firstEntry("DashboardActivity screen")

        // Block screenshots and screen recordings of this activity
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        
        // Make sure the session is active; otherwise go back to LoginActivity
        if (!SessionManager.isActive()) {
            finish()
            return
        }

        setContent {
            DashboardScreen(
                vpnRefreshTick = vpnUiRefreshTick.intValue,
                onBumpVpnRefresh = { bumpVpnUiRefresh() },
                onLogout = {
                    SessionManager.closeSession()
                    finish()
                }
            )
        }

        // Ask to be exempt from battery optimizations so the watchdog keeps running
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val powerManager = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            if (!powerManager.isIgnoringBatteryOptimizations(packageName)) {
                try {
                    isLaunchingInternalFlow = true
                    @Suppress("BatteryLife")
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                } catch (e: Exception) {
                    isLaunchingInternalFlow = false
                    e.printStackTrace()
                }
            }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1024) {
            try {
                val policyManager = org.nivut.app.mdm.PolicyManager(this)
                val granted = resultCode == Activity.RESULT_OK
                policyManager.finishTemporaryVpnUnlock(granted = granted, lockAfterOnSuccess = true)
                bumpVpnUiRefresh()

                if (granted) {
                    Toast.makeText(
                        this,
                        getString(R.string.ui_dash_vpn_is_on_and_network),
                        Toast.LENGTH_LONG
                    ).show()
                } else if (policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_CONFIG_VPN)) {
                    Toast.makeText(
                        this,
                        getString(R.string.ui_dash_vpn_permission_cancelled_the_vpn),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } catch (e: Exception) {
                e.printStackTrace()
                Toast.makeText(this, getString(R.string.ui_dash_vpn_error, e.message ?: ""), Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        isLaunchingInternalFlow = false
        try {
            val pm = org.nivut.app.mdm.PolicyManager(this)
            pm.restoreTemporaryVpnUnlockIfPending()
            if (!WirelessProvisioningState.current().serviceRunning) {
                pm.restoreTemporaryDebuggingUnlockIfPending()
            }
        } catch (_: Exception) { }
        bumpVpnUiRefresh()
        if (!SessionManager.isActive()) {
            finish()
        } else {
            SessionManager.updateInteraction()
        }
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        SessionManager.updateInteraction()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (isLaunchingInternalFlow) {
            isLaunchingInternalFlow = false
            return
        }
        // Close the session only when the user intentionally leaves the app
        // (not on rotation, nor when switching to an internal file or permission picker)
        if (!isChangingConfigurations) {
            SessionManager.closeSession()
            finish()
        }
    }

}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DashboardScreen(
    vpnRefreshTick: Int = 0,
    onBumpVpnRefresh: () -> Unit = {},
    onLogout: () -> Unit
) {
    val context = LocalContext.current
    val initialWhitelistOn = remember { PolicyManager(context).isWhitelistModeEnabled() }
    var whitelistModeEnabled by remember { mutableStateOf(initialWhitelistOn) }
    var selectedTab by remember { mutableStateOf(DashboardTab.HOME) }
    val visibleTabs = remember(whitelistModeEnabled) {
        if (whitelistModeEnabled) DashboardTab.entries else DashboardTab.entries.filter { it != DashboardTab.WHITELIST }
    }
    LaunchedEffect(whitelistModeEnabled) {
        if (!whitelistModeEnabled && selectedTab == DashboardTab.WHITELIST) {
            selectedTab = DashboardTab.HOME
        }
    }


    val dashboardScope = rememberCoroutineScope()
    var showReauthDialogForPermissions by remember { mutableStateOf(false) }
    var showReauthDialogForUninstall by remember { mutableStateOf(false) }
    var reauthPinInput by remember { mutableStateOf("") }
    var reauthError by remember { mutableStateOf("") }
    var reauthBusy by remember { mutableStateOf(false) }

    val navyDark = mikudColors().bg
    val navyMedium = mikudColors().surface
    val accentOrange = mikudColors().acc

    if (showReauthDialogForPermissions || showReauthDialogForUninstall) {
        val reauthPrompt = context.getString(if (showReauthDialogForPermissions) R.string.ui_dash_reauth_revoke else R.string.ui_dash_reauth_uninstall)
        AlertDialog(
            onDismissRequest = {
                if (!reauthBusy) {
                    showReauthDialogForPermissions = false
                    showReauthDialogForUninstall = false
                    reauthPinInput = ""
                    reauthError = ""
                }
            },
            title = {
                Text(context.getString(R.string.ui_dash_re_authentication_required), color = mikudColors().ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        reauthPrompt,
                        color = mikudColors().muted,
                        fontSize = 13.sp
                    )
                    OutlinedTextField(
                        value = reauthPinInput,
                        onValueChange = {
                            reauthPinInput = it
                            reauthError = ""
                        },
                        enabled = !reauthBusy,
                        label = { Text(context.getString(R.string.ui_dash_admin_pin), color = mikudColors().muted) },
                        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = accentOrange,
                            unfocusedBorderColor = mikudColors().line,
                            focusedLabelColor = accentOrange,
                            unfocusedLabelColor = mikudColors().ink,
                            focusedTextColor = mikudColors().ink,
                            unfocusedTextColor = mikudColors().ink
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (reauthError.isNotEmpty()) {
                        Text(reauthError, color = Color.Red, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = !reauthBusy,
                    onClick = {
                        if (org.nivut.app.security.PinManager.verifyPin(context, reauthPinInput)) {
                            org.nivut.app.security.PinManager.resetAttempts(context)
                            val isRevokeOnly = showReauthDialogForPermissions
                            val isUninstall = showReauthDialogForUninstall
                            val appCtx = context.applicationContext
                            reauthPinInput = ""
                            reauthBusy = true
                            dashboardScope.launch {
                                try {
                                    val released = withContext(Dispatchers.IO) {
                                        org.nivut.app.mdm.DeviceRelease.releaseAndPrepareUninstall(
                                            context = appCtx,
                                            promptUninstall = isUninstall
                                        )
                                    }
                                    reauthBusy = false
                                    showReauthDialogForPermissions = false
                                    showReauthDialogForUninstall = false
                                    if (isRevokeOnly) {
                                        val msg = if (released) {
                                            context.getString(R.string.ui_dash_mdm_permissions_revoked_successfully)
                                        } else {
                                            context.getString(R.string.ui_dash_restrictions_lifted_check_the_device)
                                        }
                                        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                        (context as? Activity)?.finishAffinity()
                                    } else if (isUninstall) {
                                        (context as? Activity)?.finish()
                                    }
                                } catch (e: Exception) {
                                    reauthBusy = false
                                    reauthError = context.getString(R.string.ui_error_fmt, e.message ?: e.javaClass.simpleName)
                                }
                            }
                        } else {
                            reauthPinInput = ""
                            when (val status = org.nivut.app.security.PinManager.recordFailedAttempt(context)) {
                                is org.nivut.app.security.LockoutStatus.LockedOut -> {
                                    showReauthDialogForPermissions = false
                                    showReauthDialogForUninstall = false
                                    org.nivut.app.security.SessionManager.closeSession()
                                    (context as? Activity)?.finish()
                                }
                                is org.nivut.app.security.LockoutStatus.Warning -> {
                                    reauthError = context.getString(R.string.ui_dash_pin_wrong, status.remainingAttempts)
                                }
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = accentOrange, contentColor = navyDark)
                ) {
                    Text(context.getString(R.string.ui_dash_confirm), fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showReauthDialogForPermissions = false
                        showReauthDialogForUninstall = false
                        reauthPinInput = ""
                        reauthError = ""
                    }
                ) {
                    Text(context.getString(R.string.ui_dash_cancel), color = mikudColors().ink)
                }
            },
            containerColor = navyMedium
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { 
                    Text(
                        context.getString(R.string.ui_dash_admin_panel), 
                        color = mikudColors().ink,
                        fontWeight = FontWeight.Bold,
                        fontSize = 20.sp
                    ) 
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = navyDark,
                    titleContentColor = mikudColors().ink
                ),
                actions = {
                    IconButton(onClick = onLogout) {
                        Icon(
                            imageVector = Icons.Default.Lock,
                            contentDescription = context.getString(R.string.ui_dash_sign_out),
                            tint = accentOrange
                        )
                    }
                }
            )
        },
        containerColor = navyDark
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            val selectedIndex = visibleTabs.indexOf(selectedTab).coerceAtLeast(0)
            ScrollableTabRow(
                selectedTabIndex = selectedIndex,
                containerColor = navyDark,
                contentColor = accentOrange,
                edgePadding = 0.dp,
                indicator = { tabPositions ->
                    if (selectedIndex < tabPositions.size) {
                        TabRowDefaults.SecondaryIndicator(
                            modifier = Modifier.tabIndicatorOffset(tabPositions[selectedIndex]),
                            color = accentOrange
                        )
                    }
                }
            ) {
                visibleTabs.forEach { tab ->
                    val isSel = selectedTab == tab
                    Tab(
                        selected = isSel,
                        onClick = { selectedTab = tab },
                        text = {
                            Text(
                                stringResource(tab.labelRes),
                                color = if (isSel) accentOrange else mikudColors().muted
                            )
                        }
                    )
                }
            }

            when (selectedTab) {
                DashboardTab.HOME -> HomeTabContent(
                    context = context,
                    whitelistModeEnabled = whitelistModeEnabled,
                    onWhitelistModeChanged = { enabled -> whitelistModeEnabled = enabled },
                    onIrA = { destino -> selectedTab = destino }
                )
                DashboardTab.WHITELIST -> WhitelistTabContent(
                    context = context,
                    onDisableWhitelist = {
                        PolicyManager(context).setWhitelistModeEnabled(false)
                        whitelistModeEnabled = false
                        selectedTab = DashboardTab.HOME
                    }
                )
                DashboardTab.APPS -> AppManagerTabContent(context)
                DashboardTab.POLICIES -> PoliciesTabContent(context)
                DashboardTab.DNS -> DnsActivityTabContent(context)
                DashboardTab.SERVICES -> ServicesTabContent(
                    context = context,
                    vpnRefreshTick = vpnRefreshTick,
                    onBumpVpnRefresh = onBumpVpnRefresh,
                    onTriggerPermissionsReauth = { showReauthDialogForPermissions = true },
                    onTriggerUninstallReauth = { showReauthDialogForUninstall = true }
                )
                DashboardTab.PROFILES -> PresetsTabContent(context)
            }
        }
    }
}

enum class DashboardTab(@StringRes val labelRes: Int) {
    HOME(R.string.ui_dash_tab_home),
    WHITELIST(R.string.ui_dash_tab_whitelist),
    APPS(R.string.ui_dash_tab_apps),
    POLICIES(R.string.ui_dash_tab_policies),
    DNS(R.string.ui_dash_tab_dns),
    SERVICES(R.string.ui_dash_tab_services),
    PROFILES(R.string.ui_dash_tab_profiles)
}

@Composable
fun HomeTabContent(
    context: Context,
    whitelistModeEnabled: Boolean,
    onWhitelistModeChanged: (Boolean) -> Unit,
    onIrA: (DashboardTab) -> Unit
) {
    val policyManager = remember { PolicyManager(context) }
    val prefs = remember { PrefsHelper.getMdmPrefs(context) }
    val homeScope = rememberCoroutineScope()
    var refreshKey by remember { mutableIntStateOf(0) }

    val accentOrange = mikudColors().acc
    val navyMedium = mikudColors().surface
    val rojo = mikudColors().danger
    val verde = mikudColors().ok
    val amarillo = mikudColors().warn

    // Re-read on every refresh instead of running a loop: this screen is looked at for a
    // few seconds, not left open. A `LaunchedEffect` with `delay` here would just be an
    // extra wake-up for nothing (battery policy).
    val suspendido = remember(refreshKey) { policyManager.isNivutSuspended() }
    val accesibilidadOk = remember(refreshKey) {
        try { org.nivut.app.util.AccessibilityEnforcer.isServiceRunning(context) }
        catch (e: Exception) { true }
    }
    val saludTunel = remember(refreshKey) {
        try { org.nivut.app.service.NivutVpnService.tunnelHealth(context) }
        catch (e: Exception) { org.nivut.app.service.NivutVpnService.HEALTH_UNKNOWN }
    }
    val listaBlancaOn = whitelistModeEnabled
    val simulando = remember(refreshKey, whitelistModeEnabled) { policyManager.isWhitelistSimulation() }
    val graciaActiva = remember(refreshKey) {
        try { org.nivut.app.mdm.GracePeriodManager.isActive(context) }
        catch (e: Exception) { false }
    }
    val graciaRestanteMs = remember(refreshKey) {
        try { org.nivut.app.mdm.GracePeriodManager.remainingMs(context) }
        catch (e: Exception) { 0L }
    }
    val nombreEquipo = remember(refreshKey) { prefs.getString("device_name", "") ?: "" }

    // The notices: ONLY what is wrong right now, ordered by severity.
    val avisos = buildList {
        if (suspendido) add(Triple(rojo, context.getString(R.string.ui_dash_nivut_is_suspended),
            context.getString(R.string.ui_dash_no_protection_is_active_the)))
        if (!accesibilidadOk) add(Triple(rojo, context.getString(R.string.ui_dash_the_visual_filter_is_down),
            context.getString(R.string.ui_dash_the_accessibility_service_is_not)))
        if (saludTunel == org.nivut.app.service.NivutVpnService.HEALTH_NO_CAPTURE ||
            saludTunel == org.nivut.app.service.NivutVpnService.HEALTH_NO_UPSTREAM) {
            add(Triple(amarillo, context.getString(R.string.ui_dash_tunnel_reports, saludTunel),
                context.getString(R.string.ui_dash_domain_filtering_may_not_be)))
        }
        if (saludTunel == org.nivut.app.service.NivutVpnService.HEALTH_OFF) {
            add(Triple(rojo, context.getString(R.string.ui_dash_the_dns_tunnel_is_off), context.getString(R.string.ui_dash_no_domain_is_being_filtered)))
        }
        if (listaBlancaOn && simulando) add(Triple(amarillo, context.getString(R.string.ui_dash_the_whitelist_is_in_simulation),
            context.getString(R.string.ui_dash_it_records_what_would_be)))
        if (graciaActiva) {
            val horas = graciaRestanteMs / 3_600_000L
            add(Triple(accentOrange, context.getString(R.string.ui_dash_setup_period_is_active),
                context.getString(R.string.ui_dash_grace_hours_left, horas)))
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text(
                if (nombreEquipo.isNotBlank()) nombreEquipo else context.getString(R.string.ui_dash_this_phone),
                color = mikudColors().ink, fontSize = 22.sp, fontWeight = FontWeight.Bold
            )
        }

        // ── Status ──
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = navyMedium),
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(context.getString(R.string.ui_dash_status), color = accentOrange,
                        fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    if (avisos.isEmpty()) {
                        Text(
                            "✓ " + context.getString(R.string.ui_dash_all_good_the_visual_filter),
                            color = verde, fontSize = 13.sp
                        )
                    } else {
                        avisos.forEach { (color, titulo, detalle) ->
                            Column {
                                Text("• " + titulo, color = color,
                                    fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                Text(detalle,
                                    color = mikudColors().muted, fontSize = 12.sp)
                            }
                        }
                    }
                    TextButton(onClick = { refreshKey++ }) {
                        Text(context.getString(R.string.ui_dash_check_again), color = accentOrange, fontSize = 13.sp)
                    }
                }
            }
        }

        // ── Whitelist mode (hidden until turned on here) ──
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = navyMedium),
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                context.getString(R.string.ui_dash_turn_on_whitelist_mode),
                                color = accentOrange,
                                fontWeight = FontWeight.Bold,
                                fontSize = 15.sp
                            )
                            Text(
                                if (listaBlancaOn) {
                                    if (simulando) context.getString(R.string.ui_dash_on_simulation_the_whitelist_tab)
                                    else context.getString(R.string.ui_dash_on_strict_only_the_domains)
                                } else {
                                    context.getString(R.string.ui_dash_off_the_phone_works_in)
                                },
                                color = mikudColors().muted,
                                fontSize = 12.sp
                            )
                        }
                        Switch(
                            checked = listaBlancaOn,
                            onCheckedChange = { enabled ->
                                policyManager.setWhitelistModeEnabled(enabled)
                                onWhitelistModeChanged(enabled)
                                refreshKey++
                                Toast.makeText(
                                    context,
                                    if (enabled) context.getString(R.string.ui_dash_whitelist_mode_turned_on) else context.getString(R.string.ui_dash_whitelist_mode_turned_off_back),
                                    Toast.LENGTH_SHORT
                                ).show()
                            },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = mikudColors().onAcc,
                                checkedTrackColor = accentOrange
                            )
                        )
                    }
                    if (listaBlancaOn) {
                        TextButton(onClick = { onIrA(DashboardTab.WHITELIST) }) {
                            Text(context.getString(R.string.ui_dash_open_whitelist), color = accentOrange, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        }
                    }
                }
            }
        }

        // ── Quick setup (the SAME card as the Profiles tab) ──
        item {
            MasterProfilesCard(policyManager = policyManager, onApplied = { refreshKey++ })
        }

        // ── Where to go ──
        item {
            Text(context.getString(R.string.ui_dash_configure), color = mikudColors().ink,
                fontWeight = FontWeight.Bold, fontSize = 16.sp)
        }

        val destinos = buildList {
            if (listaBlancaOn) {
                add(Triple(DashboardTab.WHITELIST, "🛡️ " + context.getString(R.string.ui_dash_whitelist),
                    context.getString(R.string.ui_dash_allowed_and_blocked_apps_and)))
            }
            add(Triple(DashboardTab.APPS, "🧩 " + context.getString(R.string.ui_dash_apps),
                context.getString(R.string.ui_dash_hide_suspend_or_uninstall_apps)))
            add(Triple(DashboardTab.POLICIES, "🔒 " + context.getString(R.string.ui_dash_policies),
                context.getString(R.string.ui_dash_system_switches_camera_wi_fi)))
            add(Triple(DashboardTab.DNS, "🌐 " + "DNS",
                context.getString(R.string.ui_dash_force_allow_or_force_block)))
            add(Triple(DashboardTab.SERVICES, "⚙️ " + context.getString(R.string.ui_dash_services),
                context.getString(R.string.ui_dash_accessibility_vpn_admin_pin_and)))
            add(Triple(DashboardTab.PROFILES, "📋 " + context.getString(R.string.ui_dash_profiles),
                context.getString(R.string.ui_dash_export_and_import_this_device)))
        }

        items(destinos) { (destino, titulo, detalle) ->
            Card(
                colors = CardDefaults.cardColors(containerColor = navyMedium),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onIrA(destino) },
                shape = RoundedCornerShape(12.dp)
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text(titulo, color = mikudColors().ink, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    Spacer(Modifier.height(3.dp))
                    Text(detalle, color = mikudColors().muted, fontSize = 12.sp)
                }
            }
        }

        item { Spacer(Modifier.height(24.dp)) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PoliciesTabContent(context: Context) {
    val policyManager = remember { PolicyManager(context) }
    var refreshKey by remember { mutableIntStateOf(0) }
    
    val prefs = remember { org.nivut.app.util.PrefsHelper.getMdmPrefs(context) }
    var deviceNameInput by remember { mutableStateOf(prefs.getString("device_name", "") ?: "") }

    val isSuspendedNow = remember(refreshKey) { policyManager.isNivutSuspended() }
    val suspendedSince = remember(refreshKey) { policyManager.getNivutSuspendedAt() }
    val policyScope = rememberCoroutineScope()
    var suspendBusy by remember { mutableStateOf(false) }
    var suspendSwitchSyncKey by remember { mutableIntStateOf(0) }
    var pendingSuspendConfirm by remember { mutableStateOf(false) }
    var pendingKioskConfirm by remember { mutableStateOf(false) }
    var pendingIabEnforceConfirm by remember { mutableStateOf(false) }
    var policySearchQuery by rememberSaveable { mutableStateOf("") }
    var onlyEnabledPolicies by rememberSaveable { mutableStateOf(false) }

    val allSections = remember(refreshKey) {
        listOf(
            PolicySection(
                title = context.getString(R.string.ui_dash_play_store_blocking),
                items = listOf(
                    PolicySwitchItem(
                        key = "playStoreOpenNoImages",
                        label = context.getString(R.string.ui_dash_google_play_without_images_authorized),
                        isChecked = policyManager.isPlayStoreOpenNoImagesEnabled(),
                        onCheckedChange = { policyManager.setPlayStoreOpenNoImages(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "playStoreAppBlocked",
                        label = context.getString(R.string.ui_dash_block_play_store_block_the),
                        isChecked = policyManager.isPlayStoreAppBlocked(),
                        onCheckedChange = { policyManager.setPlayStoreAppBlocked(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "playStoreAccessibilityBlocked",
                        label = context.getString(R.string.ui_dash_block_play_store_via_accessibility),
                        isChecked = policyManager.isPlayStoreAccessibilityBlocked(),
                        onCheckedChange = { policyManager.setPlayStoreAccessibilityBlocked(it).also { refreshKey++ } }
                    )
                )
            ),
            PolicySection(
                title = context.getString(R.string.ui_dash_system_policies_device_owner),
                items = listOf(
                    PolicySwitchItem(
                        key = "factoryResetBlocked",
                        label = context.getString(R.string.ui_dash_block_factory_reset),
                        subtitle = context.getString(R.string.ui_dash_sub_factory),
                        isChecked = policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_FACTORY_RESET),
                        onCheckedChange = { policyManager.setFactoryResetBlocked(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "frpEnabled",
                        label = context.getString(R.string.ui_dash_reset_protection_frp),
                        isChecked = policyManager.isFrpEnabled(),
                        onCheckedChange = { policyManager.setFrpPolicy(policyManager.getFrpAccounts(), policyManager.useDefaultFrp(), it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "installAppsBlocked",
                        label = context.getString(R.string.ui_dash_block_app_installation),
                        isChecked = policyManager.isInstallAppsBlocked(),
                        onCheckedChange = { policyManager.setInstallAppsBlocked(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "uninstallAppsBlocked",
                        label = context.getString(R.string.ui_dash_block_app_uninstallation),
                        isChecked = policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_UNINSTALL_APPS),
                        onCheckedChange = { policyManager.setUninstallAppsBlocked(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "adbBlocked",
                        label = context.getString(R.string.ui_dash_block_adb_and_developer_options),
                        isChecked = policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_DEBUGGING_FEATURES),
                        onCheckedChange = { policyManager.setDebuggingFeaturesBlocked(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "userSwitchBlocked",
                        label = context.getString(R.string.ui_dash_block_user_switching),
                        isChecked = policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_USER_SWITCH),
                        onCheckedChange = { policyManager.setUserSwitchBlocked(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "modifyAccountsBlocked",
                        label = context.getString(R.string.ui_dash_block_account_changes),
                        isChecked = policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_MODIFY_ACCOUNTS),
                        onCheckedChange = { policyManager.setModifyAccountsBlocked(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "safeBootBlocked",
                        label = context.getString(R.string.ui_dash_block_safe_boot),
                        isChecked = policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_SAFE_BOOT),
                        onCheckedChange = { policyManager.setSafeBootBlocked(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "unknownSourcesBlocked",
                        label = context.getString(R.string.ui_dash_block_unknown_sources_apk),
                        isChecked = policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES),
                        onCheckedChange = { policyManager.setUnknownSourcesBlocked(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "wifiBlocked",
                        label = context.getString(R.string.ui_dash_block_network_wi_fi_data),
                        isChecked = policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_CONFIG_WIFI),
                        onCheckedChange = { policyManager.setWifiConfigBlocked(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "vpnBlocked",
                        label = context.getString(R.string.ui_dash_block_vpn_settings),
                        isChecked = policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_CONFIG_VPN),
                        onCheckedChange = { policyManager.setVpnConfigBlocked(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "appsControlBlocked",
                        label = context.getString(R.string.ui_dash_block_app_control),
                        isChecked = policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_APPS_CONTROL),
                        onCheckedChange = { policyManager.setAppsControlBlocked(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "adjustVolumeBlocked",
                        label = context.getString(R.string.ui_dash_block_volume_changes),
                        isChecked = policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_ADJUST_VOLUME),
                        onCheckedChange = { policyManager.setAdjustVolumeBlocked(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "accessibilityProtected",
                        label = context.getString(R.string.ui_dash_protect_the_accessibility_service),
                        isChecked = policyManager.isAccessibilityProtectionEnabled(),
                        onCheckedChange = { policyManager.setAccessibilityProtection(it).also { refreshKey++ } }
                    )
                )
            ),
            PolicySection(
                title = context.getString(R.string.ui_dash_additional_restrictions),
                items = PolicySpec.EXTRA_RESTRICTIONS.map { spec ->
                    PolicySwitchItem(
                        key = spec.reportField,
                        label = spec.label,
                        subtitle = if (spec.supportedHere) null
                        else context.getString(R.string.ui_dash_unsupported_android, Build.VERSION.RELEASE, spec.minSdk),
                        isChecked = policyManager.isExtraRestrictionEnabled(spec),
                        enabled = spec.supportedHere,
                        onCheckedChange = { enabled ->
                            policyManager.setExtraRestriction(spec, enabled).also { refreshKey++ }
                        }
                    )
                }
            ),
            PolicySection(
                title = context.getString(R.string.ui_dash_kiosk_mode_pin_to_the),
                items = listOf(
                    PolicySwitchItem(
                        key = "kioskLockTaskEnabled",
                        label = context.getString(R.string.ui_dash_kiosk_mode_pin_to_the),
                        subtitle = context.getString(R.string.ui_dash_sub_kiosk),
                        isChecked = policyManager.isKioskLockTaskEnabled(),
                        onCheckedChange = { wantKiosk ->
                            if (wantKiosk) {
                                pendingKioskConfirm = true
                                false
                            } else {
                                policyManager.setKioskLockTaskEnabled(false).also { refreshKey++ }
                            }
                        }
                    )
                )
            ),
            PolicySection(
                title = context.getString(R.string.ui_dash_accessibility_protections),
                items = listOf(
                    PolicySwitchItem(
                        key = "googleAccountWebBlocked",
                        label = context.getString(R.string.ui_dash_block_google_account_settings_history),
                        isChecked = policyManager.isGoogleAccountWebBlocked(),
                        onCheckedChange = { policyManager.setGoogleAccountWebBlocked(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "googleAccountBlockStrict",
                        label = context.getString(R.string.ui_dash_strict_mode_open_no_account),
                        isChecked = policyManager.isGoogleAccountBlockStrict(),
                        onCheckedChange = { policyManager.setGoogleAccountBlockStrict(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "captivePortalGuard",
                        label = context.getString(R.string.ui_dash_watch_the_wi_fi_sign),
                        isChecked = policyManager.isCaptivePortalGuardEnabled(),
                        onCheckedChange = { policyManager.setCaptivePortalGuard(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "captivePortalCoverImages",
                        label = context.getString(R.string.ui_dash_cover_images_in_the_captive),
                        isChecked = policyManager.isCaptivePortalCoverImagesEnabled(),
                        onCheckedChange = { policyManager.setCaptivePortalCoverImages(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "contactPhotoPickerBlocked",
                        label = context.getString(R.string.ui_dash_block_the_contact_photo_and),
                        isChecked = policyManager.isContactPhotoPickerBlocked(),
                        onCheckedChange = { policyManager.setContactPhotoPickerBlocked(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "geminiMessagesBlocked",
                        label = context.getString(R.string.ui_dash_block_gemini_in_messages),
                        isChecked = policyManager.isGeminiMessagesBlocked(),
                        onCheckedChange = { policyManager.setGeminiMessagesBlocked(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "localeChangeBlocked",
                        label = context.getString(R.string.ui_dash_block_system_language_changes),
                        isChecked = policyManager.isLocaleChangeBlocked(),
                        onCheckedChange = { policyManager.setLocaleChangeBlocked(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "settingsEvasionEnabled",
                        label = context.getString(R.string.ui_dash_auto_evade_in_settings),
                        isChecked = policyManager.isSettingsEvasionEnabled(),
                        onCheckedChange = { policyManager.setSettingsEvasionEnabled(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "accBounceSettings",
                        label = context.getString(R.string.ui_dash_bounce_out_of_the_accessibility),
                        isChecked = policyManager.isAccBounceSettingsEnabled(),
                        onCheckedChange = { policyManager.setAccBounceSettings(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "accNag",
                        label = context.getString(R.string.ui_dash_repeated_alert_every_18_s),
                        isChecked = policyManager.isAccNagEnabled(),
                        onCheckedChange = { policyManager.setAccNag(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "accSuspendAll",
                        label = context.getString(R.string.ui_dash_suspend_all_apps_while_it),
                        isChecked = policyManager.isAccSuspendAllEnabled(),
                        onCheckedChange = { policyManager.setAccSuspendAll(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "bootGateWaitAccessibility",
                        label = context.getString(R.string.ui_dash_protected_boot_also_wait_for),
                        isChecked = policyManager.isBootGateWaitAccessibilityEnabled(),
                        onCheckedChange = { policyManager.setBootGateWaitAccessibility(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "iabFinderEnabled",
                        label = context.getString(R.string.ui_dash_embedded_browser_detector_iab),
                        isChecked = policyManager.isEmbeddedBrowserFinderEnabled(),
                        onCheckedChange = { policyManager.setEmbeddedBrowserFinder(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "iabFinderStrict",
                        label = context.getString(R.string.ui_dash_strict_mode_block_large_webviews),
                        isChecked = policyManager.getEmbeddedBrowserMode() == EmbeddedBrowserDetector.MODE_STRICT,
                        onCheckedChange = { strict ->
                            val m = if (strict) EmbeddedBrowserDetector.MODE_STRICT else EmbeddedBrowserDetector.MODE_STANDARD
                            policyManager.setEmbeddedBrowserMode(m).also { refreshKey++ }
                        }
                    ),
                    PolicySwitchItem(
                        key = "iabFinderEnforce",
                        label = context.getString(R.string.ui_dash_really_block_embedded_browsers_off),
                        isChecked = !policyManager.isEmbeddedBrowserSimulation(),
                        onCheckedChange = { enforce ->
                            if (enforce) {
                                pendingIabEnforceConfirm = true
                                false
                            } else {
                                policyManager.setEmbeddedBrowserSimulation(true).also { refreshKey++ }
                            }
                        }
                    )
                )
            ),
            PolicySection(
                title = context.getString(R.string.ui_dash_protected_boot),
                items = listOf(
                    PolicySwitchItem(
                        key = "bootGateEnabled",
                        label = context.getString(R.string.ui_dash_protected_boot_close_the_network),
                        subtitle = context.getString(R.string.ui_dash_sub_bootgate),
                        isChecked = policyManager.isBootGateEnabled(),
                        onCheckedChange = { policyManager.setBootGateEnabled(it).also { refreshKey++ } }
                    )
                )
            ),
            PolicySection(
                title = context.getString(R.string.ui_dash_hardware_and_screen_control),
                items = listOf(
                    PolicySwitchItem(
                        key = "cameraDisabled",
                        label = context.getString(R.string.ui_dash_disable_the_camera),
                        isChecked = policyManager.isCameraDisabled(),
                        onCheckedChange = { policyManager.setCameraDisabled(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "screenCaptureBlocked",
                        label = context.getString(R.string.ui_dash_block_screenshots),
                        isChecked = policyManager.isScreenCaptureBlocked(),
                        onCheckedChange = { policyManager.setScreenCaptureBlocked(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "dateTimeConfigBlocked",
                        label = context.getString(R.string.ui_dash_block_date_time_change),
                        isChecked = policyManager.isDateTimeConfigBlocked(),
                        onCheckedChange = { policyManager.setDateTimeConfigBlocked(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "blockAssistant",
                        label = context.getString(R.string.ui_dash_block_assistant),
                        isChecked = policyManager.isBlockAssistantEnabled(),
                        onCheckedChange = { policyManager.setBlockAssistant(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "statusBarDisabled",
                        label = context.getString(R.string.ui_dash_block_the_notification_bar_android),
                        isChecked = policyManager.isStatusBarDisabled(),
                        onCheckedChange = { policyManager.setStatusBarDisabled(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "persistentNotificationsEnabled",
                        label = context.getString(R.string.ui_dash_persistent_status_bar_notifications_vpn),
                        isChecked = policyManager.isPersistentNotificationsEnabled(),
                        onCheckedChange = { policyManager.setPersistentNotificationsEnabled(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "keyguardDisabled",
                        label = context.getString(R.string.ui_dash_disable_the_screen_lock_keyguard),
                        isChecked = policyManager.isKeyguardDisabled(),
                        onCheckedChange = { policyManager.setKeyguardDisabled(it).also { refreshKey++ } }
                    )
                )
            ),
            PolicySection(
                title = context.getString(R.string.ui_dash_connectivity_and_filters),
                items = listOf(
                    PolicySwitchItem(
                        key = "internetBlocked",
                        label = context.getString(R.string.ui_dash_block_all_internet_wi_fi),
                        subtitle = context.getString(R.string.ui_dash_sub_internet),
                        isChecked = policyManager.isInternetBlocked(),
                        onCheckedChange = { policyManager.setInternetBlocked(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "browsersSuspended",
                        label = context.getString(R.string.ui_dash_disable_web_browsers_chrome_firefox),
                        isChecked = policyManager.areBrowsersSuspended(),
                        onCheckedChange = { policyManager.setBrowsersSuspended(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "systemWebViewSuspended",
                        label = context.getString(R.string.ui_dash_disable_the_system_webview_global),
                        isChecked = policyManager.isSystemWebViewSuspended(),
                        onCheckedChange = { policyManager.setSystemWebViewSuspended(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "bluetoothBlocked",
                        label = context.getString(R.string.ui_dash_block_bluetooth),
                        isChecked = policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_BLUETOOTH),
                        onCheckedChange = { policyManager.setBluetoothBlocked(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "bluetoothSharingBlocked",
                        label = context.getString(R.string.ui_dash_block_bluetooth_file_sharing),
                        isChecked = policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_BLUETOOTH_SHARING),
                        onCheckedChange = { policyManager.setBluetoothSharingBlocked(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "externalMediaBlocked",
                        label = context.getString(R.string.ui_dash_block_external_storage_mounting_usb),
                        isChecked = policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_MOUNT_PHYSICAL_MEDIA),
                        onCheckedChange = { policyManager.setExternalMediaBlocked(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "tetheringBlocked",
                        label = context.getString(R.string.ui_dash_block_hotspot_tethering),
                        isChecked = policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_CONFIG_TETHERING),
                        onCheckedChange = { policyManager.setTetheringBlocked(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "adBlockingEnabled",
                        label = context.getString(R.string.ui_dash_dns_ad_filter_adblock),
                        isChecked = policyManager.isAdBlockingEnabled(),
                        onCheckedChange = { policyManager.setAdBlockingEnabled(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "hageziAutoUpdate",
                        label = context.getString(R.string.ui_dash_hagezi_auto_update),
                        subtitle = context.getString(R.string.ui_dash_hagezi_auto_update_sub),
                        isChecked = org.nivut.app.update.HageziListManager.isMasterEnabled(context),
                        onCheckedChange = {
                            org.nivut.app.update.HageziListManager.setMasterEnabled(context, it)
                            refreshKey++
                            true
                        }
                    ),
                    PolicySwitchItem(
                        key = "hageziNsfw",
                        label = context.getString(R.string.ui_dash_hagezi_cat_nsfw),
                        isChecked = org.nivut.app.update.HageziListManager.isCategoryEnabled(
                            context, org.nivut.app.update.HageziListManager.Category.NSFW
                        ),
                        enabled = org.nivut.app.update.HageziListManager.isMasterEnabled(context),
                        onCheckedChange = {
                            org.nivut.app.update.HageziListManager.setCategoryEnabled(
                                context, org.nivut.app.update.HageziListManager.Category.NSFW, it
                            )
                            refreshKey++
                            true
                        }
                    ),
                    PolicySwitchItem(
                        key = "hageziGambling",
                        label = context.getString(R.string.ui_dash_hagezi_cat_gambling),
                        isChecked = org.nivut.app.update.HageziListManager.isCategoryEnabled(
                            context, org.nivut.app.update.HageziListManager.Category.GAMBLING
                        ),
                        enabled = org.nivut.app.update.HageziListManager.isMasterEnabled(context),
                        onCheckedChange = {
                            org.nivut.app.update.HageziListManager.setCategoryEnabled(
                                context, org.nivut.app.update.HageziListManager.Category.GAMBLING, it
                            )
                            refreshKey++
                            true
                        }
                    ),
                    PolicySwitchItem(
                        key = "hageziVpnBypass",
                        label = context.getString(R.string.ui_dash_hagezi_cat_vpn_bypass),
                        isChecked = org.nivut.app.update.HageziListManager.isCategoryEnabled(
                            context, org.nivut.app.update.HageziListManager.Category.VPN_PROXY_BYPASS
                        ),
                        enabled = org.nivut.app.update.HageziListManager.isMasterEnabled(context),
                        onCheckedChange = {
                            org.nivut.app.update.HageziListManager.setCategoryEnabled(
                                context, org.nivut.app.update.HageziListManager.Category.VPN_PROXY_BYPASS, it
                            )
                            refreshKey++
                            true
                        }
                    ),
                    PolicySwitchItem(
                        key = "hageziFake",
                        label = context.getString(R.string.ui_dash_hagezi_cat_fake),
                        isChecked = org.nivut.app.update.HageziListManager.isCategoryEnabled(
                            context, org.nivut.app.update.HageziListManager.Category.FAKE
                        ),
                        enabled = org.nivut.app.update.HageziListManager.isMasterEnabled(context),
                        onCheckedChange = {
                            org.nivut.app.update.HageziListManager.setCategoryEnabled(
                                context, org.nivut.app.update.HageziListManager.Category.FAKE, it
                            )
                            refreshKey++
                            true
                        }
                    ),
                    PolicySwitchItem(
                        key = "hageziProMini",
                        label = context.getString(R.string.ui_dash_hagezi_cat_pro_mini),
                        isChecked = org.nivut.app.update.HageziListManager.isCategoryEnabled(
                            context, org.nivut.app.update.HageziListManager.Category.PRO_MINI
                        ),
                        enabled = org.nivut.app.update.HageziListManager.isMasterEnabled(context),
                        onCheckedChange = {
                            org.nivut.app.update.HageziListManager.setCategoryEnabled(
                                context, org.nivut.app.update.HageziListManager.Category.PRO_MINI, it
                            )
                            refreshKey++
                            true
                        }
                    ),
                    PolicySwitchItem(
                        key = "gifsBlocked",
                        label = context.getString(R.string.ui_dash_block_gifs_and_stickers_in),
                        isChecked = policyManager.isGifsBlocked(),
                        onCheckedChange = { policyManager.setGifsBlocked(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "stealthModeEnabled",
                        label = context.getString(R.string.ui_dash_hidden_mode_stealth),
                        subtitle = context.getString(R.string.ui_dash_sub_stealth),
                        isChecked = isStealthModeEnabled(context),
                        onCheckedChange = { setStealthModeEnabled(context, it).also { refreshKey++ } }
                    )
                )
            ),
            PolicySection(
                title = context.getString(R.string.ui_dash_service_filters),
                items = listOf(
                    PolicySwitchItem(
                        key = "whatsappBlockStatus",
                        label = context.getString(R.string.ui_dash_block_status_whatsapp),
                        isChecked = policyManager.isWhatsAppBlockStatusEnabled(),
                        onCheckedChange = {
                            policyManager.setWhatsAppBlockStatus(it)
                            refreshKey++
                            true
                        }
                    ),
                    PolicySwitchItem(
                        key = "whatsappBlockChannels",
                        label = context.getString(R.string.ui_dash_block_channels_whatsapp),
                        isChecked = policyManager.isWhatsAppBlockChannelsEnabled(),
                        onCheckedChange = {
                            policyManager.setWhatsAppBlockChannels(it)
                            refreshKey++
                            true
                        }
                    ),
                    PolicySwitchItem(
                        key = "whatsappBlockMedia",
                        label = context.getString(R.string.ui_dash_block_media_whatsapp),
                        isChecked = policyManager.isWhatsAppBlockMediaEnabled(),
                        onCheckedChange = {
                            val ok = policyManager.setWhatsAppBlockMedia(it)
                            refreshKey++
                            ok
                        }
                    ),
                    PolicySwitchItem(
                        key = "whatsappBlockGroupLinks",
                        label = context.getString(R.string.ui_dash_block_group_links_whatsapp),
                        isChecked = policyManager.isWhatsAppBlockGroupLinksEnabled(),
                        onCheckedChange = {
                            val ok = policyManager.setWhatsAppBlockGroupLinks(it)
                            refreshKey++
                            ok
                        }
                    ),
                    PolicySwitchItem(
                        key = "whatsappBlockVideoGif",
                        label = context.getString(R.string.ui_dash_block_video_gif_whatsapp),
                        isChecked = policyManager.isWhatsAppBlockVideoGifEnabled(),
                        onCheckedChange = {
                            val ok = policyManager.setWhatsAppBlockVideoGif(it)
                            // Folder cleaning needs all-files access on Android 11+. Ask for it only
                            // when turning the switch on; the DNS and accessibility layers work
                            // without it. The user grants it in a system settings screen.
                            if (it &&
                                android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R &&
                                !android.os.Environment.isExternalStorageManager()
                            ) {
                                try {
                                    context.startActivity(
                                        android.content.Intent(
                                            android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                            android.net.Uri.parse("package:" + context.packageName)
                                        ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                } catch (_: Throwable) {
                                    try {
                                        context.startActivity(
                                            android.content.Intent(
                                                android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION
                                            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                        )
                                    } catch (_: Throwable) {}
                                }
                            }
                            refreshKey++
                            ok
                        }
                    ),
                    PolicySwitchItem(
                        key = "whatsappBlockExternalVideoIntents",
                        label = context.getString(R.string.ui_dash_block_external_video_intents),
                        isChecked = policyManager.isWhatsAppBlockExternalVideoIntentsEnabled(),
                        onCheckedChange = {
                            val ok = policyManager.setWhatsAppBlockExternalVideoIntents(it)
                            refreshKey++
                            ok
                        }
                    ),
                    PolicySwitchItem(
                        key = "spotifyBlockMedia",
                        label = context.getString(R.string.ui_dash_block_media_spotify),
                        isChecked = policyManager.isSpotifyBlockMediaEnabled(),
                        onCheckedChange = {
                            val ok = policyManager.setSpotifyBlockMedia(it)
                            refreshKey++
                            ok
                        }
                    ),
                    PolicySwitchItem(
                        key = "mapsBlockPhotos",
                        label = context.getString(R.string.ui_dash_block_media_maps),
                        isChecked = policyManager.isMapsBlockMediaEnabled(),
                        onCheckedChange = {
                            val ok = policyManager.setMapsBlockMedia(it)
                            refreshKey++
                            ok
                        }
                    ),
                    PolicySwitchItem(
                        key = "blockPopularRestricted",
                        label = context.getString(R.string.ui_dash_block_popular_non_kosher_apps),
                        isChecked = policyManager.isBlockPopularRestrictedEnabled(),
                        onCheckedChange = { policyManager.setBlockPopularRestricted(it).also { refreshKey++ } }
                    ),
                    PolicySwitchItem(
                        key = "hideSuspendedApps",
                        label = context.getString(R.string.ui_dash_hide_the_icon_when_an),
                        isChecked = policyManager.isHideSuspendedApps(),
                        onCheckedChange = {
                            policyManager.setHideSuspendedApps(it)
                            refreshKey++
                            true
                        }
                    )
                )
            )
        )
    }

    val normalizedQuery = normalizePolicySearch(policySearchQuery.trim())
    val activeCount = allSections.sumOf { s -> s.items.count { it.isChecked } } + if (isSuspendedNow) 1 else 0
    val totalCount = allSections.sumOf { it.items.size } + 1
    val filteredSections = remember(allSections, normalizedQuery, onlyEnabledPolicies) {
        allSections.mapNotNull { section ->
            val sectionMatches = normalizedQuery.isNotBlank() && (
                normalizePolicySearch(section.title).contains(normalizedQuery)
                )
            val matchingItems = section.items.filter { item ->
                val matchesEnabled = !onlyEnabledPolicies || item.isChecked
                val matchesQuery = normalizedQuery.isBlank() ||
                    sectionMatches ||
                    normalizePolicySearch(item.label).contains(normalizedQuery) ||
                    normalizePolicySearch(item.key).contains(normalizedQuery)
                matchesEnabled && matchesQuery
            }
            if (matchingItems.isEmpty()) null else section.copy(items = matchingItems)
        }
    }
    val isTempInstallActiveNow = org.nivut.app.mdm.TempInstallWindowManager.isActive(context)
    val showTempInstallCard = isTempInstallActiveNow || (
        !onlyEnabledPolicies && (
            normalizedQuery.isBlank() ||
                normalizePolicySearch(context.getString(R.string.ui_dash_allow_installing_apps_temporary) + " " + context.getString(R.string.ui_dash_temporary_installation_on) + " Play Store")
                    .contains(normalizedQuery)
            )
        )
    val showSuspendCard = (normalizedQuery.isBlank() ||
        normalizePolicySearch(context.getString(R.string.ui_dash_suspend_nivut) + " " + context.getString(R.string.ui_dash_suspension_on) + " nivutSuspended").contains(normalizedQuery)) &&
        (!onlyEnabledPolicies || isSuspendedNow)
    val showSetupCards = normalizedQuery.isBlank() && !onlyEnabledPolicies
    val showWatermarkCard = (normalizedQuery.isBlank() ||
        normalizePolicySearch(context.getString(R.string.ui_dash_watermark_title) + " watermark סימן מים").contains(normalizedQuery)) &&
        (!onlyEnabledPolicies || WatermarkConfig.isEnabled(context))

    val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
    val isDeviceOwner = dpm.isDeviceOwnerApp(context.packageName)

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item(key = "policy_search_bar") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = policySearchQuery,
                    onValueChange = { policySearchQuery = it },
                    placeholder = { Text(context.getString(R.string.ui_dash_search_policy), color = mikudColors().muted) },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, tint = mikudColors().acc) },
                    trailingIcon = {
                        if (policySearchQuery.isNotEmpty()) {
                            IconButton(onClick = { policySearchQuery = "" }) {
                                Icon(Icons.Default.Close, contentDescription = context.getString(R.string.ui_dash_clear_search), tint = mikudColors().muted)
                            }
                        }
                    },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = mikudColors().acc,
                        unfocusedBorderColor = mikudColors().line,
                        focusedTextColor = mikudColors().ink,
                        unfocusedTextColor = mikudColors().ink,
                        focusedContainerColor = mikudColors().surface,
                        unfocusedContainerColor = mikudColors().surface
                    ),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilterChip(
                        selected = onlyEnabledPolicies,
                        onClick = { onlyEnabledPolicies = !onlyEnabledPolicies },
                        label = { Text(context.getString(R.string.ui_dash_only_on), fontSize = 12.sp) },
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = mikudColors().surface,
                            labelColor = mikudColors().muted,
                            selectedContainerColor = mikudColors().acc,
                            selectedLabelColor = mikudColors().onAcc
                        )
                    )
                    Text(
                        text = context.getString(R.string.ui_dash_active_count, activeCount, totalCount),
                        color = mikudColors().muted,
                        fontSize = 12.sp
                    )
                }
            }
        }

        // ──────────────────────────────────────────────
        // Temporary Nivut suspension
        //
        // Goes first, with its own colors on purpose: it is the only switch on this
        // screen that turns EVERYTHING else off, and a device left suspended by
        // mistake has no protection at all.
        // ──────────────────────────────────────────────
        if (showSuspendCard) {
            item(key = "suspend_nivut_card") {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = if (isSuspendedNow) mikudColors().warnSoft else mikudColors().surface
                    ),
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            if (isSuspendedNow) context.getString(R.string.ui_dash_nivut_suspended) else context.getString(R.string.ui_dash_suspend_nivut),
                            color = if (isSuspendedNow) mikudColors().ink else mikudColors().acc,
                            fontWeight = FontWeight.Bold,
                            fontSize = 16.sp
                        )
                        Text(
                            if (isSuspendedNow)
                                context.getString(R.string.ui_dash_all_restrictions_are_lifted_and)
                            else
                                context.getString(R.string.ui_dash_temporarily_lifts_all_restrictions_and),
                            color = mikudColors().muted,
                            fontSize = 12.sp
                        )
                        if (isSuspendedNow && suspendedSince > 0L) {
                            Text(
                                context.getString(R.string.ui_dash_suspended_since, java.text.SimpleDateFormat("dd/MM/yyyy HH:mm", java.util.Locale.getDefault())
                                    .format(java.util.Date(suspendedSince))),
                                color = mikudColors().muted,
                                fontSize = 11.sp
                            )
                        }
                        key(suspendSwitchSyncKey) {
                            PolicySwitchRow(
                                label = if (suspendBusy) context.getString(R.string.ui_dash_suspension_on_applying) else context.getString(R.string.ui_dash_suspension_on),
                                isChecked = isSuspendedNow,
                                enabled = !suspendBusy,
                                onCheckedChange = { wantSuspend ->
                                    if (suspendBusy) {
                                        false
                                    } else if (wantSuspend) {
                                        // Mandatory confirmation: it is destructive in the
                                        // sense that it leaves the device completely open.
                                        pendingSuspendConfirm = true
                                        false // the switch only moves if the admin confirms
                                    } else {
                                        suspendBusy = true
                                        policyScope.launch {
                                            val ok = try {
                                                withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                                                    policyManager.setNivutSuspended(false)
                                                }
                                            } finally {
                                                suspendBusy = false
                                            }
                                            Toast.makeText(
                                                context,
                                                if (ok) context.getString(R.string.ui_dash_suspension_turned_off_restrictions_restored) else context.getString(R.string.ui_dash_could_not_turn_the_suspension),
                                                Toast.LENGTH_LONG
                                            ).show()
                                            suspendSwitchSyncKey++
                                            refreshKey++
                                        }
                                        true
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }

        if (showWatermarkCard) {
            item(key = "watermark_card") {
                val wmEnabled = WatermarkConfig.isEnabled(context)
                val protectionActive = WatermarkConfig.isProtectionActive(context)
                Card(
                    colors = CardDefaults.cardColors(containerColor = mikudColors().surface),
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            context.getString(R.string.ui_dash_watermark_title),
                            color = mikudColors().acc, fontWeight = FontWeight.Bold, fontSize = 16.sp
                        )
                        Text(
                            context.getString(R.string.ui_dash_watermark_desc),
                            color = mikudColors().muted, fontSize = 12.sp
                        )
                        PolicySwitchRow(
                            label = context.getString(R.string.ui_dash_watermark_enable),
                            subtitle = if (!protectionActive && !wmEnabled)
                                context.getString(R.string.ui_dash_watermark_needs_protection) else null,
                            isChecked = wmEnabled,
                            enabled = wmEnabled || protectionActive,
                            onCheckedChange = { want ->
                                if (want && !protectionActive) {
                                    Toast.makeText(
                                        context,
                                        context.getString(R.string.ui_dash_watermark_needs_protection),
                                        Toast.LENGTH_LONG
                                    ).show()
                                    false
                                } else {
                                    WatermarkConfig.setEnabled(context, want)
                                    WatermarkService.refresh(context)
                                    refreshKey++
                                    true
                                }
                            }
                        )
                        if (wmEnabled) {
                            val curStyle = WatermarkConfig.getStyle(context)
                            Text(
                                context.getString(R.string.ui_dash_watermark_style),
                                color = mikudColors().ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                WatermarkChip(
                                    context.getString(R.string.ui_dash_watermark_style_circle),
                                    curStyle == WatermarkConfig.Style.CIRCLE
                                ) {
                                    WatermarkConfig.setStyle(context, WatermarkConfig.Style.CIRCLE)
                                    WatermarkService.refresh(context); refreshKey++
                                }
                                WatermarkChip(
                                    context.getString(R.string.ui_dash_watermark_style_label),
                                    curStyle == WatermarkConfig.Style.LABEL
                                ) {
                                    WatermarkConfig.setStyle(context, WatermarkConfig.Style.LABEL)
                                    WatermarkService.refresh(context); refreshKey++
                                }
                                WatermarkChip(
                                    context.getString(R.string.ui_dash_watermark_style_logo),
                                    curStyle == WatermarkConfig.Style.LOGO
                                ) {
                                    WatermarkConfig.setStyle(context, WatermarkConfig.Style.LOGO)
                                    WatermarkService.refresh(context); refreshKey++
                                }
                            }
                            val curPos = WatermarkConfig.getPosition(context)
                            Text(
                                context.getString(R.string.ui_dash_watermark_position),
                                color = mikudColors().ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                WatermarkChip(
                                    context.getString(R.string.ui_dash_watermark_pos_top_start),
                                    curPos == WatermarkConfig.Position.TOP_START
                                ) {
                                    WatermarkConfig.setPosition(context, WatermarkConfig.Position.TOP_START)
                                    WatermarkService.refresh(context); refreshKey++
                                }
                                WatermarkChip(
                                    context.getString(R.string.ui_dash_watermark_pos_top_end),
                                    curPos == WatermarkConfig.Position.TOP_END
                                ) {
                                    WatermarkConfig.setPosition(context, WatermarkConfig.Position.TOP_END)
                                    WatermarkService.refresh(context); refreshKey++
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                WatermarkChip(
                                    context.getString(R.string.ui_dash_watermark_pos_bottom_start),
                                    curPos == WatermarkConfig.Position.BOTTOM_START
                                ) {
                                    WatermarkConfig.setPosition(context, WatermarkConfig.Position.BOTTOM_START)
                                    WatermarkService.refresh(context); refreshKey++
                                }
                                WatermarkChip(
                                    context.getString(R.string.ui_dash_watermark_pos_bottom_end),
                                    curPos == WatermarkConfig.Position.BOTTOM_END
                                ) {
                                    WatermarkConfig.setPosition(context, WatermarkConfig.Position.BOTTOM_END)
                                    WatermarkService.refresh(context); refreshKey++
                                }
                            }
                            var opacityDraft by remember(refreshKey) {
                                mutableStateOf(WatermarkConfig.getOpacity(context).toFloat())
                            }
                            Text(
                                context.getString(R.string.ui_dash_watermark_opacity) + "  " + opacityDraft.toInt() + "%",
                                color = mikudColors().ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold
                            )
                            Slider(
                                value = opacityDraft,
                                onValueChange = { opacityDraft = it },
                                onValueChangeFinished = {
                                    WatermarkConfig.setOpacity(context, opacityDraft.toInt())
                                    WatermarkService.refresh(context)
                                },
                                valueRange = 15f..100f,
                                colors = SliderDefaults.colors(
                                    thumbColor = mikudColors().acc,
                                    activeTrackColor = mikudColors().acc,
                                    inactiveTrackColor = mikudColors().line
                                )
                            )
                        }
                    }
                }
            }
        }

        if (normalizedQuery.isBlank()) {
            item(key = "theme_card") {
                Card(
                    colors = CardDefaults.cardColors(containerColor = mikudColors().surface),
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            context.getString(R.string.ui_settings_theme),
                            color = mikudColors().acc, fontWeight = FontWeight.Bold, fontSize = 16.sp
                        )
                        PolicySwitchRow(
                            label = context.getString(R.string.ui_settings_theme_dark),
                            subtitle = context.getString(R.string.ui_settings_theme_dark_desc),
                            isChecked = org.nivut.app.ui.theme.MikudMode.isDark,
                            enabled = true,
                            onCheckedChange = { want ->
                                org.nivut.app.ui.theme.MikudMode.set(context, want)
                                refreshKey++
                                true
                            }
                        )
                    }
                }
            }
        }

        if (showSetupCards) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = mikudColors().surface),
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(context.getString(R.string.ui_dash_device_identification), color = mikudColors().acc, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = deviceNameInput,
                            onValueChange = { deviceNameInput = it },
                            placeholder = { Text(context.getString(R.string.ui_dash_device_name), color = mikudColors().muted) },
                            singleLine = true,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = mikudColors().acc,
                                unfocusedBorderColor = mikudColors().line,
                                focusedTextColor = mikudColors().ink,
                                unfocusedTextColor = mikudColors().ink
                            ),
                            modifier = Modifier.weight(1f)
                        )
                        Button(
                            onClick = {
                                // Device name: stored locally only.
                                org.nivut.app.util.PrefsHelper.getMdmPrefs(context).edit()
                                    .putString("device_name", deviceNameInput.trim())
                                    .apply()
                                android.widget.Toast.makeText(context, context.getString(R.string.ui_dash_name_saved_successfully), android.widget.Toast.LENGTH_SHORT).show()
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = mikudColors().acc, contentColor = mikudColors().onAcc)
                        ) {
                            Text(context.getString(R.string.ui_dash_save), fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }

        if (!isDeviceOwner) {
            item {
                var showMultimediaDialog by remember { mutableStateOf(false) }
                Card(
                    colors = CardDefaults.cardColors(containerColor = mikudColors().dangerSoft),
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Info, context.getString(R.string.ui_dash_warning), tint = mikudColors().ink)
                            Spacer(modifier = Modifier.width(12.dp))
                            Text(
                                context.getString(R.string.ui_dash_warning_the_app_is_not),
                                color = mikudColors().ink,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        Button(
                            onClick = {
                                showMultimediaDialog = true
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = mikudColors().acc,
                                contentColor = mikudColors().onAcc
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(context.getString(R.string.ui_dash_enable_device_owner_without_a), fontWeight = FontWeight.Bold)
                        }
                    }
                }
                if (showMultimediaDialog) {
                    org.nivut.app.ui.provisioning.MultimediaProvisioningDialog(
                        onDismiss = {
                            showMultimediaDialog = false
                        },
                        onActivated = {
                            showMultimediaDialog = false
                            refreshKey++
                            Toast.makeText(context, context.getString(R.string.ui_dash_device_owner_enabled_successfully), Toast.LENGTH_LONG).show()
                        }
                    )
                }
            }
        }
        }

        if (filteredSections.isEmpty() && !showSuspendCard && !showTempInstallCard) {
            item(key = "policy_empty_state") {
                Card(
                    colors = CardDefaults.cardColors(containerColor = mikudColors().surface),
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(
                        text = context.getString(R.string.ui_dash_no_policy_matches),
                        color = mikudColors().muted,
                        fontSize = 14.sp,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
        }

        if (showTempInstallCard) {
            item(key = "temp_install_window") {
                TempInstallWindowCard(refreshKey = refreshKey, onChanged = { refreshKey++ })
            }
        }

        items(filteredSections, key = { it.title }) { section ->
            PolicyGroupCard(title = section.title) {
                section.items.forEach { switchItem ->
                    key(switchItem.key) {
                        PolicySwitchRow(
                            label = switchItem.label,
                            isChecked = switchItem.isChecked,
                            subtitle = switchItem.subtitle,
                            enabled = switchItem.enabled,
                            onCheckedChange = switchItem.onCheckedChange
                        )
                    }
                }
            }
        }

        // ─────────────────────────────────────────────────────────────────────
        // Group 5: PLAY STORE
        // Which Play Store mode this device uses (closed / kosher / work / lite).
        // The apps of each level are defined by the administrator.
        // ─────────────────────────────────────────────────────────────────────
        if (!onlyEnabledPolicies && (normalizedQuery.isBlank() ||
                normalizePolicySearch(context.getString(R.string.ui_ps_title)).contains(normalizedQuery))) {
            item {
                PlayStoreModeGroup(refreshKey = refreshKey, onChanged = { refreshKey++ })
            }
        }
    }

    if (pendingSuspendConfirm) {
        AlertDialog(
            onDismissRequest = { pendingSuspendConfirm = false },
            containerColor = mikudColors().bg,
            title = { Text(context.getString(R.string.ui_dash_suspend_nivut_2), color = mikudColors().ink, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    context.getString(R.string.ui_dash_all_restrictions_will_be_lifted) +
                        context.getString(R.string.ui_dash_while_the_suspension_lasts_the),
                    color = mikudColors().muted,
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !suspendBusy,
                    onClick = {
                        pendingSuspendConfirm = false
                        suspendBusy = true
                        policyScope.launch {
                            val ok = try {
                                withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                                    policyManager.setNivutSuspended(true)
                                }
                            } finally {
                                suspendBusy = false
                            }
                            Toast.makeText(
                                context,
                                if (ok) context.getString(R.string.ui_dash_nivut_suspended_the_device_has) else context.getString(R.string.ui_dash_could_not_suspend_nivut),
                                Toast.LENGTH_LONG
                            ).show()
                            suspendSwitchSyncKey++
                            refreshKey++
                        }
                    }
                ) {
                    Text(context.getString(R.string.ui_dash_yes_suspend), color = mikudColors().warn, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingSuspendConfirm = false }) {
                    Text(context.getString(R.string.ui_dash_cancel), color = mikudColors().muted)
                }
            }
        )
    }

    if (pendingKioskConfirm) {
        AlertDialog(
            onDismissRequest = { pendingKioskConfirm = false },
            containerColor = mikudColors().bg,
            title = { Text(context.getString(R.string.ui_dash_pin_the_device_to_the), color = mikudColors().ink, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    context.getString(R.string.ui_dash_android_will_allow_only_the) +
                        context.getString(R.string.ui_dash_important_if_the_phone_dialer),
                    color = mikudColors().muted,
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingKioskConfirm = false
                    val ok = policyManager.setKioskLockTaskEnabled(true)
                    if (!ok) {
                        Toast.makeText(context, context.getString(R.string.ui_dash_could_not_turn_on_kiosk), Toast.LENGTH_LONG).show()
                    }
                    refreshKey++
                }) {
                    Text(context.getString(R.string.ui_dash_yes_pin), color = mikudColors().warn, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingKioskConfirm = false }) {
                    Text(context.getString(R.string.ui_dash_cancel), color = mikudColors().muted)
                }
            }
        )
    }

    if (pendingIabEnforceConfirm) {
        AlertDialog(
            onDismissRequest = { pendingIabEnforceConfirm = false },
            containerColor = mikudColors().bg,
            title = { Text(context.getString(R.string.ui_dash_block_embedded_browsers), color = mikudColors().ink, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    context.getString(R.string.ui_dash_from_now_on_the_embedded) +
                        context.getString(R.string.ui_dash_if_you_have_been_testing),
                    color = mikudColors().muted,
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingIabEnforceConfirm = false
                    policyManager.setEmbeddedBrowserSimulation(false)
                    refreshKey++
                }) {
                    Text(context.getString(R.string.ui_dash_yes_block), color = mikudColors().warn, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingIabEnforceConfirm = false }) {
                    Text(context.getString(R.string.ui_dash_cancel), color = mikudColors().muted)
                }
            }
        )
    }
}

private data class PolicySwitchItem(
    val key: String,
    val label: String,
    val isChecked: Boolean,
    val subtitle: String? = null,
    val enabled: Boolean = true,
    val onCheckedChange: (Boolean) -> Boolean
)

private data class PolicySection(
    val title: String,
    val items: List<PolicySwitchItem>
)

private fun normalizePolicySearch(text: String): String {
    val nfd = Normalizer.normalize(text, Normalizer.Form.NFD)
    return nfd.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
        .lowercase(Locale.ROOT)
}

private fun isStealthModeEnabled(context: Context): Boolean {
    return try {
        val aliasComponent = ComponentName(context, "org.nivut.app.LauncherAlias")
        context.packageManager.getComponentEnabledSetting(aliasComponent) ==
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
    } catch (_: Exception) {
        false
    }
}

private fun setStealthModeEnabled(context: Context, enabled: Boolean): Boolean {
    return try {
        val aliasComponent = ComponentName(context, "org.nivut.app.LauncherAlias")
        val state = if (enabled) {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        }
        context.packageManager.setComponentEnabledSetting(
            aliasComponent,
            state,
            PackageManager.DONT_KILL_APP
        )
        true
    } catch (e: Exception) {
        e.printStackTrace()
        false
    }
}


@Composable
fun PolicyGroupCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = mikudColors().surface),
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp)
        ) {
            Text(
                text = title,
                color = mikudColors().acc,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(bottom = 12.dp)
            )
            content()
        }
    }
}

@Composable
fun PolicySwitchRow(
    label: String,
    isChecked: Boolean,
    subtitle: String? = null,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Boolean   // returns true if the DPM accepted the change
) {
    // Local state for instant visual feedback; reverted if the DPM rejects the change
    var checked by remember(isChecked) { mutableStateOf(isChecked) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp)
        ) {
            Text(
                text = label,
                color = if (enabled) mikudColors().ink else mikudColors().muted,
                fontSize = 14.sp
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    color = mikudColors().muted,
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
        }
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = { newValue ->
                checked = newValue          // optimistic move
                val accepted = onCheckedChange(newValue)
                if (!accepted) checked = !newValue  // revert on failure
            },
            colors = SwitchDefaults.colors(
                checkedThumbColor = mikudColors().onAcc,
                checkedTrackColor = mikudColors().acc,
                uncheckedThumbColor = mikudColors().muted,
                uncheckedTrackColor = mikudColors().bg,
                disabledCheckedThumbColor = mikudColors().onAcc.copy(alpha = 0.5f),
                disabledCheckedTrackColor = mikudColors().acc.copy(alpha = 0.4f),
                disabledUncheckedThumbColor = mikudColors().muted.copy(alpha = 0.4f),
                disabledUncheckedTrackColor = mikudColors().bg.copy(alpha = 0.5f)
            )
        )
    }
}

@Composable
private fun WatermarkChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) mikudColors().acc else mikudColors().surfaceSub)
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Text(
            text = label,
            color = if (selected) mikudColors().onAcc else mikudColors().muted,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppManagerTabContent(context: Context) {
    val appController = remember { AppController(context) }
    val policyManager = remember { PolicyManager(context) }
    var appsList by remember { mutableStateOf<List<AppInfoData>>(emptyList()) }
    var searchQuery by remember { mutableStateOf("") }
    // Starts as true: the first pass shows the spinner and not a momentary
    // "no apps" message before LaunchedEffect gets to request the list.
    var isLoading by remember { mutableStateOf(true) }
    var selectedFilter by remember { mutableStateOf("all") }
    var appToUninstall by remember { mutableStateOf<AppInfoData?>(null) }
    var blockPopularState by remember { mutableStateOf(policyManager.isBlockPopularRestrictedEnabled()) }
    val scope = rememberCoroutineScope()

    fun refreshApps() {
        isLoading = true
        scope.launch(Dispatchers.IO) {
            policyManager.healRestrictedEssentialApps()
            val list = appController.getUserApps()
            val popularEnabled = policyManager.isBlockPopularRestrictedEnabled()
            withContext(Dispatchers.Main) {
                appsList = list
                blockPopularState = popularEnabled
                isLoading = false
            }
        }
    }

    fun ensureVpnActiveAfterBlock() {
        try {
            val activity = context as? Activity
            when (policyManager.configureAndStartVpn(activity, 1024, lockAfterOnSuccess = true)) {
                org.nivut.app.mdm.PolicyManager.VpnConfigureOutcome.STARTED_DIRECTLY -> {
                    Toast.makeText(
                        context,
                        context.getString(R.string.ui_dash_vpn_is_on_and_settings),
                        Toast.LENGTH_LONG
                    ).show()
                }
                org.nivut.app.mdm.PolicyManager.VpnConfigureOutcome.CONSENT_LAUNCHED -> Unit
                org.nivut.app.mdm.PolicyManager.VpnConfigureOutcome.FAILED -> Unit
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    LaunchedEffect(Unit) {
        refreshApps()
    }

    DisposableEffect(context) {
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                refreshApps()
            }
        }
        val filter = android.content.IntentFilter("org.nivut.app.ACTION_APP_UNINSTALLED")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
        onDispose {
            context.unregisterReceiver(receiver)
        }
    }

    // Filter by text AND by category
    val filteredApps = remember(appsList, searchQuery, selectedFilter) {
        appsList.filter { app ->
            val matchesSearch = app.label.lowercase().contains(searchQuery.lowercase()) ||
                    app.packageName.lowercase().contains(searchQuery.lowercase())
            val matchesFilter = when (selectedFilter) {
                "all" -> true
                "blocked" -> app.isHidden || app.isSuspended || app.isWebViewBlocked ||
                    (app.isInternetBlocked && org.nivut.app.mdm.PerAppInternetBlockPolicy.isSupported(app.packageName))
                "user" -> app.appType == "Usuario"
                "system" -> app.appType == "Sistema"
                "preinstalled" -> app.appType == "Preinstalada"
                else -> true
            }
            matchesSearch && matchesFilter
        }
    }

    // Uninstall confirmation dialog
    if (appToUninstall != null) {
        AlertDialog(
            onDismissRequest = { appToUninstall = null },
            title = { Text(context.getString(R.string.ui_dash_uninstall_app)) },
            text = { Text(context.getString(R.string.ui_dash_uninstall_confirm, appToUninstall?.label ?: "", (appToUninstall?.packageName ?: "").ltr())) },
            confirmButton = {
                TextButton(
                    onClick = {
                        appToUninstall?.let { app ->
                            scope.launch(Dispatchers.IO) {
                                val success = appController.uninstallApp(app.packageName)
                                withContext(Dispatchers.Main) {
                                    if (success) {
                                        Toast.makeText(context, context.getString(R.string.ui_dash_starting_uninstall), Toast.LENGTH_SHORT).show()
                                    } else {
                                        Toast.makeText(context, context.getString(R.string.ui_dash_could_not_start_the_uninstall), Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                        }
                        appToUninstall = null
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = Color.Red)
                ) {
                    Text(context.getString(R.string.ui_dash_uninstall))
                }
            },
            dismissButton = {
                TextButton(onClick = { appToUninstall = null }) {
                    Text(context.getString(R.string.ui_dash_cancel))
                }
            }
        )
    }

    // ── TAB LAYOUT ──────────────────────────────────────────────────────────────
    //
    // Everything is a single LazyColumn: the header (popular-apps card, search box and
    // filters) is made of its first items and scrolls away, so the list can use the whole
    // screen. Keeping the header outside the LazyColumn left the list with no height on
    // small screens (about 320 x 427 dp) and no way to scroll to any app.
    // Do not move the header back outside the LazyColumn "to keep the search box fixed".
    //
    // Reloading after each switch does not replace the list with a full-screen spinner:
    // that removed it from composition and reset the scroll position. The big spinner is
    // only for the FIRST load; later reloads show a thin bar and the list stays in place.
    // "Small screen" is decided by the SCREEN SIZE, not by the space this tab gets:
    // otherwise opening the keyboard would shrink the height, switch compact mode on by
    // itself and change the list's shape while typing.
    val configuracion = LocalConfiguration.current
    val compacto = configuracion.screenWidthDp < 360 || configuracion.screenHeightDp < 600
    run {
        val margen = if (compacto) 8.dp else 16.dp
        var isUpdatingPopular by remember { mutableStateOf(false) }
        val normalApps = remember(filteredApps) { filteredApps.filter { !it.isCritical } }
        val criticalApps = remember(filteredApps) { filteredApps.filter { it.isCritical } }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = margen, vertical = margen),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Master switch: block popular non-kosher apps
            item(key = "cab_populares") {
                Card(
                    colors = CardDefaults.cardColors(containerColor = mikudColors().surface),
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(if (compacto) 10.dp else 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(
                                text = context.getString(R.string.ui_dash_block_popular_non_kosher_apps),
                                color = mikudColors().ink,
                                fontWeight = FontWeight.Bold,
                                fontSize = if (compacto) 13.sp else 14.sp
                            )
                            Text(
                                text = if (compacto)
                                    context.getString(R.string.ui_dash_hides_browsers_stores_social_apps)
                                else
                                    context.getString(R.string.ui_dash_instantly_hides_browsers_non_kosher),
                                color = mikudColors().muted,
                                fontSize = 11.sp
                            )
                        }
                        if (isUpdatingPopular) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(24.dp),
                                color = mikudColors().acc,
                                strokeWidth = 2.dp
                            )
                        } else {
                            Switch(
                                checked = blockPopularState,
                                onCheckedChange = { checked ->
                                    isUpdatingPopular = true
                                    scope.launch(Dispatchers.IO) {
                                        val ok = policyManager.setBlockPopularRestricted(checked)
                                        withContext(Dispatchers.Main) {
                                            isUpdatingPopular = false
                                            if (ok) {
                                                blockPopularState = checked
                                                refreshApps()
                                                val msg = if (checked) context.getString(R.string.ui_dash_popular_non_kosher_apps_blocked) else context.getString(R.string.ui_dash_popular_non_kosher_apps_unblocked)
                                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                            } else {
                                                Toast.makeText(context, context.getString(R.string.ui_dash_error_updating_the_policy), Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    }
                                },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = mikudColors().onAcc,
                                    checkedTrackColor = mikudColors().acc
                                )
                            )
                        }
                    }
                }
            }

            // Search box
            item(key = "cab_buscador") {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text(context.getString(R.string.ui_dash_search_app), color = mikudColors().muted) },
                    leadingIcon = { Icon(Icons.Default.Search, context.getString(R.string.ui_dash_search), tint = mikudColors().muted) },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = mikudColors().acc,
                        unfocusedBorderColor = mikudColors().surface,
                        focusedContainerColor = mikudColors().surface.copy(alpha = 0.3f),
                        unfocusedContainerColor = mikudColors().surface.copy(alpha = 0.3f),
                        focusedTextColor = mikudColors().ink,
                        unfocusedTextColor = mikudColors().ink
                    ),
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                )
            }

            // Filter chip row (horizontally scrollable)
            item(key = "cab_filtros") {
                val blockedCount = remember(appsList) {
                    appsList.count {
                        it.isHidden || it.isSuspended || it.isWebViewBlocked ||
                            (it.isInternetBlocked && org.nivut.app.mdm.PerAppInternetBlockPolicy.isSupported(it.packageName))
                    }
                }
                val filterOptions = remember(blockedCount) {
                    listOf(
                        "all" to context.getString(R.string.ui_dash_filter_all),
                        "blocked" to context.getString(R.string.ui_dash_filter_blocked, blockedCount),
                        "user" to context.getString(R.string.ui_dash_filter_user),
                        "system" to context.getString(R.string.ui_dash_filter_system),
                        "preinstalled" to context.getString(R.string.ui_dash_filter_preinstalled)
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    filterOptions.forEach { (filterKey, filterLabel) ->
                        val isSelected = selectedFilter == filterKey
                        FilterChip(
                            selected = isSelected,
                            onClick = { selectedFilter = filterKey },
                            label = { Text(filterLabel, fontSize = 12.sp) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = mikudColors().acc,
                                selectedLabelColor = mikudColors().onAcc,
                                containerColor = mikudColors().surface.copy(alpha = 0.5f),
                                labelColor = mikudColors().ink
                            )
                        )
                    }
                }
            }

            if (isLoading && appsList.isEmpty()) {
                // First load: nothing to show yet.
                item(key = "cargando") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(160.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(color = mikudColors().acc)
                    }
                }
            } else {
                if (isLoading) {
                    // Reloading after a change: the list stays where it is.
                    item(key = "recargando") {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth(),
                            color = mikudColors().acc
                        )
                    }
                }

                if (filteredApps.isEmpty()) {
                    item(key = "vacia") {
                        Text(
                            text = if (searchQuery.isNotBlank() || selectedFilter != "all")
                                context.getString(R.string.ui_dash_no_apps_match_the_search)
                            else
                                context.getString(R.string.ui_dash_no_apps_found),
                            color = mikudColors().muted,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(vertical = 16.dp)
                        )
                    }
                }

                // Manageable apps section
                if (normalApps.isNotEmpty()) {
                    item(key = "sec_administrables") {
                        Text(
                            text = context.getString(R.string.ui_dash_manageable_apps, normalApps.size),
                            color = mikudColors().acc,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                    items(normalApps, key = { it.packageName }) { app ->
                        AppRowItem(
                            app = app,
                            compacto = compacto,
                            onHideChange = { hide, onComplete ->
                                scope.launch(Dispatchers.IO) {
                                    val success = appController.hideApp(app.packageName, hide)
                                    withContext(Dispatchers.Main) {
                                        onComplete(success)
                                        if (success) {
                                            refreshApps()
                                        } else {
                                            Toast.makeText(context, context.getString(R.string.ui_dash_could_not_hide_the_app), Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                }
                            },
                            onSuspendChange = { suspend, onComplete ->
                                scope.launch(Dispatchers.IO) {
                                    val success = appController.suspendApp(app.packageName, suspend)
                                    withContext(Dispatchers.Main) {
                                        onComplete(success)
                                        if (success) {
                                            refreshApps()
                                        } else {
                                            Toast.makeText(context, context.getString(R.string.ui_dash_could_not_suspend_the_app), Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                }
                            },
                            onWebViewChange = { block, onComplete ->
                                scope.launch(Dispatchers.IO) {
                                    val pkg = app.packageName
                                    val prefs = PrefsHelper.getMdmPrefs(context)
                                    if (block) {
                                        prefs.edit().remove(PolicyManager.KEY_WEBVIEW_MANUAL_UNBLOCK_PREFIX + pkg).apply()
                                        if (org.nivut.app.mdm.WebViewBlockManager.getAppMode(context, pkg) ==
                                            EmbeddedBrowserDetector.APP_MODE_ALLOW
                                        ) {
                                            org.nivut.app.mdm.WebViewBlockManager.setAppMode(
                                                context, pkg, EmbeddedBrowserDetector.APP_MODE_INHERIT
                                            )
                                        }
                                    } else if (pkg in org.nivut.app.mdm.WebViewBlockManager.DEFAULT_PROFILE_BLOCKED_PACKAGES) {
                                        prefs.edit().putBoolean(PolicyManager.KEY_WEBVIEW_MANUAL_UNBLOCK_PREFIX + pkg, true).apply()
                                    }
                                    val success = org.nivut.app.mdm.WebViewBlockManager.setBlocked(context, pkg, block)
                                    if (success && block) {
                                        org.nivut.app.mdm.PlayStoreManager.releaseWebViewOwnership(context, setOf(pkg))
                                        org.nivut.app.mdm.WhitelistManager.releaseNowebOwnership(context, setOf(pkg))
                                    } else if (success &&
                                        policyManager.getEmbeddedBrowserMode() == EmbeddedBrowserDetector.MODE_STRICT &&
                                        org.nivut.app.mdm.WebViewBlockManager.getAppMode(context, pkg) ==
                                        EmbeddedBrowserDetector.APP_MODE_INHERIT
                                    ) {
                                        org.nivut.app.mdm.WebViewBlockManager.setAppMode(
                                            context, pkg, EmbeddedBrowserDetector.APP_MODE_STANDARD
                                        )
                                    }
                                    withContext(Dispatchers.Main) {
                                        onComplete(success)
                                        if (success && block) {
                                            ensureVpnActiveAfterBlock()
                                        }
                                        refreshApps()
                                    }
                                }
                            },
                            onInternetChange = { block ->
                                scope.launch(Dispatchers.IO) {
                                    val success = policyManager.setPerAppInternetBlocked(app.packageName, block)
                                    withContext(Dispatchers.Main) {
                                        if (success && block) {
                                            ensureVpnActiveAfterBlock()
                                        }
                                        refreshApps()
                                    }
                                }
                            },
                            onWebViewModeChange = { mode, onComplete ->
                                scope.launch(Dispatchers.IO) {
                                    val success = policyManager.setAppWebViewMode(app.packageName, mode)
                                    withContext(Dispatchers.Main) {
                                        onComplete(success)
                                        if (success) {
                                            refreshApps()
                                        }
                                    }
                                }
                            },
                            onUninstallClick = {
                                appToUninstall = app
                            }
                        )
                    }
                }

                // Critical apps section
                if (criticalApps.isNotEmpty()) {
                    item(key = "sec_criticas") {
                        Text(
                            text = context.getString(R.string.ui_dash_critical_system_tools_cannot_be),
                            color = mikudColors().muted,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp,
                            modifier = Modifier.padding(top = 12.dp)
                        )
                    }
                    items(criticalApps, key = { it.packageName }) { app ->
                        AppRowItem(
                            app = app,
                            compacto = compacto,
                            onHideChange = { _, onComplete -> onComplete(false) },
                            onSuspendChange = { _, onComplete -> onComplete(false) },
                            onWebViewChange = { _, onComplete -> onComplete(false) },
                            onInternetChange = { _ -> },
                            onWebViewModeChange = { _, onComplete -> onComplete(false) },
                            onUninstallClick = {}
                        )
                    }
                }
            }
        }
    }
}

/**
 * One app row of the Apps tab.
 *
 * `compacto`: on small screens the row with three switches and their text did not fit in
 * ~300 dp of width (the last one was squashed or cut off) and the 48 dp icon took half the
 * row. In compact mode the icon shrinks to 36 dp, the name and package go on one line with
 * "…", and the three switches become horizontally scrollable chips: they are never cut off
 * and the state still reads the same (yellow with ✓ = on). On normal screens it looks as before.
 */
@Composable
fun AppRowItem(
    app: AppInfoData,
    compacto: Boolean = false,
    onHideChange: (Boolean, (Boolean) -> Unit) -> Unit,
    onSuspendChange: (Boolean, (Boolean) -> Unit) -> Unit,
    onWebViewChange: (Boolean, (Boolean) -> Unit) -> Unit,
    onInternetChange: (Boolean) -> Unit,
    onWebViewModeChange: (String, (Boolean) -> Unit) -> Unit = { _, onComplete -> onComplete(false) },
    onUninstallClick: () -> Unit
) {
    var hideState by remember { mutableStateOf(app.isHidden) }
    var suspendState by remember { mutableStateOf(app.isSuspended) }
    var webviewState by remember { mutableStateOf(app.isWebViewBlocked) }
    var perAppNetState by remember { mutableStateOf(app.isInternetBlocked) }
    var webViewModeState by remember { mutableStateOf(app.webViewMode) }
    var expanded by remember { mutableStateOf(false) }
    val supportsInternetBlock = org.nivut.app.mdm.PerAppInternetBlockPolicy.isSupported(app.packageName)
    val context = LocalContext.current

    LaunchedEffect(app) {
        hideState = app.isHidden
        suspendState = app.isSuspended
        webviewState = app.isWebViewBlocked
        perAppNetState = app.isInternetBlocked
        webViewModeState = app.webViewMode
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = mikudColors().surface),
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp)
    ) {
        val iconoDp = if (compacto) 36.dp else 48.dp
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(if (compacto) 8.dp else 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // App icon (already a Bitmap preloaded in the background)
            if (app.icon != null) {
                Image(
                    bitmap = app.icon.asImageBitmap(),
                    contentDescription = app.label,
                    modifier = Modifier
                        .size(iconoDp)
                        .clip(RoundedCornerShape(8.dp))
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(iconoDp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(mikudColors().muted.copy(alpha = 0.3f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Info,
                        contentDescription = app.label,
                        tint = mikudColors().ink
                    )
                }
            }

            Spacer(modifier = Modifier.width(if (compacto) 8.dp else 12.dp))

            // Info
            Column(
                modifier = Modifier.weight(1f)
            ) {
                Text(
                    text = app.label,
                    color = mikudColors().ink,
                    fontWeight = FontWeight.Bold,
                    fontSize = if (compacto) 14.sp else 15.sp,
                    maxLines = if (compacto) 1 else 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = app.packageName,
                    color = mikudColors().muted,
                    fontSize = if (compacto) 11.sp else 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!app.isCritical && webViewModeState != EmbeddedBrowserDetector.APP_MODE_INHERIT) {
                    val badgeLabel = when (webViewModeState) {
                        EmbeddedBrowserDetector.APP_MODE_ALLOW -> context.getString(R.string.ui_dash_iab_allow)
                        EmbeddedBrowserDetector.APP_MODE_STANDARD -> context.getString(R.string.ui_dash_iab_standard)
                        EmbeddedBrowserDetector.APP_MODE_STRICT -> context.getString(R.string.ui_dash_iab_strict)
                        else -> ""
                    }
                    if (badgeLabel.isNotEmpty()) {
                        Text(
                            text = badgeLabel,
                            color = mikudColors().acc,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            // Uninstall button and advanced settings (per-app WebView/IAB + domain blocking)
            if (!app.isCritical) {
                IconButton(onClick = { expanded = !expanded }) {
                    Icon(
                        imageVector = Icons.Default.Settings,
                        contentDescription = context.getString(R.string.ui_dash_advanced_settings),
                        tint = if (perAppNetState || webViewModeState != EmbeddedBrowserDetector.APP_MODE_INHERIT) {
                            mikudColors().acc
                        } else {
                            mikudColors().ink
                        }
                    )
                }

                IconButton(onClick = onUninstallClick) {
                    Icon(
                        imageVector = Icons.Default.Delete,
                        contentDescription = context.getString(R.string.ui_dash_uninstall),
                        tint = Color.Red.copy(alpha = 0.8f)
                    )
                }
            }
        }
        
        if (!app.isCritical) {
            HorizontalDivider(color = mikudColors().line, thickness = 1.dp)

            if (compacto) {
                // Small screen: horizontally scrollable chips (see the KDoc above).
                // Same contract as the Switches below: if the change fails, it goes back
                // to the previous value.
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    InterruptorCompacto(context.getString(R.string.ui_dash_hide), hideState) { nuevo ->
                        onHideChange(nuevo) { ok -> hideState = if (ok) nuevo else !nuevo }
                    }
                    InterruptorCompacto(context.getString(R.string.ui_dash_suspend), suspendState) { nuevo ->
                        onSuspendChange(nuevo) { ok -> suspendState = if (ok) nuevo else !nuevo }
                    }
                    InterruptorCompacto("WebView", webviewState) { nuevo ->
                        onWebViewChange(nuevo) { ok -> webviewState = if (ok) nuevo else !nuevo }
                    }
                }
            } else Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                // Hide
                Row(
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(context.getString(R.string.ui_dash_hide), color = mikudColors().ink, fontSize = 11.sp)
                    Spacer(modifier = Modifier.width(2.dp))
                    Switch(
                        checked = hideState,
                        onCheckedChange = { newValue ->
                            onHideChange(newValue) { success ->
                                if (success) {
                                    hideState = newValue
                                } else {
                                    hideState = !newValue
                                }
                            }
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = mikudColors().onAcc,
                            checkedTrackColor = mikudColors().acc
                        ),
                        modifier = Modifier.scale(0.7f)
                    )
                }

                // Suspend
                Row(
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(context.getString(R.string.ui_dash_suspend), color = mikudColors().ink, fontSize = 11.sp)
                    Spacer(modifier = Modifier.width(2.dp))
                    Switch(
                        checked = suspendState,
                        onCheckedChange = { newValue ->
                            onSuspendChange(newValue) { success ->
                                if (success) {
                                    suspendState = newValue
                                } else {
                                    suspendState = !newValue
                                }
                            }
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = mikudColors().onAcc,
                            checkedTrackColor = mikudColors().acc
                        ),
                        modifier = Modifier.scale(0.7f)
                    )
                }

                // Block WebView
                Row(
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("WebView", color = mikudColors().ink, fontSize = 11.sp)
                    Spacer(modifier = Modifier.width(2.dp))
                    Switch(
                        checked = webviewState,
                        onCheckedChange = { newValue ->
                            onWebViewChange(newValue) { success ->
                                if (success) {
                                    webviewState = newValue
                                } else {
                                    webviewState = !newValue
                                }
                            }
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = mikudColors().onAcc,
                            checkedTrackColor = mikudColors().acc
                        ),
                        modifier = Modifier.scale(0.7f)
                    )
                }
            }

            if (expanded && !app.isCritical) {
                HorizontalDivider(color = mikudColors().line, thickness = 1.dp)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(context.getString(R.string.ui_dash_webview_iab_mode_this_app), color = mikudColors().ink, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    Text(
                        context.getString(R.string.ui_dash_controls_embedded_browsers_in_this),
                        color = mikudColors().muted,
                        fontSize = 11.sp
                    )
                    if (webviewState) {
                        Text(
                            context.getString(R.string.ui_dash_hard_dns_webview_block_is),
                            color = mikudColors().acc,
                            fontSize = 11.sp
                        )
                    }
                    val modeOptions = listOf(
                        EmbeddedBrowserDetector.APP_MODE_INHERIT to context.getString(R.string.ui_dash_per_profile),
                        EmbeddedBrowserDetector.APP_MODE_ALLOW to context.getString(R.string.ui_dash_allow),
                        EmbeddedBrowserDetector.APP_MODE_STANDARD to context.getString(R.string.ui_dash_standard),
                        EmbeddedBrowserDetector.APP_MODE_STRICT to context.getString(R.string.ui_dash_strict)
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        modeOptions.forEach { (modeKey, label) ->
                            val selected = webViewModeState == modeKey
                            FilterChip(
                                selected = selected,
                                onClick = {
                                    if (!selected) {
                                        val previous = webViewModeState
                                        webViewModeState = modeKey
                                        onWebViewModeChange(modeKey) { ok ->
                                            if (ok) {
                                                Toast.makeText(
                                                    context,
                                                    context.getString(R.string.ui_dash_webview_set, app.label, label),
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                            } else {
                                                webViewModeState = previous
                                                Toast.makeText(
                                                    context,
                                                    context.getString(R.string.ui_dash_could_not_change_the_webview),
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                            }
                                        }
                                    }
                                },
                                label = { Text((if (selected) "✓ " else "") + label, fontSize = 11.sp) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = mikudColors().acc,
                                    selectedLabelColor = mikudColors().onAcc,
                                    containerColor = mikudColors().bg,
                                    labelColor = mikudColors().ink
                                )
                            )
                        }
                    }

                    if (supportsInternetBlock) {
                        HorizontalDivider(color = mikudColors().line, thickness = 1.dp)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(context.getString(R.string.ui_dash_internet_block_by_domain), color = mikudColors().ink, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                Text(context.getString(R.string.ui_dash_blocks_this_app_s_domains), color = mikudColors().muted, fontSize = 11.sp)
                            }
                            Switch(
                                checked = perAppNetState,
                                onCheckedChange = { enabled ->
                                    perAppNetState = enabled
                                    onInternetChange(enabled)
                                    Toast.makeText(context, context.getString(if (enabled) R.string.ui_dash_net_blocked_in else R.string.ui_dash_net_allowed_in, app.label), Toast.LENGTH_SHORT).show()
                                },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = mikudColors().onAcc,
                                    checkedTrackColor = mikudColors().acc
                                )
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * One app switch in compact mode: a chip that takes only as much room as its text,
 * instead of text + Switch. Yellow with ✓ = on.
 */
@Composable
private fun InterruptorCompacto(etiqueta: String, activo: Boolean, alCambiar: (Boolean) -> Unit) {
    FilterChip(
        selected = activo,
        onClick = { alCambiar(!activo) },
        label = { Text((if (activo) "✓ " else "") + etiqueta, fontSize = 12.sp) },
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = mikudColors().acc,
            selectedLabelColor = mikudColors().onAcc,
            containerColor = mikudColors().bg,
            labelColor = mikudColors().ink
        )
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TempInstallWindowCard(refreshKey: Int, onChanged: () -> Unit) {
    val context = LocalContext.current
    var status by remember(refreshKey) {
        mutableStateOf(org.nivut.app.mdm.TempInstallWindowManager.statusForSync(context))
    }
    var remainingMs by remember(status.active, status.deadlineWall, refreshKey) {
        mutableLongStateOf(status.remainingMs)
    }
    var amountText by remember { mutableStateOf("30") }
    var unitMultiplierMs by remember { mutableLongStateOf(60_000L) } // 60_000 = Min, 3_600_000 = H, 86_400_000 = D

    val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    LaunchedEffect(status.active, status.deadlineWall, refreshKey, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (status.active) {
                val rem = org.nivut.app.mdm.TempInstallWindowManager.remainingMs(context)
                remainingMs = rem
                if (rem <= 0L) {
                    org.nivut.app.mdm.TempInstallWindowManager.checkAndExpire(context)
                    status = org.nivut.app.mdm.TempInstallWindowManager.statusForSync(context)
                    onChanged()
                    break
                }
                kotlinx.coroutines.delay(1_000L)
            }
        }
    }

    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (status.active) mikudColors().okSoft else mikudColors().surface
        ),
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = if (status.active) context.getString(R.string.ui_dash_temporary_installation_on) else context.getString(R.string.ui_dash_allow_installing_apps_temporary),
                    color = if (status.active) mikudColors().ok else mikudColors().acc,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
            }
            Text(
                text = context.getString(R.string.ui_dash_unlocks_play_store_and_lifts),
                color = mikudColors().muted,
                fontSize = 12.sp
            )

            if (status.active) {
                val formattedDeadline = remember(status.deadlineWall) {
                    java.text.SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())
                        .format(java.util.Date(status.deadlineWall))
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(mikudColors().ok.copy(alpha = 0.18f))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = context.getString(R.string.ui_dash_remaining, org.nivut.app.mdm.TempInstallWindowClock.formatRemaining(remainingMs)),
                        color = mikudColors().ok,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp
                    )
                    Text(
                        text = context.getString(R.string.ui_dash_relock_at, formattedDeadline),
                        color = mikudColors().muted,
                        fontSize = 12.sp
                    )
                }
                Button(
                    onClick = {
                        org.nivut.app.mdm.TempInstallWindowManager.stop(context, "cancelled from the phone")
                        Toast.makeText(context, context.getString(R.string.ui_dash_temporary_installation_closed_restrictions_restored), Toast.LENGTH_SHORT).show()
                        onChanged()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = mikudColors().danger, contentColor = mikudColors().onAcc),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(context.getString(R.string.ui_dash_block_now), fontWeight = FontWeight.Bold)
                }
            } else if (status.lastCloseReason.isNotBlank()) {
                Text(
                    text = context.getString(R.string.ui_dash_last_close, status.lastCloseReason),
                    color = mikudColors().muted,
                    fontSize = 11.sp
                )
            }

            // Quick presets
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                val presets = listOf(
                    Triple(context.getString(R.string.ui_dash_preset_min, 15), "15", 60_000L),
                    Triple(context.getString(R.string.ui_dash_preset_min, 30), "30", 60_000L),
                    Triple(context.getString(R.string.ui_dash_preset_hour, 1), "1", 3_600_000L),
                    Triple(context.getString(R.string.ui_dash_preset_hour, 2), "2", 3_600_000L),
                    Triple(context.getString(R.string.ui_dash_preset_hour, 24), "24", 3_600_000L)
                )
                presets.forEach { (label, amt, mult) ->
                    val selected = amountText == amt && unitMultiplierMs == mult
                    FilterChip(
                        selected = selected,
                        onClick = {
                            amountText = amt
                            unitMultiplierMs = mult
                        },
                        label = { Text(label, fontSize = 11.sp) },
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = mikudColors().bg,
                            labelColor = mikudColors().muted,
                            selectedContainerColor = mikudColors().acc,
                            selectedLabelColor = mikudColors().onAcc
                        )
                    )
                }
            }

            // Amount + unit
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = amountText,
                    onValueChange = { raw ->
                        val digits = raw.filter { it.isDigit() }
                        if (digits.length <= 5) amountText = digits
                    },
                    label = { Text(context.getString(R.string.ui_dash_time), fontSize = 11.sp) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = mikudColors().acc,
                        unfocusedBorderColor = mikudColors().line,
                        focusedTextColor = mikudColors().ink,
                        unfocusedTextColor = mikudColors().ink
                    ),
                    modifier = Modifier.weight(1f)
                )
                listOf(
                    context.getString(R.string.ui_dash_min) to 60_000L,
                    context.getString(R.string.ui_dash_hrs) to 3_600_000L,
                    context.getString(R.string.ui_dash_days) to 86_400_000L
                ).forEach { (uLabel, mult) ->
                    FilterChip(
                        selected = unitMultiplierMs == mult,
                        onClick = { unitMultiplierMs = mult },
                        label = { Text(uLabel, fontSize = 11.sp) },
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = mikudColors().bg,
                            labelColor = mikudColors().muted,
                            selectedContainerColor = mikudColors().acc,
                            selectedLabelColor = mikudColors().onAcc
                        )
                    )
                }
            }

            Button(
                onClick = {
                    val amount = amountText.toLongOrNull() ?: 0L
                    val durationMs = amount * unitMultiplierMs
                    if (!org.nivut.app.mdm.TempInstallWindowClock.validateDuration(durationMs)) {
                        Toast.makeText(
                            context,
                            context.getString(R.string.ui_dash_choose_a_duration_between_1),
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        val ok = org.nivut.app.mdm.TempInstallWindowManager.start(context, durationMs, "phone")
                        if (ok) {
                            Toast.makeText(
                                context,
                                context.getString(R.string.ui_dash_temp_enabled_for, org.nivut.app.mdm.TempInstallWindowClock.formatRemaining(durationMs)),
                                Toast.LENGTH_LONG
                            ).show()
                            onChanged()
                        } else {
                            Toast.makeText(
                                context,
                                context.getString(R.string.ui_dash_could_not_enable_it_is),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = mikudColors().acc, contentColor = mikudColors().onAcc),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    if (status.active) context.getString(R.string.ui_dash_restart_with_this_time) else context.getString(R.string.ui_dash_allow_installing_apps),
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

// MasterProfilesCard (profiles 1/2, grace period, internet list, APK PIN) lives in
// ProfilesCard.kt.

@Composable
fun PresetsTabContent(context: Context) {
    val policyManager = remember { PolicyManager(context) }
    val scope = rememberCoroutineScope()
    var presetNameInput by remember { mutableStateOf("") }
    var refreshKey by remember { mutableIntStateOf(0) }
    val presetsMap = remember(refreshKey) { policyManager.getLocalPresets() }

    var pendingExportJson by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingExportName by rememberSaveable { mutableStateOf("") }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri: Uri? ->
        uri?.let { targetUri ->
            val jsonToWrite = pendingExportJson
            val exportName = pendingExportName
            if (!jsonToWrite.isNullOrEmpty()) {
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            context.contentResolver.openOutputStream(targetUri)?.use { outputStream ->
                                outputStream.bufferedWriter().use { writer ->
                                    writer.write(jsonToWrite)
                                }
                            }
                        }
                        Toast.makeText(context, context.getString(R.string.ui_dash_profile_exported, exportName), Toast.LENGTH_LONG).show()
                    } catch (e: Exception) {
                        Toast.makeText(context, context.getString(R.string.ui_dash_profile_export_error, e.message ?: ""), Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        uri?.let {
            scope.launch {
                try {
                    val jsonString = withContext(Dispatchers.IO) {
                        val inputStream = context.contentResolver.openInputStream(it)
                        inputStream?.bufferedReader()?.use { reader -> reader.readText() } ?: ""
                    }
                    if (jsonString.isNotEmpty()) {
                        val success = withContext(Dispatchers.IO) {
                            policyManager.importPolicyPresetJson(jsonString)
                        }
                        if (success) {
                            val importedName = try {
                                val obj = org.json.JSONObject(jsonString)
                                obj.optString("presetName", context.getString(R.string.ui_dash_imported_profile))
                            } catch (e: Exception) {
                                context.getString(R.string.ui_dash_imported_profile)
                            }
                            withContext(Dispatchers.IO) {
                                policyManager.saveLocalPreset(importedName, jsonString)
                            }
                            Toast.makeText(context, context.getString(R.string.ui_dash_backup_nivut_imported_saved_and), Toast.LENGTH_LONG).show()
                            refreshKey++
                        } else {
                            Toast.makeText(context, context.getString(R.string.ui_dash_error_applying_the_backup), Toast.LENGTH_LONG).show()
                        }
                    }
                } catch (e: SecurityException) {
                    Toast.makeText(context, context.getString(R.string.ui_dash_alert, e.message ?: ""), Toast.LENGTH_LONG).show()
                } catch (e: Exception) {
                    Toast.makeText(context, context.getString(R.string.ui_dash_file_read_error, e.message ?: ""), Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Goes ABOVE "save preset" on purpose: the frequent case on this screen
        // is enrolling a new device, not loading a backup.
        item {
            MasterProfilesCard(
                policyManager = policyManager,
                onApplied = { refreshKey++ }
            )
        }
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = mikudColors().surface),
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(context.getString(R.string.ui_dash_save_current_settings_preset), color = mikudColors().acc, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Text(
                        context.getString(R.string.ui_dash_saves_all_active_policies_and),
                        color = mikudColors().muted,
                        fontSize = 12.sp
                    )
                    OutlinedTextField(
                        value = presetNameInput,
                        onValueChange = { presetNameInput = it },
                        placeholder = { Text(context.getString(R.string.ui_dash_e_g_strong_block_a), color = mikudColors().muted) },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = mikudColors().acc,
                            unfocusedBorderColor = mikudColors().line,
                            focusedTextColor = mikudColors().ink,
                            unfocusedTextColor = mikudColors().ink
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                if (presetNameInput.isBlank()) {
                                    Toast.makeText(context, context.getString(R.string.ui_dash_enter_a_name_for_the), Toast.LENGTH_SHORT).show()
                                    return@Button
                                }
                                val nameToSave = presetNameInput.trim()
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                        val jsonStr = policyManager.exportPolicyPresetJson(nameToSave)
                                        policyManager.saveLocalPreset(nameToSave, jsonStr)
                                    }
                                    presetNameInput = ""
                                    refreshKey++
                                    Toast.makeText(context, context.getString(R.string.ui_dash_profile_saved_successfully), Toast.LENGTH_SHORT).show()
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = mikudColors().acc, contentColor = mikudColors().onAcc)
                        ) {
                            Text(context.getString(R.string.ui_dash_save_on_device), fontWeight = FontWeight.Bold)
                        }
                        Button(
                            onClick = {
                                val name = if (presetNameInput.isNotBlank()) presetNameInput.trim() else "Nivut_profile"
                                scope.launch {
                                    val jsonStr = withContext(Dispatchers.IO) {
                                        policyManager.exportPolicyPresetJson(name)
                                    }
                                    pendingExportJson = jsonStr
                                    pendingExportName = name
                                    try {
                                        DashboardActivity.isLaunchingInternalFlow = true
                                        exportLauncher.launch("${name.replace("\\s+".toRegex(), "_")}.nivut")
                                    } catch (e: Exception) {
                                        DashboardActivity.isLaunchingInternalFlow = false
                                        Toast.makeText(context, context.getString(R.string.ui_dash_picker_error, e.message ?: ""), Toast.LENGTH_SHORT).show()
                                    }
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = mikudColors().surfaceSub, contentColor = mikudColors().ink)
                        ) {
                            Text(context.getString(R.string.ui_dash_export_to_file), fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = mikudColors().surface),
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(context.getString(R.string.ui_dash_import_backup_nivut), color = mikudColors().acc, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Text(
                        context.getString(R.string.ui_dash_select_a_nivut_backup_file),
                        color = mikudColors().muted,
                        fontSize = 12.sp
                    )
                    Button(
                        onClick = {
                            try {
                                DashboardActivity.isLaunchingInternalFlow = true
                                importLauncher.launch("*/*")
                            } catch (e: Exception) {
                                DashboardActivity.isLaunchingInternalFlow = false
                                Toast.makeText(context, context.getString(R.string.ui_error_fmt, e.message ?: ""), Toast.LENGTH_SHORT).show()
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = mikudColors().acc, contentColor = mikudColors().onAcc),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(context.getString(R.string.ui_dash_load_nivut_file), fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        item {
            Text(context.getString(R.string.ui_dash_profiles_saved_on_the_device), color = mikudColors().acc, fontWeight = FontWeight.Bold, fontSize = 16.sp)
        }

        if (presetsMap.isEmpty()) {
            item {
                Text(context.getString(R.string.ui_dash_no_saved_profiles_yet), color = mikudColors().muted, fontSize = 13.sp)
            }
        } else {
            items(presetsMap.keys.toList()) { name ->
                val jsonStr = presetsMap[name] ?: ""
                Card(
                    colors = CardDefaults.cardColors(containerColor = mikudColors().surface),
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp).fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(name, color = mikudColors().ink, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Button(
                                onClick = {
                                    scope.launch {
                                        try {
                                            val success = withContext(Dispatchers.IO) {
                                                policyManager.importPolicyPresetJson(jsonStr)
                                            }
                                            if (success) {
                                                Toast.makeText(context, context.getString(R.string.ui_dash_profile_applied, name), Toast.LENGTH_SHORT).show()
                                            } else {
                                                Toast.makeText(context, context.getString(R.string.ui_dash_profile_apply_error, name), Toast.LENGTH_LONG).show()
                                            }
                                        } catch (e: SecurityException) {
                                            Toast.makeText(context, context.getString(R.string.ui_dash_alert, e.message ?: ""), Toast.LENGTH_LONG).show()
                                        }
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = mikudColors().ok),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Text(context.getString(R.string.ui_dash_apply), fontSize = 10.sp)
                            }
                            Button(
                                onClick = {
                                    pendingExportJson = jsonStr
                                    pendingExportName = name
                                    try {
                                        DashboardActivity.isLaunchingInternalFlow = true
                                        exportLauncher.launch("${name.replace("\\s+".toRegex(), "_")}.nivut")
                                    } catch (e: Exception) {
                                        DashboardActivity.isLaunchingInternalFlow = false
                                        Toast.makeText(context, context.getString(R.string.ui_dash_export_error, e.message ?: ""), Toast.LENGTH_SHORT).show()
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = mikudColors().surfaceSub),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Text(context.getString(R.string.ui_dash_export), fontSize = 10.sp)
                            }
                            Button(
                                onClick = {
                                    policyManager.deleteLocalPreset(name)
                                    refreshKey++
                                    Toast.makeText(context, context.getString(R.string.ui_dash_profile_deleted), Toast.LENGTH_SHORT).show()
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Color.Red),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Text(context.getString(R.string.ui_dash_delete), fontSize = 10.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun StatusLabelRow(label: String, value: String) {
    Column(modifier = Modifier.padding(vertical = 4.dp)) {
        Text(label, color = mikudColors().muted, fontSize = 12.sp)
        Text(value, color = mikudColors().ink, fontSize = 14.sp, fontWeight = FontWeight.Bold)
        Spacer(modifier = Modifier.height(4.dp))
    }
}

@Composable
fun ServicesTabContent(
    context: Context,
    vpnRefreshTick: Int = 0,
    onBumpVpnRefresh: () -> Unit = {},
    onTriggerPermissionsReauth: () -> Unit,
    onTriggerUninstallReauth: () -> Unit
) {
    val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
    val isDeviceOwner = dpm.isDeviceOwnerApp(context.packageName)
    val policyManager = remember { org.nivut.app.mdm.PolicyManager(context) }

    val aliasComponent = ComponentName(context, "org.nivut.app.LauncherAlias")
    val isStealthActive = context.packageManager.getComponentEnabledSetting(aliasComponent) ==
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED

    // The Watchdog status used to be a hard-coded "ACTIVE" string with nothing checked: if
    // the service died (e.g. an aggressive OEM battery killer) the panel kept saying "ACTIVE",
    // a false sense of security on exactly the mechanism that re-applies the restrictions.
    // Now the real service state is queried (no remember, like the Accessibility and VPN
    // checks below: re-evaluated on every recomposition).
    val isWatchdogRunning = try {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        @Suppress("DEPRECATION")
        am.getRunningServices(Int.MAX_VALUE).any {
            it.service.className == org.nivut.app.service.WatchdogForegroundService::class.java.name
        }
    } catch (e: Exception) {
        false
    }

    val navyMedium = mikudColors().surface
    val accentOrange = mikudColors().acc

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Status card
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = navyMedium),
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp)
                ) {
                    Text(
                        context.getString(R.string.ui_dash_nivut_status),
                        color = accentOrange,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(bottom = 12.dp)
                    )
                    
                    StatusLabelRow(label = context.getString(R.string.ui_dash_owner_license_device_owner), value = if (isDeviceOwner) context.getString(R.string.ui_dash_active_system_security) else context.getString(R.string.ui_dash_inactive))
                    StatusLabelRow(
                        label = context.getString(R.string.ui_dash_watchdog_service_persistence),
                        value = if (isWatchdogRunning) context.getString(R.string.ui_dash_active_foreground_service) else context.getString(R.string.ui_dash_inactive_reopen_the_app_to)
                    )
                    StatusLabelRow(label = context.getString(R.string.ui_dash_administration), value = context.getString(R.string.ui_dash_100_local_no_server_or))
                    StatusLabelRow(label = context.getString(R.string.ui_dash_stealth_mode_hidden_launcher), value = if (isStealthActive) context.getString(R.string.ui_dash_on) else context.getString(R.string.ui_dash_off))
                }
            }
        }

        // Security settings
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = navyMedium),
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp)
                ) {
                    var showChangePinDialog by remember { mutableStateOf(false) }

                    if (showChangePinDialog) {
                        var newPin by remember { mutableStateOf("") }
                        var confirmPin by remember { mutableStateOf("") }
                        var errorMsg by remember { mutableStateOf("") }

                        AlertDialog(
                            onDismissRequest = { showChangePinDialog = false },
                            containerColor = mikudColors().bg,
                            title = {
                                Text(
                                    context.getString(R.string.ui_dash_change_admin_pin),
                                    color = accentOrange,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 18.sp
                                )
                            },
                            text = {
                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Text(
                                        context.getString(R.string.ui_dash_the_new_pin_must_have),
                                        color = mikudColors().ink,
                                        fontSize = 13.sp
                                    )
                                    OutlinedTextField(
                                        value = newPin,
                                        onValueChange = { if (it.all { c -> c.isDigit() }) newPin = it },
                                        label = { Text(context.getString(R.string.ui_dash_new_pin), color = mikudColors().muted) },
                                        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                                            keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword
                                        ),
                                        singleLine = true,
                                        colors = OutlinedTextFieldDefaults.colors(
                                            focusedBorderColor = accentOrange,
                                            unfocusedBorderColor = mikudColors().line,
                                            focusedTextColor = mikudColors().ink,
                                            unfocusedTextColor = mikudColors().ink
                                        ),
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    OutlinedTextField(
                                        value = confirmPin,
                                        onValueChange = { if (it.all { c -> c.isDigit() }) confirmPin = it },
                                        label = { Text(context.getString(R.string.ui_dash_confirm_pin), color = mikudColors().muted) },
                                        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                                            keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword
                                        ),
                                        singleLine = true,
                                        colors = OutlinedTextFieldDefaults.colors(
                                            focusedBorderColor = accentOrange,
                                            unfocusedBorderColor = mikudColors().line,
                                            focusedTextColor = mikudColors().ink,
                                            unfocusedTextColor = mikudColors().ink
                                        ),
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    if (errorMsg.isNotEmpty()) {
                                        Text(errorMsg, color = Color.Red, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                            },
                            confirmButton = {
                                Button(
                                    onClick = {
                                        if (newPin.length < 4 || newPin.length > 16) {
                                            errorMsg = context.getString(R.string.ui_dash_the_pin_must_have_4)
                                        } else if (org.nivut.app.security.PinManager.isTrivialPin(newPin)) {
                                            // This dialog used to accept trivial PINs: an admin could
                                            // set a strong PIN at setup and later change it to something
                                            // like "1234" with no warning, weakening the real protection
                                            // of the device.
                                            errorMsg = context.getString(R.string.ui_dash_pin_too_weak_avoid_sequences)
                                        } else if (newPin != confirmPin) {
                                            errorMsg = context.getString(R.string.ui_dash_the_pins_do_not_match)
                                        } else {
                                            try {
                                                org.nivut.app.security.PinManager.saveAdminPin(context, newPin)
                                                Toast.makeText(context, context.getString(R.string.ui_dash_admin_pin_changed_successfully), Toast.LENGTH_SHORT).show()
                                                showChangePinDialog = false
                                            } catch (e: Exception) {
                                                errorMsg = context.getString(R.string.ui_dash_pin_save_error, e.message ?: "")
                                            }
                                        }
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = accentOrange, contentColor = mikudColors().onAcc)
                                ) {
                                    Text(context.getString(R.string.ui_dash_save), fontWeight = FontWeight.Bold)
                                }
                            },
                            dismissButton = {
                                TextButton(onClick = { showChangePinDialog = false }) {
                                    Text(context.getString(R.string.ui_dash_cancel), color = mikudColors().muted)
                                }
                            }
                        )
                    }

                    Text(
                        context.getString(R.string.ui_dash_advanced_options),
                        color = accentOrange,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(bottom = 12.dp)
                    )

                    // Change PIN button
                    Button(
                        onClick = { showChangePinDialog = true },
                        colors = ButtonDefaults.buttonColors(containerColor = accentOrange, contentColor = mikudColors().onAcc),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 16.dp)
                    ) {
                        Text(context.getString(R.string.ui_dash_change_admin_pin), fontWeight = FontWeight.Bold)
                    }

                    // The emergency Device-Owner release is NOT a static code anymore (it used to
                    // be a 10-digit recovery code shown here, behind the PIN). It is now a signed
                    // challenge-response (Ed25519) handled entirely in EmergencyActivity, so there
                    // is no reusable secret to display here. See security/SosRelease.kt.

                    // New-version notice from GitHub (Nivut's only own connection).
                    var releaseCheckOn by remember {
                        mutableStateOf(org.nivut.app.update.GitHubReleaseChecker.isEnabled(context))
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 16.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(context.getString(R.string.ui_dash_notify_about_new_versions), color = mikudColors().ink, fontSize = 14.sp)
                            Text(
                                context.getString(R.string.ui_dash_once_a_day_it_checks),
                                color = mikudColors().muted,
                                fontSize = 11.sp,
                                modifier = Modifier.padding(top = 2.dp)
                            )
                        }
                        Switch(
                            checked = releaseCheckOn,
                            onCheckedChange = {
                                releaseCheckOn = it
                                org.nivut.app.update.GitHubReleaseChecker.setEnabled(context, it)
                            }
                        )
                    }

                    // Accessibility settings (direct link to the system)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Check dynamically whether the accessibility service is running or in zombie state
                        val accRunning = org.nivut.app.util.AccessibilityEnforcer.isServiceRunning(context)
                        val accZombie = !accRunning && org.nivut.app.util.AccessibilityEnforcer.isZombie(context)
                        val badgeColor = when {
                            accRunning -> mikudColors().ok
                            accZombie -> mikudColors().warn
                            else -> mikudColors().danger
                        }
                        val badgeLabel = when {
                            accRunning -> context.getString(R.string.ui_dash_active)
                            accZombie -> context.getString(R.string.ui_dash_stuck_zombie)
                            else -> context.getString(R.string.ui_dash_inactive)
                        }

                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(context.getString(R.string.ui_dash_accessibility_service), color = mikudColors().ink, fontSize = 14.sp)
                                Spacer(modifier = Modifier.width(8.dp))
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(4.dp))
                                        .background(badgeColor)
                                        .padding(horizontal = 6.dp, vertical = 2.dp)
                                ) {
                                    Text(
                                        text = badgeLabel,
                                        color = mikudColors().ink,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                            Text(
                                context.getString(R.string.ui_dash_required_to_block_webviews_and),
                                color = mikudColors().muted,
                                fontSize = 11.sp,
                                modifier = Modifier.padding(top = 2.dp)
                            )
                        }
                        
                        val navyDark = mikudColors().bg
                        Button(
                            onClick = {
                                try {
                                    DashboardActivity.isLaunchingInternalFlow = true
                                    val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                    context.startActivity(intent)
                                } catch (e: Exception) {
                                    DashboardActivity.isLaunchingInternalFlow = false
                                    Toast.makeText(context, context.getString(R.string.ui_dash_could_not_open_the_accessibility), Toast.LENGTH_LONG).show()
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = accentOrange, contentColor = navyDark),
                            shape = RoundedCornerShape(8.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            modifier = Modifier.height(36.dp)
                        ) {
                            Text(context.getString(R.string.ui_dash_configure), fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    // DNS VPN settings (network layer 3)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val vpnActive = remember(vpnRefreshTick) {
                            var isVpnOn = org.nivut.app.service.NivutVpnService.isTunnelRunning
                            if (!isVpnOn) {
                                try {
                                    val nis = java.net.NetworkInterface.getNetworkInterfaces()
                                    if (nis != null) {
                                        for (ni in nis) {
                                            if (ni.isUp && (ni.name.contains("tun") || ni.name.contains("ppp") || ni.name.contains("p2p"))) {
                                                isVpnOn = true
                                                break
                                            }
                                        }
                                    }
                                } catch (e: Exception) {
                                    e.printStackTrace()
                                }
                            }
                            isVpnOn
                        }

                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(context.getString(R.string.ui_dash_network_filtering_vpn_dns), color = mikudColors().ink, fontSize = 14.sp)
                                Spacer(modifier = Modifier.width(8.dp))
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(4.dp))
                                        .background(if (vpnActive) mikudColors().ok else mikudColors().danger)
                                        .padding(horizontal = 6.dp, vertical = 2.dp)
                                ) {
                                    Text(
                                        text = if (vpnActive) context.getString(R.string.ui_dash_active) else context.getString(R.string.ui_dash_inactive),
                                        color = mikudColors().ink,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                            Text(
                                context.getString(R.string.ui_dash_dns_filter_that_blocks_non),
                                color = mikudColors().muted,
                                fontSize = 11.sp,
                                modifier = Modifier.padding(top = 2.dp)
                            )
                        }

                        val navyDark = mikudColors().bg
                        Button(
                            onClick = {
                                val activity = context as? Activity
                                when (policyManager.configureAndStartVpn(activity, 1024, lockAfterOnSuccess = false)) {
                                    org.nivut.app.mdm.PolicyManager.VpnConfigureOutcome.STARTED_DIRECTLY -> {
                                        onBumpVpnRefresh()
                                        Toast.makeText(context, context.getString(R.string.ui_dash_vpn_dns_filter_turned_on), Toast.LENGTH_SHORT).show()
                                    }
                                    org.nivut.app.mdm.PolicyManager.VpnConfigureOutcome.CONSENT_LAUNCHED -> Unit
                                    org.nivut.app.mdm.PolicyManager.VpnConfigureOutcome.FAILED -> {
                                        onBumpVpnRefresh()
                                        Toast.makeText(context, context.getString(R.string.ui_dash_error_preparing_or_starting_the), Toast.LENGTH_SHORT).show()
                                    }
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = accentOrange, contentColor = navyDark),
                            shape = RoundedCornerShape(8.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            modifier = Modifier.height(36.dp)
                        ) {
                            Text(context.getString(R.string.ui_dash_configure), fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    }

                    // Granting privileged permissions without a PC on QR-enrolled devices (Android 11+)
                    val isDeviceOwnerHere = remember(vpnRefreshTick) {
                        try {
                            (context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager)
                                .isDeviceOwnerApp(context.packageName)
                        } catch (_: Exception) {
                            false
                        }
                    }
                    val hasWriteSecure = remember(vpnRefreshTick) {
                        LocalProvisioningProbe.hasWriteSecureSettings(context)
                    }
                    if (isDeviceOwnerHere && WirelessDebugLocator.isSupported() && !hasWriteSecure) {
                        Spacer(modifier = Modifier.height(16.dp))
                        val wirelessState by WirelessProvisioningState.snapshot.collectAsState()
                        val appCtx = remember(context) { context.applicationContext }

                        fun launchQrPrivilegedGrant() {
                            DashboardActivity.isLaunchingInternalFlow = true
                            // Lift DISALLOW_DEBUGGING_FEATURES synchronously BEFORE opening
                            // Settings, to avoid racing with the service's asynchronous startup.
                            try {
                                PolicyManager(appCtx).beginTemporaryDebuggingUnlock()
                            } catch (_: Exception) {
                            }
                            AdbPairingNotificationService.start(
                                appCtx,
                                WirelessProvisioningState.Mode.GRANT_PRIVILEGED_PERMISSIONS
                            )
                            AdbPairingNotificationService.openDeveloperSettings(context)
                        }

                        val notifLauncher = rememberLauncherForActivityResult(
                            contract = ActivityResultContracts.RequestPermission()
                        ) { _ ->
                            launchQrPrivilegedGrant()
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(context.getString(R.string.ui_dash_mdm_permissions_qr_no_pc), color = mikudColors().ink, fontSize = 14.sp)
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(4.dp))
                                            .background(mikudColors().warn)
                                            .padding(horizontal = 6.dp, vertical = 2.dp)
                                    ) {
                                        Text(
                                            text = context.getString(R.string.ui_dash_pending),
                                            color = mikudColors().ink,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                                val desc = if (wirelessState.serviceRunning &&
                                    wirelessState.mode == WirelessProvisioningState.Mode.GRANT_PRIVILEGED_PERMISSIONS &&
                                    wirelessState.statusMessage.isNotBlank()
                                ) {
                                    wirelessState.statusMessage
                                } else {
                                    context.getString(R.string.ui_dash_write_secure_settings_is_missing)
                                }
                                Text(
                                    desc,
                                    color = mikudColors().muted,
                                    fontSize = 11.sp,
                                    modifier = Modifier.padding(top = 2.dp)
                                )
                            }

                            val navyDark = mikudColors().bg
                            Button(
                                onClick = {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                        ContextCompat.checkSelfPermission(
                                            context,
                                            android.Manifest.permission.POST_NOTIFICATIONS
                                        ) != PackageManager.PERMISSION_GRANTED
                                    ) {
                                        DashboardActivity.isLaunchingInternalFlow = true
                                        notifLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                                    } else {
                                        launchQrPrivilegedGrant()
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = accentOrange, contentColor = navyDark),
                                shape = RoundedCornerShape(8.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                modifier = Modifier.height(36.dp)
                            ) {
                                Text(context.getString(R.string.ui_dash_grant), fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }
        }

        // Factory Reset Protection (FRP) settings
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = navyMedium),
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        context.getString(R.string.ui_dash_reset_protection_frp),
                        color = accentOrange,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )

                    Text(
                        context.getString(R.string.ui_dash_if_the_device_is_factory),
                        color = mikudColors().muted,
                        fontSize = 12.sp
                    )

                    val policyManager = remember { PolicyManager(context) }
                    var frpEnabled by remember { mutableStateOf(policyManager.isFrpEnabled()) }
                    var useDefaultFrp by remember { mutableStateOf(policyManager.useDefaultFrp()) }
                    var frpAccountsText by remember { 
                        mutableStateOf(policyManager.getFrpAccounts().joinToString(", ")) 
                    }

                    // Row 1: turn FRP on
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(context.getString(R.string.ui_dash_turn_on_frp_lock), color = mikudColors().ink, fontSize = 14.sp)
                        Switch(
                            checked = frpEnabled,
                            onCheckedChange = { enabled ->
                                val accountsList = if (useDefaultFrp) emptyList() else frpAccountsText.split(",")
                                    .map { it.trim() }
                                    .filter { it.length == 21 && it.all { c -> c.isDigit() } }
                                
                                if (enabled && !useDefaultFrp && accountsList.isEmpty()) {
                                    Toast.makeText(context, context.getString(R.string.ui_dash_enter_at_least_one_valid), Toast.LENGTH_LONG).show()
                                } else {
                                    val success = policyManager.setFrpPolicy(accountsList, useDefaultFrp, enabled)
                                    if (success) {
                                        frpEnabled = enabled
                                        Toast.makeText(context, if (enabled) context.getString(R.string.ui_dash_frp_turned_on) else context.getString(R.string.ui_dash_frp_turned_off), Toast.LENGTH_SHORT).show()
                                    } else {
                                        Toast.makeText(context, context.getString(R.string.ui_dash_error_configuring_frp), Toast.LENGTH_LONG).show()
                                    }
                                }
                            },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = mikudColors().onAcc,
                                checkedTrackColor = accentOrange
                            )
                        )
                    }

                    // Row 2: use the default ID or another one
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(context.getString(R.string.ui_dash_use_the_default_administrator_id), color = mikudColors().ink, fontSize = 14.sp)
                            Text(
                                context.getString(R.string.ui_dash_keeps_the_default_id_protected),
                                color = mikudColors().muted,
                                fontSize = 11.sp,
                                modifier = Modifier.padding(top = 2.dp)
                            )
                        }
                        Switch(
                            checked = useDefaultFrp,
                            onCheckedChange = { useDef ->
                                useDefaultFrp = useDef
                            },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = mikudColors().onAcc,
                                checkedTrackColor = accentOrange
                            )
                        )
                    }

                    if (useDefaultFrp) {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = mikudColors().bg),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = context.getString(R.string.ui_dash_active_account_protected_and_hidden),
                                color = accentOrange,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(12.dp)
                            )
                        }
                    } else {
                        OutlinedTextField(
                            value = frpAccountsText,
                            onValueChange = { frpAccountsText = it },
                            label = { Text(context.getString(R.string.ui_dash_custom_google_ids_21_digits), color = mikudColors().muted) },
                            placeholder = { Text(context.getString(R.string.ui_dash_e_g_id_1_id), color = mikudColors().muted) },
                            singleLine = true,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = accentOrange,
                                unfocusedBorderColor = mikudColors().line,
                                focusedLabelColor = accentOrange,
                                unfocusedLabelColor = mikudColors().ink,
                                focusedTextColor = mikudColors().ink,
                                unfocusedTextColor = mikudColors().ink
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            text = context.getString(R.string.ui_dash_frp_how_to_get_id),
                            color = mikudColors().muted,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(top = 6.dp)
                        )
                    }

                    Button(
                        onClick = {
                            val accountsList = if (useDefaultFrp) emptyList() else frpAccountsText.split(",")
                                .map { it.trim() }
                                .filter { it.length == 21 && it.all { c -> c.isDigit() } }
                            
                            if (!useDefaultFrp && accountsList.isEmpty()) {
                                Toast.makeText(context, context.getString(R.string.ui_dash_enter_at_least_one_valid), Toast.LENGTH_LONG).show()
                            } else {
                                val success = policyManager.setFrpPolicy(accountsList, useDefaultFrp, frpEnabled)
                                if (success) {
                                    Toast.makeText(context, context.getString(R.string.ui_dash_frp_settings_saved), Toast.LENGTH_SHORT).show()
                                } else {
                                    Toast.makeText(context, context.getString(R.string.ui_dash_error_saving_the_frp_settings), Toast.LENGTH_LONG).show()
                                }
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = accentOrange, contentColor = mikudColors().onAcc),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(context.getString(R.string.ui_dash_save_frp_settings), fontWeight = FontWeight.Bold)
                    }

                    Text(
                        context.getString(R.string.ui_dash_note_google_requires_the_account),
                        color = mikudColors().muted,
                        fontSize = 11.sp
                    )
                }
            }
        }

        // Uninstall and unlink
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = navyMedium),
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        context.getString(R.string.ui_dash_uninstall_permission_control),
                        color = accentOrange,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(bottom = 4.dp)
                    )

                    Text(
                        context.getString(R.string.ui_dash_warning_these_actions_cannot_be),
                        color = mikudColors().muted,
                        fontSize = 11.sp
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        // Button A: only remove MDM permissions
                        Button(
                            onClick = {
                                onTriggerPermissionsReauth()
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = mikudColors().warn),
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(context.getString(R.string.ui_dash_remove_permissions), fontSize = 11.sp, textAlign = TextAlign.Center)
                        }

                        // Button B: uninstall completely
                        Button(
                            onClick = {
                                onTriggerUninstallReauth()
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Color.Red),
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(context.getString(R.string.ui_dash_uninstall_app_2), fontSize = 11.sp, textAlign = TextAlign.Center)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DnsActivityTabContent(context: Context) {
    val engine = remember { NivutApplication.domainRuleEngine }
    val buffer = remember { NivutApplication.dnsActivityBuffer }
    val ruleManager = remember { NivutApplication.domainRuleManager }
    val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current

    var windowMinutes by remember { mutableIntStateOf(5) }
    var refreshKey by remember { mutableIntStateOf(0) }
    var searchQuery by remember { mutableStateOf("") }
    var newDomainText by remember { mutableStateOf("") }

    LaunchedEffect(windowMinutes, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (true) {
                kotlinx.coroutines.delay(2000)
                refreshKey++
            }
        }
    }

    LaunchedEffect(lifecycleOwner) {
        var lastBumpMs = 0L
        lifecycleOwner.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            buffer.events.collect {
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastBumpMs >= 750L) {
                    lastBumpMs = now
                    refreshKey++
                }
            }
        }
    }

    // Saved rules (persistent): they do NOT depend on the 1 h window. ALL of them
    // show up here even if the domain was not queried again, and they can be removed
    // or forced at any time.
    val customRules = remember(refreshKey) {
        ruleManager.getAllRules().entries.sortedBy { it.key }
    }

    val activity = remember(refreshKey, windowMinutes, searchQuery) {
        val snapshot = buffer.snapshot(windowMinutes * 60_000L)
        val filtered = if (searchQuery.isBlank()) snapshot
                       else snapshot.filter { it.domain.contains(searchQuery, ignoreCase = true) }
        filtered.groupBy { it.domain }
            .map { (domain, hits) ->
                val sorted = hits.sortedBy { it.timestampMillis }
                DomainActivitySummary(
                    domain = domain,
                    firstSeenMillis = sorted.first().timestampMillis,
                    lastSeenMillis = sorted.last().timestampMillis,
                    hitCount = sorted.size,
                    lastAction = sorted.last().action,
                    explicitRule = engine.explicitRule(domain),
                    effectiveRule = engine.effectiveRule(domain)
                )
            }
            .sortedByDescending { it.lastSeenMillis }
    }

    LazyColumn(modifier = Modifier.fillMaxSize()) {
        item {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text(
                    context.getString(R.string.ui_dash_custom_dns_rules),
                    color = mikudColors().acc,
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    context.getString(R.string.ui_dash_force_block_force_allow_beats) +
                    context.getString(R.string.ui_dash_webview_adblocker_etc_a_normal) +
                    context.getString(R.string.ui_dash_if_no_other_policy_already),
                    color = mikudColors().muted,
                    fontSize = 11.sp
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = newDomainText,
                    onValueChange = { newDomainText = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(context.getString(R.string.ui_dash_e_g_example_com)) },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = mikudColors().acc,
                        cursorColor = mikudColors().acc
                    )
                )
                Spacer(modifier = Modifier.height(6.dp))
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Button(
                        onClick = {
                            val d = newDomainText.trim()
                            if (d.isNotEmpty()) {
                                ruleManager.setRule(d, RuleType.BLOCK)
                                newDomainText = ""
                                refreshKey++
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = mikudColors().danger),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) { Text(context.getString(R.string.ui_dash_block), fontSize = 10.sp) }
                    Button(
                        onClick = {
                            val d = newDomainText.trim()
                            if (d.isNotEmpty()) {
                                ruleManager.setRule(d, RuleType.FORCE_BLOCK)
                                newDomainText = ""
                                refreshKey++
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = mikudColors().danger),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) { Text(context.getString(R.string.ui_dash_force_block), fontSize = 10.sp) }
                    Button(
                        onClick = {
                            val d = newDomainText.trim()
                            if (d.isNotEmpty()) {
                                ruleManager.setRule(d, RuleType.ALLOW)
                                newDomainText = ""
                                refreshKey++
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = mikudColors().ok),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) { Text(context.getString(R.string.ui_dash_allow), fontSize = 10.sp) }
                    Button(
                        onClick = {
                            val d = newDomainText.trim()
                            if (d.isNotEmpty()) {
                                ruleManager.setRule(d, RuleType.FORCE_ALLOW)
                                newDomainText = ""
                                refreshKey++
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = mikudColors().ok, contentColor = mikudColors().onAcc),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) { Text(context.getString(R.string.ui_dash_force_allow), fontSize = 10.sp) }
                }
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    if (customRules.isEmpty()) context.getString(R.string.ui_dash_no_saved_rules_yet)
                    else context.getString(R.string.ui_dash_saved_rules, customRules.size),
                    color = mikudColors().muted,
                    fontSize = 12.sp
                )
            }
        }

        items(customRules, key = { "rule_" + it.key }) { entry ->
            DnsCustomRuleRow(
                domain = entry.key,
                rule = entry.value,
                onForce = {
                    val forced = if (entry.value == RuleType.BLOCK) RuleType.FORCE_BLOCK else RuleType.FORCE_ALLOW
                    ruleManager.setRule(entry.key, forced)
                    refreshKey++
                },
                onRemove = {
                    ruleManager.clearRule(entry.key)
                    refreshKey++
                }
            )
            HorizontalDivider(color = mikudColors().line, thickness = 0.5.dp)
        }

        item {
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                context.getString(R.string.ui_dash_recent_activity),
                color = mikudColors().acc,
                fontWeight = FontWeight.Bold,
                fontSize = 16.sp,
                modifier = Modifier.padding(horizontal = 16.dp)
            )
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(1, 5, 15, 30, 60).forEach { minutes ->
                    FilterChip(
                        selected = minutes == windowMinutes,
                        onClick = { windowMinutes = minutes; refreshKey++ },
                        label = { Text(if (minutes == 60) context.getString(R.string.ui_dash_preset_hour, 1) else context.getString(R.string.ui_dash_preset_min, minutes)) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = mikudColors().acc,
                            selectedLabelColor = mikudColors().onAcc
                        )
                    )
                }
            }
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                placeholder = { Text(context.getString(R.string.ui_dash_search_domain)) },
                leadingIcon = { Icon(Icons.Default.Search, context.getString(R.string.ui_dash_search)) },
                singleLine = true,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = mikudColors().acc,
                    cursorColor = mikudColors().acc
                )
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                context.getString(R.string.ui_dash_domains_in_window, activity.size, windowMinutes),
                modifier = Modifier.padding(horizontal = 16.dp),
                style = MaterialTheme.typography.bodySmall,
                color = mikudColors().muted
            )
            Spacer(modifier = Modifier.height(4.dp))
        }

        if (activity.isEmpty()) {
            item {
                Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                    Text(
                        context.getString(R.string.ui_dash_no_dns_activity_in_this) +
                        context.getString(R.string.ui_dash_open_an_app_and_come),
                        textAlign = TextAlign.Center,
                        color = mikudColors().muted
                    )
                }
            }
        } else {
            items(activity, key = { "act_" + it.domain }) { summary ->
                DnsActivityRow(
                    summary = summary,
                    onBlock = {
                        ruleManager.setRule(summary.domain, RuleType.FORCE_BLOCK)
                        refreshKey++
                    },
                    onAllow = {
                        ruleManager.setRule(summary.domain, RuleType.FORCE_ALLOW)
                        refreshKey++
                    },
                    onClearRule = {
                        ruleManager.clearRule(summary.domain)
                        refreshKey++
                    }
                )
                HorizontalDivider(
                    color = mikudColors().line,
                    thickness = 0.5.dp
                )
            }
        }
    }
}

@Composable
private fun DnsCustomRuleRow(
    domain: String,
    rule: RuleType,
    onForce: () -> Unit,
    onRemove: () -> Unit
) {
    val context = LocalContext.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val (estado, color) = when (rule) {
            RuleType.FORCE_BLOCK -> context.getString(R.string.ui_dash_force_blocked) to mikudColors().danger
            RuleType.BLOCK -> context.getString(R.string.ui_dash_blocked_normal) to mikudColors().danger
            RuleType.FORCE_ALLOW -> context.getString(R.string.ui_dash_force_allowed) to mikudColors().ok
            RuleType.ALLOW -> context.getString(R.string.ui_dash_allowed_normal) to mikudColors().ok
        }
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(color)
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(domain.ltr(), fontWeight = FontWeight.Medium, color = mikudColors().ink, fontSize = 13.sp, maxLines = 1)
            Text(estado, color = color, style = MaterialTheme.typography.labelSmall)
        }
        if (rule == RuleType.BLOCK || rule == RuleType.ALLOW) {
            TextButton(onClick = onForce) {
                Text(context.getString(R.string.ui_dash_force), color = mikudColors().warn, fontSize = 11.sp)
            }
        }
        TextButton(onClick = onRemove) {
            Text(context.getString(R.string.ui_dash_remove), color = mikudColors().danger, fontSize = 11.sp)
        }
    }
}

@Composable
private fun DnsActivityRow(
    summary: DomainActivitySummary,
    onBlock: () -> Unit,
    onAllow: () -> Unit,
    onClearRule: () -> Unit
) {
    val context = LocalContext.current
    val fmt = remember { java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val indicatorColor = when (summary.effectiveRule) {
            RuleType.BLOCK, RuleType.FORCE_BLOCK -> mikudColors().danger
            RuleType.ALLOW, RuleType.FORCE_ALLOW -> mikudColors().ok
            else -> mikudColors().acc
        }
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(indicatorColor)
        )

        Spacer(modifier = Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                summary.domain.ltr(),
                fontWeight = FontWeight.Medium,
                color = mikudColors().ink,
                fontSize = 13.sp,
                maxLines = 1
            )

            val rango = if (summary.firstSeenMillis == summary.lastSeenMillis) {
                fmt.format(java.util.Date(summary.lastSeenMillis))
            } else {
                "${fmt.format(java.util.Date(summary.firstSeenMillis))} → ${fmt.format(java.util.Date(summary.lastSeenMillis))}"
            }
            Text(
                "$rango  ·  ${summary.hitCount}x",
                style = MaterialTheme.typography.bodySmall,
                color = mikudColors().muted
            )

            val (estado, color) = when {
                summary.effectiveRule == RuleType.FORCE_BLOCK ->
                    context.getString(R.string.ui_dash_force_blocked) to mikudColors().danger
                summary.effectiveRule == RuleType.FORCE_ALLOW ->
                    context.getString(R.string.ui_dash_force_allowed) to mikudColors().ok
                summary.effectiveRule == RuleType.BLOCK && summary.explicitRule == null ->
                    context.getString(R.string.ui_dash_blocked_inherited) to mikudColors().danger
                summary.effectiveRule == RuleType.BLOCK ->
                    context.getString(R.string.ui_dash_blocked_normal) to mikudColors().danger
                summary.effectiveRule == RuleType.ALLOW ->
                    context.getString(R.string.ui_dash_allowed_normal) to mikudColors().ok
                else ->
                    "" to Color.Transparent
            }
            if (estado.isNotEmpty()) {
                Text(estado, color = color, style = MaterialTheme.typography.labelSmall)
            }
        }

        when {
            (summary.effectiveRule == RuleType.BLOCK || summary.effectiveRule == RuleType.FORCE_BLOCK) && summary.explicitRule == null ->
                TextButton(onClick = onAllow) {
                    Text(context.getString(R.string.ui_dash_allow), color = mikudColors().ok, fontSize = 11.sp)
                }
            summary.explicitRule != null ->
                TextButton(onClick = onClearRule) {
                    Text(context.getString(R.string.ui_dash_remove), color = mikudColors().danger, fontSize = 11.sp)
                }
            else ->
                TextButton(onClick = onBlock) {
                    Text(context.getString(R.string.ui_dash_block), color = mikudColors().danger, fontSize = 11.sp)
                }
        }
    }
}


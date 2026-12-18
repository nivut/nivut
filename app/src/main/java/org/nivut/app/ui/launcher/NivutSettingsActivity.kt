package org.nivut.app.ui.launcher

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.content.ComponentName
import android.content.pm.PackageManager
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.res.stringResource
import org.nivut.app.R
import org.nivut.app.ui.auth.LoginActivity
import org.nivut.app.ui.theme.NivutM3Theme
import org.nivut.app.ui.theme.MikudMode
import org.nivut.app.ui.theme.mikudColors
import org.nivut.app.ui.theme.nivutSwitchColors


class NivutSettingsActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        
        // Block screenshots on this screen for security (same as the Dashboard)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)

        setContent {
            NivutSettingsScreen(
                onBack = { finish() }
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NivutSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val audioManager = remember { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    
    // Volume state
    val maxMusicVol = remember { audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).toFloat() }
    var musicVol by remember { 
        mutableFloatStateOf(audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat()) 
    }
    
    val maxAlarmVol = remember { audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM).toFloat() }
    var alarmVol by remember { 
        mutableFloatStateOf(audioManager.getStreamVolume(AudioManager.STREAM_ALARM).toFloat()) 
    }

    // Brightness state
    var brightness by remember {
        mutableFloatStateOf(
            try {
                Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS).toFloat()
            } catch (e: Exception) {
                128f
            }
        )
    }

    var canWriteSystemSettings by remember {
        mutableStateOf(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) Settings.System.canWrite(context) else true)
    }

    val userManager = remember { context.getSystemService(Context.USER_SERVICE) as? android.os.UserManager }
    val policyManager = remember { org.nivut.app.mdm.PolicyManager(context) }

    var volumeBlocked by remember {
        mutableStateOf(userManager?.hasUserRestriction(android.os.UserManager.DISALLOW_ADJUST_VOLUME) == true)
    }
    var isAdminActive by remember { mutableStateOf(org.nivut.app.security.SessionManager.isActive()) }
    var nokiaModeActive by remember { mutableStateOf(policyManager.isNokiaKeypadMode()) }
    var nokiaTouchActive by remember { mutableStateOf(policyManager.isNokiaTouchEnabled()) }
    var bluetoothBlocked by remember {
        mutableStateOf(!isAdminActive && policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_BLUETOOTH))
    }
    var dateTimeBlocked by remember {
        mutableStateOf(!isAdminActive && policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_CONFIG_DATE_TIME))
    }
    var localeBlocked by remember {
        mutableStateOf(!isAdminActive && policyManager.isLocaleChangeBlocked())
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                canWriteSystemSettings =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) Settings.System.canWrite(context) else true
                volumeBlocked =
                    userManager?.hasUserRestriction(android.os.UserManager.DISALLOW_ADJUST_VOLUME) == true
                val active = org.nivut.app.security.SessionManager.isActive()
                isAdminActive = active
                nokiaModeActive = policyManager.isNokiaKeypadMode()
                nokiaTouchActive = policyManager.isNokiaTouchEnabled()
                bluetoothBlocked = !active && policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_BLUETOOTH)
                dateTimeBlocked = !active && policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_CONFIG_DATE_TIME)
                localeBlocked = !active && policyManager.isLocaleChangeBlocked()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val isStealth = remember {
        try {
            val aliasComponent = ComponentName(context, "org.nivut.app.LauncherAlias")
            context.packageManager.getComponentEnabledSetting(aliasComponent) == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        } catch (e: Exception) {
            false
        }
    }


    val scrollState = rememberScrollState()

    NivutM3Theme {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(stringResource(R.string.ui_settings_title), fontSize = 18.sp, fontWeight = FontWeight.Bold, color = mikudColors().ink) },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.ui_back), tint = mikudColors().ink)
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = mikudColors().barBg)
                )
            },
            containerColor = mikudColors().bg
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(16.dp)
                    .verticalScroll(scrollState),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // Volume section
                SettingsGroup(title = stringResource(R.string.ui_settings_sound)) {
                    Column(modifier = Modifier.padding(8.dp)) {
                        Text(stringResource(R.string.ui_settings_vol_media), fontSize = 14.sp, color = mikudColors().muted)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.AutoMirrored.Filled.VolumeUp, contentDescription = null, tint = mikudColors().muted)
                            Spacer(modifier = Modifier.width(8.dp))
                            Slider(
                                value = musicVol,
                                enabled = !volumeBlocked,
                                onValueChange = {
                                    if (userManager?.hasUserRestriction(android.os.UserManager.DISALLOW_ADJUST_VOLUME) == true) {
                                        volumeBlocked = true
                                        return@Slider
                                    }
                                    musicVol = it
                                    try {
                                        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, it.toInt(), 0)
                                    } catch (_: SecurityException) {
                                        volumeBlocked = true
                                    } catch (_: Exception) {
                                    }
                                },
                                valueRange = 0f..maxMusicVol,
                                modifier = Modifier.weight(1f)
                            )
                        }
                        
                        Spacer(modifier = Modifier.height(8.dp))
                        
                        Text(stringResource(R.string.ui_settings_vol_alarm), fontSize = 14.sp, color = mikudColors().muted)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.Alarm, contentDescription = null, tint = mikudColors().muted)
                            Spacer(modifier = Modifier.width(8.dp))
                            Slider(
                                value = alarmVol,
                                enabled = !volumeBlocked,
                                onValueChange = {
                                    if (userManager?.hasUserRestriction(android.os.UserManager.DISALLOW_ADJUST_VOLUME) == true) {
                                        volumeBlocked = true
                                        return@Slider
                                    }
                                    alarmVol = it
                                    try {
                                        audioManager.setStreamVolume(AudioManager.STREAM_ALARM, it.toInt(), 0)
                                    } catch (_: SecurityException) {
                                        volumeBlocked = true
                                    } catch (_: Exception) {
                                    }
                                },
                                valueRange = 0f..maxAlarmVol,
                                modifier = Modifier.weight(1f)
                            )
                        }
                        if (volumeBlocked) {
                            Text(stringResource(R.string.ui_settings_vol_blocked), fontSize = 11.sp, color = mikudColors().muted)
                        }
                    }
                }

                // Brightness section
                SettingsGroup(title = stringResource(R.string.ui_settings_brightness)) {
                    Column(modifier = Modifier.padding(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.BrightnessMedium, contentDescription = null, tint = mikudColors().muted)
                            Spacer(modifier = Modifier.width(8.dp))
                            Slider(
                                value = brightness,
                                onValueChange = {
                                    brightness = it
                                    if (canWriteSystemSettings) {
                                        try {
                                            Settings.System.putInt(
                                                context.contentResolver, 
                                                Settings.System.SCREEN_BRIGHTNESS, 
                                                it.toInt()
                                            )
                                        } catch (e: Exception) {
                                            e.printStackTrace()
                                        }
                                    } else {
                                        // Fallback: change this window's brightness only
                                        (context as? Activity)?.window?.attributes?.let { layoutParams ->
                                            layoutParams.screenBrightness = it / 255f
                                            context.window.attributes = layoutParams
                                        }
                                    }
                                },
                                valueRange = 10f..255f,
                                modifier = Modifier.weight(1f)
                            )
                        }
                        
                        if (!canWriteSystemSettings && isAdminActive) {
                            Button(
                                onClick = {
                                    if (!org.nivut.app.security.SessionManager.isActive()) {
                                        isAdminActive = false
                                        Toast.makeText(context, context.getString(R.string.ui_settings_need_admin), Toast.LENGTH_SHORT).show()
                                        return@Button
                                    }
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                                        try {
                                            val intent = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).apply {
                                                data = Uri.parse("package:${context.packageName}")
                                                flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                            }
                                            context.startActivity(intent)
                                        } catch (e: Exception) {
                                            e.printStackTrace()
                                        }
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = mikudColors().surfaceSub),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(stringResource(R.string.ui_settings_brightness_perm), fontSize = 12.sp)
                            }
                        }
                    }
                }

                // Display theme (light / dark) — available to everyone
                SettingsGroup(title = stringResource(R.string.ui_settings_theme)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.ui_settings_theme_dark), fontSize = 14.sp, color = mikudColors().ink, fontWeight = FontWeight.SemiBold)
                            Text(stringResource(R.string.ui_settings_theme_dark_desc), fontSize = 12.sp, color = mikudColors().muted)
                        }
                        Switch(
                            checked = MikudMode.isDark,
                            onCheckedChange = { MikudMode.set(context, it) },
                            colors = nivutSwitchColors()
                        )
                    }
                }

                // Launcher appearance (authenticated administrator only)
                if (isAdminActive) {
                    SettingsGroup(title = stringResource(R.string.ui_settings_appearance)) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(stringResource(R.string.ui_settings_keypad_mode), fontSize = 14.sp, color = mikudColors().ink, fontWeight = FontWeight.SemiBold)
                                    Text(stringResource(R.string.ui_settings_keypad_mode_desc), fontSize = 12.sp, color = mikudColors().muted)
                                }
                                Switch(
                                    checked = nokiaModeActive,
                                    onCheckedChange = { checked ->
                                        if (!org.nivut.app.security.SessionManager.isActive()) {
                                            isAdminActive = false
                                            Toast.makeText(context, context.getString(R.string.ui_settings_need_admin), Toast.LENGTH_SHORT).show()
                                            return@Switch
                                        }
                                        nokiaModeActive = checked
                                        policyManager.setNokiaKeypadMode(checked)
                                    }
                                )
                            }

                            if (nokiaModeActive) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(stringResource(R.string.ui_settings_keypad_touch), fontSize = 14.sp, color = mikudColors().ink)
                                        Text(stringResource(R.string.ui_settings_keypad_touch_desc), fontSize = 11.sp, color = mikudColors().muted)
                                    }
                                    Switch(
                                        checked = nokiaTouchActive,
                                        onCheckedChange = { checked ->
                                            if (!org.nivut.app.security.SessionManager.isActive()) {
                                                isAdminActive = false
                                                Toast.makeText(context, context.getString(R.string.ui_settings_need_admin), Toast.LENGTH_SHORT).show()
                                                return@Switch
                                            }
                                            nokiaTouchActive = checked
                                            policyManager.setNokiaTouchEnabled(checked)
                                        }
                                    )
                                }
                            }
                        }
                    }
                }

                // Connectivity section
                if (!bluetoothBlocked) {
                    SettingsGroup(title = stringResource(R.string.ui_settings_connectivity)) {
                        Column(modifier = Modifier.padding(4.dp)) {
                            SettingsButton(
                                label = stringResource(R.string.ui_settings_bluetooth),
                                icon = Icons.Filled.Bluetooth,
                                onClick = {
                                    if (policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_BLUETOOTH) &&
                                        !org.nivut.app.security.SessionManager.isActive()
                                    ) {
                                        Toast.makeText(context, context.getString(R.string.ui_settings_bluetooth_blocked), Toast.LENGTH_SHORT).show()
                                        return@SettingsButton
                                    }
                                    try {
                                        val intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS).apply {
                                            flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                        }
                                        context.startActivity(intent)
                                    } catch (e: Exception) {
                                        Toast.makeText(context, context.getString(R.string.ui_settings_bluetooth_fail), Toast.LENGTH_SHORT).show()
                                    }
                                }
                            )
                        }
                    }
                }

                // Device section
                SettingsGroup(title = stringResource(R.string.ui_settings_device)) {
                    Column(modifier = Modifier.padding(4.dp)) {
                        if (!dateTimeBlocked) {
                            SettingsButton(
                                label = stringResource(R.string.ui_settings_datetime),
                                icon = Icons.Filled.AccessTime,
                                onClick = {
                                    if (policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_CONFIG_DATE_TIME) && !org.nivut.app.security.SessionManager.isActive()) {
                                        Toast.makeText(context, context.getString(R.string.ui_settings_datetime_blocked), Toast.LENGTH_SHORT).show()
                                        return@SettingsButton
                                    }
                                    try {
                                        val intent = Intent(Settings.ACTION_DATE_SETTINGS).apply {
                                            flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                        }
                                        context.startActivity(intent)
                                    } catch (e: Exception) {
                                        Toast.makeText(context, context.getString(R.string.ui_settings_datetime_fail), Toast.LENGTH_SHORT).show()
                                    }
                                }
                            )

                            Spacer(modifier = Modifier.height(8.dp))
                        }

                        SettingsButton(
                            label = stringResource(R.string.ui_settings_power_schedule),
                            icon = Icons.Filled.PowerSettingsNew,
                            onClick = {
                                val intentsToTry = listOf(
                                    Intent("android.intent.action.SCHEDULE_POWER_ON_OFF"),
                                    Intent().setComponent(ComponentName("com.android.settings", "com.android.settings.SchedulePowerOnOffSetting")),
                                    Intent().setComponent(ComponentName("com.mediatek.schpwronoff", "com.mediatek.schpwronoff.SchPwrOnOffActivity")),
                                    Intent().setComponent(ComponentName("com.android.settings", "com.android.settings.Settings\$SchedulePowerOnOffSettingActivity")),
                                    Intent().setComponent(ComponentName("com.android.settings", "com.android.settings.SchedulePowerOnOff")),
                                    Intent().setComponent(ComponentName("com.android.settings", "com.android.settings.Settings\$SchedulePowerOnOffActivity"))
                                )

                                var success = false
                                for (intent in intentsToTry) {
                                    try {
                                        intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                        context.startActivity(intent)
                                        success = true
                                        break
                                    } catch (e: Exception) {
                                        // Keep trying the next one
                                    }
                                }

                                if (!success) {
                                    Toast.makeText(
                                        context, 
                                        context.getString(R.string.ui_settings_power_unsupported), 
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                        )

                        if (!localeBlocked) {
                            Spacer(modifier = Modifier.height(8.dp))

                            SettingsButton(
                                label = stringResource(R.string.ui_settings_language),
                                icon = Icons.Filled.Language,
                                onClick = {
                                    if (policyManager.isLocaleChangeBlocked() && !org.nivut.app.security.SessionManager.isActive()) {
                                        Toast.makeText(context, context.getString(R.string.ui_settings_language_blocked), Toast.LENGTH_SHORT).show()
                                        return@SettingsButton
                                    }
                                    try {
                                        // Opens keyboard management (Gboard, input languages, etc.)
                                        val intent = Intent(Settings.ACTION_INPUT_METHOD_SETTINGS).apply {
                                            flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                        }
                                        context.startActivity(intent)
                                    } catch (e: Exception) {
                                        try {
                                            // Fallback to the system language settings
                                            val intentLocale = Intent(Settings.ACTION_LOCALE_SETTINGS).apply {
                                                flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                            }
                                            context.startActivity(intentLocale)
                                        } catch (ex: Exception) {
                                            Toast.makeText(context, context.getString(R.string.ui_settings_language_fail), Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                }
                            )
                        }

                        if (isAdminActive) {
                            Spacer(modifier = Modifier.height(8.dp))

                            SettingsButton(
                                label = stringResource(R.string.ui_settings_screen_lock),
                                icon = Icons.Filled.Lock,
                                onClick = {
                                    if (!org.nivut.app.security.SessionManager.isActive()) {
                                        isAdminActive = false
                                        Toast.makeText(context, context.getString(R.string.ui_settings_need_admin), Toast.LENGTH_SHORT).show()
                                        return@SettingsButton
                                    }
                                    try {
                                        // Opens the PIN/pattern/password setup screen directly
                                        val intent = Intent(android.app.admin.DevicePolicyManager.ACTION_SET_NEW_PASSWORD).apply {
                                            flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                        }
                                        context.startActivity(intent)
                                    } catch (e: Exception) {
                                        try {
                                            // Fallback to the system security settings
                                            val intentSecurity = Intent(Settings.ACTION_SECURITY_SETTINGS).apply {
                                                flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                            }
                                            context.startActivity(intentSecurity)
                                        } catch (ex: Exception) {
                                            Toast.makeText(context, context.getString(R.string.ui_settings_screen_lock_fail), Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                }
                            )
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        // The kosher launcher hosts no widgets, so this button is the way
                        // to the QR scanner on these devices.
                        SettingsButton(
                            label = stringResource(R.string.ui_settings_google_verify),
                            icon = Icons.Filled.Security,
                            onClick = {
                                val intent = Intent(context, org.nivut.app.ui.verification.GoogleVerificationActivity::class.java).apply {
                                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                }
                                context.startActivity(intent)
                            }
                        )
                    }
                }




                // Administration / advanced settings
                if (isStealth) {
                    SettingsGroup(title = stringResource(R.string.ui_settings_system)) {
                        SettingsButton(
                            label = stringResource(R.string.ui_settings_system_advanced),
                            icon = Icons.Filled.Settings,
                            onClick = {
                                val intent = Intent(context, LoginActivity::class.java).apply {
                                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                }
                                context.startActivity(intent)
                            }
                        )
                    }
                } else {
                    SettingsGroup(title = stringResource(R.string.ui_settings_admin)) {
                        SettingsButton(
                            label = stringResource(R.string.ui_settings_admin_panel),
                            icon = Icons.Filled.Lock,
                            onClick = {
                                val intent = Intent(context, LoginActivity::class.java).apply {
                                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                }
                                context.startActivity(intent)
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun SettingsGroup(title: String, content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = mikudColors().surface)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                text = title,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = mikudColors().acc,
                modifier = Modifier.padding(bottom = 8.dp)
            )
            content()
        }
    }
}

@Composable
fun SettingsButton(label: String, icon: ImageVector, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        colors = ButtonDefaults.buttonColors(containerColor = Color.Transparent),
        contentPadding = PaddingValues(8.dp),
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(icon, contentDescription = null, tint = mikudColors().ink)
            Spacer(modifier = Modifier.width(16.dp))
            Text(label, color = mikudColors().ink, fontSize = 14.sp, modifier = Modifier.weight(1f))
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = mikudColors().muted)
        }
    }
}

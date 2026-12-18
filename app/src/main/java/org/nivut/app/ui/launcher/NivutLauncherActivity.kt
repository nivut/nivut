package org.nivut.app.ui.launcher

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ResolveInfo
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.BatteryFull
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import org.nivut.app.ui.theme.mikudColors
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import org.nivut.app.R
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import org.nivut.app.mdm.AppController
import java.text.SimpleDateFormat
import java.util.*

data class AppItem(
    val packageName: String,
    val label: String,
    val launchIntent: Intent,
    val kosherIcon: LauncherAppIcon,
    val resolveInfo: ResolveInfo?
)

class NivutLauncherActivity : ComponentActivity() {

    private var batteryPercent by mutableIntStateOf(100)
    private var isBluetoothEnabled by mutableStateOf(false)
    private var currentTime by mutableStateOf("")

    // ── Keypad phone mode ──
    // State lives here, not in Compose, because physical keys arrive through `onKeyDown()`
    // (see the header of NokiaKeypadScreen).

    /** Whether the menu is open; otherwise the clock home screen is shown. */
    private var nokiaEnMenu by mutableStateOf(false)

    /** Absolute index of the selected app within the full list. */
    private var nokiaSeleccion by mutableIntStateOf(0)

    /** Apps shown by keypad mode. */
    private var nokiaApps by mutableStateOf<List<AppItem>>(emptyList())
    private var nokiaKeypadMode by mutableStateOf(false)
    private var nokiaTouchEnabled by mutableStateOf(true)

    /** Version counter of the installed/uninstalled package set. */
    private var launcherPackagesVersion by mutableStateOf(0L)

    private var nokiaFecha by mutableStateOf("")

    /**
     * Time at which a long press started in the top-right corner.
     *
     * EMERGENCY EXIT for the no-touch mode; do not remove. With touch disabled, a device
     * without physical keys (any regular phone) can only be managed from the web panel, and
     * if the network drops there is no way to recover it by hand. A deliberately awkward
     * gesture (hold 3 seconds in the top-right corner) opens the admin screen: impossible
     * to trigger by accident, yet enough to avoid being locked out.
     */
    private var toqueEsquinaDesde = 0L
    private val emergencyHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val openAdminRunnable = Runnable {
        toqueEsquinaDesde = 0L
        abrirAdminEmergencia()
    }

    private fun abrirAdminEmergencia() {
        toqueEsquinaDesde = 0L
        try {
            startActivity(
                Intent(this, org.nivut.app.ui.auth.LoginActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            batteryPercent = if (level != -1 && scale != -1 && scale > 0) {
                (level * 100 / scale.toFloat()).toInt()
            } else {
                100
            }
        }
    }

    private val bluetoothReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                isBluetoothEnabled = (state == BluetoothAdapter.STATE_ON)
            }
        }
    }

    private var clockTimer: Timer? = null

    @SuppressLint("MissingPermission")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Defensive guard: if the kosher launcher must not be active (e.g. turned off,
        // suspended, or purged after upgrading from a version with priority="1000"),
        // disable the component without erasing the suspension preference and exit to the real HOME.
        if (org.nivut.app.NivutApplication.isStorageUnlocked(this)) {
            val prefsCheck = org.nivut.app.util.PrefsHelper.getMdmPrefs(this)
            val launcherAllowed = prefsCheck.getBoolean("nivut_launcher_enabled", false) &&
                !prefsCheck.getBoolean("nivut_suspended", false) &&
                !prefsCheck.getBoolean("nivut_purged", false)
            if (!launcherAllowed) {
                try {
                    org.nivut.app.mdm.PolicyManager(this).disableNivutLauncherIfInactive()
                } catch (_: Throwable) {}
                try {
                    val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                        addCategory(Intent.CATEGORY_HOME)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        packageManager.resolveActivity(
                            homeIntent,
                            android.content.pm.PackageManager.ResolveInfoFlags.of(
                                android.content.pm.PackageManager.MATCH_DEFAULT_ONLY.toLong()
                            )
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        packageManager.resolveActivity(
                            homeIntent,
                            android.content.pm.PackageManager.MATCH_DEFAULT_ONLY
                        )
                    }
                    val targetPkg = resolved?.activityInfo?.packageName
                    if (targetPkg != null && targetPkg != packageName) {
                        startActivity(homeIntent)
                    }
                } catch (_: Throwable) {}
                finish()
                return
            }
        }

        // Hide the status bar only in the launcher window (the bottom navigation bar stays fully functional)
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
        val insetsController = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
        insetsController.hide(androidx.core.view.WindowInsetsCompat.Type.statusBars())
        insetsController.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

        // Block the back button: the launcher must stay fixed

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Do nothing
            }
        })

        // Read the initial Bluetooth state
        try {
            @Suppress("DEPRECATION")
            val bluetoothAdapter = BluetoothAdapter.getDefaultAdapter()
            isBluetoothEnabled = bluetoothAdapter?.isEnabled ?: false
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // Update the clock immediately
        updateTime()

        // Keypad phone mode: a completely different screen, same launcher.
        val prefsLauncher = org.nivut.app.util.PrefsHelper.getMdmPrefs(this)
        launcherPackagesVersion = prefsLauncher.getLong("launcher_packages_version", 0L)
        nokiaKeypadMode = prefsLauncher.getBoolean("nokia_keypad_mode", false)
        nokiaTouchEnabled = prefsLauncher.getBoolean("nokia_touch_enabled", true)
        if (nokiaKeypadMode) {
            actualizarFechaNokia()
            nokiaApps = cargarAppsNokia()
        }
        setContent {
            if (nokiaKeypadMode) {
                NokiaKeypadScreen(
                    apps = nokiaApps,
                    enMenu = nokiaEnMenu,
                    seleccion = nokiaSeleccion,
                    pagina = if (nokiaApps.isEmpty()) 0 else nokiaSeleccion / 9,
                    hora = currentTime,
                    fecha = nokiaFecha,
                    bateria = batteryPercent,
                    touchHabilitado = nokiaTouchEnabled,
                    onAbrirMenu = { nokiaEnMenu = true },
                    onVolverInicio = { nokiaEnMenu = false },
                    onSeleccionarApp = { indice ->
                        nokiaSeleccion = indice
                        abrirSeleccionNokia()
                    },
                    onApagarPantalla = {
                        try {
                            val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
                            dpm.lockNow()
                        } catch (e: Exception) {
                            e.printStackTrace()
                        }
                    }
                )
            } else {
                LauncherScreen(
                    batteryPercent = batteryPercent,
                    isBluetoothEnabled = isBluetoothEnabled,
                    currentTime = currentTime,
                    packagesVersion = launcherPackagesVersion
                )
            }
        }
    }

    // ── Keypad phone mode: app loading, keys and touch lock ──

    /**
     * Apps visible in keypad mode.
     *
     * Uses the SAME rule as the regular launcher (apps with a launcher activity, minus system
     * apps, minus those hidden or suspended by the MDM) so both modes always show the same set.
     */
    private fun cargarAppsNokia(): List<AppItem> {
        return try {
            val pm = packageManager
            val appController = AppController(this)
            val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            @Suppress("DEPRECATION")
            val resueltas = pm.queryIntentActivities(mainIntent, 0)
            val ocultasDelSistema = setOf(
                packageName, "com.android.settings", "com.android.systemui",
                "com.android.providers.telephony", "com.android.packageinstaller",
                "com.google.android.packageinstaller", "com.android.phone",
                "com.google.android.gms", "com.google.android.gsf"
            )
            val lista = resueltas.mapNotNull { ri ->
                val pkg = ri.activityInfo.packageName
                if (pkg in ocultasDelSistema) return@mapNotNull null
                try {
                    if (appController.isAppHidden(pkg) || appController.isAppSuspended(pkg)) {
                        return@mapNotNull null
                    }
                } catch (_: Exception) {}
                val label = ri.loadLabel(pm).toString()
                val intent = pm.getLaunchIntentForPackage(pkg) ?: return@mapNotNull null
                AppItem(pkg, label, intent, AppIconMapper.getMapping(this, pkg, label), ri)
            }.distinctBy { it.packageName }.toMutableList()

            val settingsIcon = AppIconMapper.getMapping(this, "org.nivut.app.settings", getString(R.string.ui_app_settings))
            val customSettingsIntent = Intent(this, NivutSettingsActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            lista.add(
                AppItem(
                    "org.nivut.app.settings",
                    getString(R.string.ui_app_settings),
                    customSettingsIntent,
                    settingsIcon,
                    null
                )
            )
            // Confined Google verification as its own entry.
            lista.add(GoogleVerifyTile.item(this))
            lista.sortedBy { NokiaIconSet.para(this, it.packageName, it.label).label.lowercase() }
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }
    }

    private fun actualizarFechaNokia() {
        nokiaFecha = try {
            SimpleDateFormat(
                android.text.format.DateFormat.getBestDateTimePattern(Locale.getDefault(), "EEEEdMMMM"),
                Locale.getDefault()
            ).format(Date()).replaceFirstChar { it.uppercase() }
        } catch (e: Exception) {
            ""
        }
    }

    private fun abrirSeleccionNokia() {
        val app = nokiaApps.getOrNull(nokiaSeleccion) ?: return
        try {
            startActivity(app.launchIntent.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    /**
     * Keypad-phone keys.
     *
     * Handled in `onKeyDown` rather than through Compose focus on purpose (see the header of
     * `NokiaKeypadScreen`). Note that d-pad movement does NOT wrap between pages by accident:
     * the selection is an absolute index over the full list, so moving down on the last row
     * naturally goes to the next page, and moving up on the first row does nothing instead of
     * jumping to the end. An unexpected page jump is what makes users lose their place.
     */
    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent?): Boolean {
        if (!nokiaKeypadMode) {
            return super.onKeyDown(keyCode, event)
        }
        val total = nokiaApps.size

        // Digits 1..9: direct shortcut to the cell at that position on the current page.
        if (keyCode in android.view.KeyEvent.KEYCODE_1..android.view.KeyEvent.KEYCODE_9) {
            if (!nokiaEnMenu) nokiaEnMenu = true
            val enPagina = keyCode - android.view.KeyEvent.KEYCODE_1
            val destino = (nokiaSeleccion / 9) * 9 + enPagina
            if (destino < total) {
                nokiaSeleccion = destino
                abrirSeleccionNokia()
            }
            return true
        }

        when (keyCode) {
            android.view.KeyEvent.KEYCODE_DPAD_CENTER,
            android.view.KeyEvent.KEYCODE_ENTER -> {
                if (nokiaEnMenu) abrirSeleccionNokia() else nokiaEnMenu = true
                return true
            }
            android.view.KeyEvent.KEYCODE_DPAD_UP -> {
                if (nokiaEnMenu && nokiaSeleccion - 3 >= 0) nokiaSeleccion -= 3
                return true
            }
            android.view.KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (nokiaEnMenu && nokiaSeleccion + 3 < total) nokiaSeleccion += 3
                else if (!nokiaEnMenu) nokiaEnMenu = true
                return true
            }
            android.view.KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (nokiaEnMenu && nokiaSeleccion > 0) nokiaSeleccion -= 1
                return true
            }
            android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (nokiaEnMenu && nokiaSeleccion + 1 < total) nokiaSeleccion += 1
                return true
            }
            android.view.KeyEvent.KEYCODE_SOFT_LEFT,
            android.view.KeyEvent.KEYCODE_MENU -> {
                if (nokiaEnMenu) abrirSeleccionNokia() else nokiaEnMenu = true
                return true
            }
            android.view.KeyEvent.KEYCODE_SOFT_RIGHT,
            android.view.KeyEvent.KEYCODE_BACK -> {
                // Back returns to home; on home it does nothing (the launcher is fixed).
                nokiaEnMenu = false
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    /**
     * Emergency gesture detection in the launcher.
     *
     * 1. 15 seconds held in the top-right corner (ACTIVE BY DEFAULT): in any mode (regular
     *    or keypad), opens LoginActivity so the administrator can always regain physical access.
     *
     * 2. 3 seconds held in the top-right corner (KEYPAD MODE WITH TOUCH OFF ONLY): when keypad
     *    mode is active and touch was disabled on purpose (`nokia_touch_enabled = false`),
     *    3 seconds is enough to avoid locking the device.
     *
     * Scope of the touch lock: it disables touch on THIS screen only, not system-wide. Android
     * gives no app (not even a Device Owner) a way to disable the digitizer globally. Combined
     * with kiosk (Lock Task), the device only opens whitelisted apps and the launcher ignores
     * finger input; they are meant to be used together.
     */
    override fun dispatchTouchEvent(ev: android.view.MotionEvent?): Boolean {
        if (ev == null) return super.dispatchTouchEvent(ev)

        val modoTeclas = nokiaKeypadMode
        val touchBloqueado = modoTeclas && !nokiaTouchEnabled

        val width = resources.displayMetrics.widthPixels
        val height = resources.displayMetrics.heightPixels
        val enEsquina = ev.x > width * 0.8f && ev.y < height * 0.15f
        val tiempoRequerido = if (touchBloqueado) 3000L else 15000L

        when (ev.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                if (enEsquina) {
                    toqueEsquinaDesde = android.os.SystemClock.elapsedRealtime()
                    emergencyHandler.removeCallbacks(openAdminRunnable)
                    emergencyHandler.postDelayed(openAdminRunnable, tiempoRequerido)
                } else {
                    toqueEsquinaDesde = 0L
                    emergencyHandler.removeCallbacks(openAdminRunnable)
                }
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                if (!enEsquina) {
                    toqueEsquinaDesde = 0L
                    emergencyHandler.removeCallbacks(openAdminRunnable)
                }
            }
            android.view.MotionEvent.ACTION_UP,
            android.view.MotionEvent.ACTION_CANCEL -> {
                emergencyHandler.removeCallbacks(openAdminRunnable)
                val duracion = if (toqueEsquinaDesde > 0L) {
                    android.os.SystemClock.elapsedRealtime() - toqueEsquinaDesde
                } else 0L
                toqueEsquinaDesde = 0L
                if (duracion >= tiempoRequerido) {
                    abrirAdminEmergencia()
                }
            }
        }

        return if (touchBloqueado) {
            true
        } else {
            super.dispatchTouchEvent(ev)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        refrescarModoNokia()
    }

    private fun refrescarModoNokia() {
        val prefsLauncher = org.nivut.app.util.PrefsHelper.getMdmPrefs(this)
        val nuevoModoNokia = prefsLauncher.getBoolean("nokia_keypad_mode", false)
        val nuevoTouchNokia = prefsLauncher.getBoolean("nokia_touch_enabled", true)
        val currentPkgVer = prefsLauncher.getLong("launcher_packages_version", 0L)
        val cambioModo = nuevoModoNokia != nokiaKeypadMode
        nokiaKeypadMode = nuevoModoNokia
        nokiaTouchEnabled = nuevoTouchNokia
        if (nuevoModoNokia) {
            actualizarFechaNokia()
        }
        if (currentPkgVer != launcherPackagesVersion || cambioModo || (nuevoModoNokia && nokiaApps.isEmpty())) {
            launcherPackagesVersion = currentPkgVer
            if (nuevoModoNokia) {
                actualizarFechaNokia()
                nokiaApps = cargarAppsNokia()
                if (nokiaSeleccion >= nokiaApps.size) {
                    nokiaSeleccion = (nokiaApps.size - 1).coerceAtLeast(0)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()

        // App invalidation and reactive refresh of keypad mode / touch
        refrescarModoNokia()

        // ── Real OS kiosk (Lock Task) ──
        //
        // With the switch on, this Activity pins itself: from then on the system ONLY allows
        // whitelisted packages to open (see PolicyManager.applyKioskLockTask), enforced by
        // Android rather than Nivut. Without it, the launcher's allowed-app list is only a UI
        // decision: a notification or deep link could open any app.
        //
        // It runs in onResume() rather than onCreate() on purpose: if the system unpins the
        // Activity for any reason (an update, a system fault), it re-pins itself on return.
        //
        // `lockTaskModeState` is checked first because `startLockTask()` while already pinned
        // throws on some versions.
        try {
            val pm = org.nivut.app.mdm.PolicyManager(this)
            if (pm.isKioskLockTaskEnabled() && !pm.isNivutSuspended()) {
                val am = getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
                val yaAnclada = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.lockTaskModeState != android.app.ActivityManager.LOCK_TASK_MODE_NONE
                } else {
                    @Suppress("DEPRECATION")
                    am.isInLockTaskMode
                }
                if (!yaAnclada) {
                    startLockTask()
                }
            }
        } catch (e: Exception) {
            // Never let this prevent the home screen from showing: a launcher that does not
            // start leaves an unusable device.
            e.printStackTrace()
        }

        // Register receivers
        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        registerReceiver(bluetoothReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))

        // Start clock updates
        startClockUpdates()
    }

    override fun onPause() {
        super.onPause()
        emergencyHandler.removeCallbacks(openAdminRunnable)
        toqueEsquinaDesde = 0L
        // Stop the clock timer to save resources while not visible
        clockTimer?.cancel()
        clockTimer = null

        try {
            unregisterReceiver(batteryReceiver)
        } catch (_: Exception) {}
        try {
            unregisterReceiver(bluetoothReceiver)
        } catch (_: Exception) {}
    }

    private fun updateTime() {
        val sdf = SimpleDateFormat("HH:mm", Locale.getDefault())
        currentTime = sdf.format(Date())
        if (nokiaKeypadMode) {
            actualizarFechaNokia()
        }
    }

    private fun startClockUpdates() {
        clockTimer?.cancel()
        clockTimer = Timer().also { timer ->
            timer.scheduleAtFixedRate(object : TimerTask() {
                override fun run() {
                    updateTime()
                }
            }, 0, 30_000L) // Every 30 seconds is enough for HH:mm
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun LauncherScreen(
    batteryPercent: Int,
    isBluetoothEnabled: Boolean,
    currentTime: String,
    packagesVersion: Long = 0L
) {
    val context = LocalContext.current
    val pm = context.packageManager
    val appController = remember { AppController(context) }

    // Load the visible app list (invalidated on package changes)
    val appsList = remember(packagesVersion) {
        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        @Suppress("DEPRECATION")
        val resolved = pm.queryIntentActivities(mainIntent, 0)

        // System packages that must not appear in the launcher
        val systemHiddenPackages = setOf(
            context.packageName,          // Nivut itself
            "com.android.settings",       // Native settings
            "com.android.systemui",
            "com.android.providers.telephony",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.android.phone",
            "com.google.android.gms",     // Google Play Services
            "com.google.android.gsf"      // Google Services Framework
        )

        val list = resolved.mapNotNull { resolveInfo ->
            val pkg = resolveInfo.activityInfo.packageName
            // Exclude system packages that are useless to the user
            if (pkg in systemHiddenPackages) {
                return@mapNotNull null
            }
            // Exclude apps hidden/suspended by the MDM
            try {
                if (appController.isAppHidden(pkg) || appController.isAppSuspended(pkg)) {
                    return@mapNotNull null
                }
            } catch (_: Exception) {}

            val label = resolveInfo.loadLabel(pm).toString()
            val kosherIcon = AppIconMapper.getMapping(context, pkg, label)
            val launchIntent = pm.getLaunchIntentForPackage(pkg) ?: return@mapNotNull null

            // Exclude PDF readers from the home screen (they only open when tapping a .pdf in Files)
            val pkgLower = pkg.lowercase()
            val labelLower = label.lowercase()
            if (kosherIcon.icon == Icons.Filled.PictureAsPdf || pkgLower.contains("pdf") || labelLower.contains("pdf")) {
                return@mapNotNull null
            }

            AppItem(pkg, kosherIcon.label, launchIntent, kosherIcon, resolveInfo)
        }.distinctBy { it.packageName }.toMutableList()

        // Append Nivut's own settings entry at the end
        val settingsIcon = AppIconMapper.getMapping(context, "org.nivut.app.settings", context.getString(R.string.ui_app_settings))
        val customSettingsIntent = Intent(context, NivutSettingsActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        list.add(
            AppItem(
                "org.nivut.app.settings",
                context.getString(R.string.ui_app_settings),
                customSettingsIntent,
                settingsIcon,
                null
            )
        )

        // Confined Google verification as its own icon in the kosher launcher grid.
        list.add(GoogleVerifyTile.item(context))

        // Sort by priority:
        // Group 1: Gallery, Files, Music, Recorder
        // Group 2: Calendar, Calculator, Clock, Notes
        // Group 3: all other apps
        // Group 4: Settings and Bluetooth (last)
        val group1Labels = listOf(R.string.ui_app_gallery, R.string.ui_app_files, R.string.ui_app_music, R.string.ui_app_recorder)
            .map { context.getString(it) }
        val group2Labels = listOf(R.string.ui_app_calendar, R.string.ui_app_calculator, R.string.ui_app_clock, R.string.ui_app_notes)
            .map { context.getString(it) }
        fun getAppSortingWeight(item: AppItem): Int {
            val lbl = item.label
            val pkg = item.packageName.lowercase()
            if (pkg == "org.nivut.app.settings" || lbl == context.getString(R.string.ui_app_settings) || 
                pkg.contains("bluetooth") || lbl.lowercase().contains("bluetooth")) {
                return 4
            }
            if (item.packageName == GoogleVerifyTile.PACKAGE) {
                return 2
            }
            if (lbl in group1Labels) {
                return 1
            }
            if (lbl in group2Labels) {
                return 2
            }
            return 3
        }

        list.sortWith(Comparator { a, b ->
            val wA = getAppSortingWeight(a)
            val wB = getAppSortingWeight(b)
            if (wA != wB) {
                wA.compareTo(wB)
            } else {
                a.label.compareTo(b.label, ignoreCase = true)
            }
        })
        list

    }

    val itemsPerPage = 4
    val pagesCount = remember(appsList) {
        maxOf(1, (appsList.size + itemsPerPage - 1) / itemsPerPage)
    }
    val pagerState = rememberPagerState(pageCount = { pagesCount })

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(
                androidx.compose.ui.graphics.Brush.verticalGradient(
                    colors = listOf(
                        mikudColors().surfaceSub, // Dark bluish slate
                        mikudColors().bg  // Slate black
                    )
                )
            )
    ) {
        // ─── Custom status bar ───
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(36.dp)
                .background(mikudColors().surface) // Translucent overlay
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = currentTime,
                color = mikudColors().ink,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold
            )

            Row(verticalAlignment = Alignment.CenterVertically) {
                if (isBluetoothEnabled) {
                    Icon(
                        imageVector = Icons.Filled.Bluetooth,
                        contentDescription = null,
                        tint = mikudColors().acc,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                }
                Text(
                    text = "$batteryPercent%",
                    color = mikudColors().ink,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
                Spacer(modifier = Modifier.width(4.dp))
                // Battery graphic indicator
                Box(
                    modifier = Modifier
                        .size(width = 20.dp, height = 10.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(mikudColors().surfaceSub)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(batteryPercent / 100f)
                            .background(
                                when {
                                    batteryPercent > 50 -> mikudColors().ok
                                    batteryPercent > 20 -> mikudColors().warn
                                    else -> mikudColors().danger
                                }
                            )
                    )
                }
            }
        }

        // ─── App grid ───
        if (appsList.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Text(stringResource(R.string.ui_launcher_no_apps), color = mikudColors().muted, fontSize = 14.sp)
            }
        } else {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize()
                ) { pageIndex ->
                    val startIdx = pageIndex * itemsPerPage
                    val pageItems = appsList.subList(
                        startIdx.coerceAtMost(appsList.size),
                        (startIdx + itemsPerPage).coerceAtMost(appsList.size)
                    )

                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(vertical = 16.dp),
                        verticalArrangement = Arrangement.SpaceEvenly
                    ) {
                        for (row in 0..1) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceEvenly
                            ) {
                                for (col in 0..1) {
                                    val index = row * 2 + col
                                    if (index < pageItems.size) {
                                        AppLauncherItem(app = pageItems[index])
                                    } else {
                                        // Empty spacer to keep the grid symmetric
                                        Spacer(modifier = Modifier.size(width = 110.dp, height = 110.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // ─── Page indicator ───
        if (pagesCount > 1) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                repeat(pagesCount) { i ->
                    val active = pagerState.currentPage == i
                    Box(
                        modifier = Modifier
                            .size(if (active) 8.dp else 6.dp)
                            .clip(CircleShape)
                            .background(if (active) mikudColors().acc else mikudColors().muted)
                    )
                    if (i < pagesCount - 1) {
                        Spacer(modifier = Modifier.width(6.dp))
                    }
                }
            }
        }
    }
}

@Composable
fun AppLauncherItem(app: AppItem) {
    val context = LocalContext.current
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .width(110.dp)
            .clickable {
                try {
                    context.startActivity(app.launchIntent)
                } catch (e: Exception) {
                    Toast
                        .makeText(context, context.getString(R.string.ui_launcher_open_error, app.label), Toast.LENGTH_SHORT)
                        .show()
                }
            }
            .padding(vertical = 4.dp)
    ) {
        Card(
            modifier = Modifier.size(72.dp),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = Color.Transparent)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        brush = Brush.verticalGradient(
                            colors = listOf(
                                app.kosherIcon.gradientStart,
                                app.kosherIcon.gradientEnd
                            )
                        )
                    ),
                contentAlignment = Alignment.Center
            ) {
                if (app.kosherIcon.isCustom) {
                    // Minimal vector icon
                    Icon(
                        imageVector = app.kosherIcon.icon,
                        contentDescription = app.label,
                        tint = mikudColors().ink,
                        modifier = Modifier.size(36.dp)
                    )
                } else {
                    // App's native icon (unmapped apps)
                    val pm = context.packageManager
                    val iconBitmap = remember(app.packageName) {
                        try {
                            app.resolveInfo?.loadIcon(pm)?.toBitmap()
                        } catch (_: Exception) {
                            null
                        }
                    }
                    if (iconBitmap != null) {
                        Image(
                            bitmap = iconBitmap.asImageBitmap(),
                            contentDescription = app.label,
                            modifier = Modifier.size(38.dp)
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Filled.Android,
                            contentDescription = app.label,
                            tint = mikudColors().ink,
                            modifier = Modifier.size(36.dp)
                        )
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = app.label,
            color = mikudColors().ink,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp)
        )
    }
}

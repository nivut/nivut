package org.nivut.app.ui.emergency

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.res.stringResource
import org.nivut.app.R
import org.nivut.app.mdm.PolicyManager
import org.nivut.app.service.NivutAccessibilityService
import kotlinx.coroutines.delay
import androidx.lifecycle.repeatOnLifecycle

class BlockAccessibilityActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        org.nivut.app.diag.DiagLog.firstEntry("screen BlockAccessibilityActivity")

        // Prevent screenshots and screen recording
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)

        // Block the back button
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Do nothing: leaving is not allowed
            }
        })

        setContent {
            BlockAccessibilityScreen()
        }
    }
}

@Composable
fun BlockAccessibilityScreen() {
    val context = LocalContext.current
    val alertDarkRed = Color(0xFF7B241C)
    val accentYellow = Color(0xFFF1C40F)
    var isZombie by remember { mutableStateOf(org.nivut.app.util.AccessibilityEnforcer.isZombie(context)) }

    // Check that the service is really running (Settings.Secure + live process/instance)
    fun isAccessibilityServiceEnabled(context: Context): Boolean {
        return try {
            org.nivut.app.util.AccessibilityEnforcer.isServiceRunning(context)
        } catch (_: Exception) {
            val enabledServices = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: ""
            val shortId = "org.nivut.app/.service.NivutAccessibilityService"
            val longId = "org.nivut.app/org.nivut.app.service.NivutAccessibilityService"
            enabledServices.contains(shortId) || enabledServices.contains(longId)
        }
    }

    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (true) {
                if (isAccessibilityServiceEnabled(context)) {
                    val policyManager = PolicyManager(context)
                    val prefs = org.nivut.app.util.PrefsHelper.getMdmPrefs(context)
                    // Restore browsers only if the watchdog suspended them
                    if (prefs.getBoolean("browsers_suspended_by_watchdog", false)) {
                        policyManager.setBrowsersSuspended(false)
                        prefs.edit().remove("browsers_suspended_by_watchdog").apply()
                    }
                    Toast.makeText(context, context.getString(R.string.ui_block_acc_enabled), Toast.LENGTH_SHORT).show()
                    (context as? Activity)?.finish()
                } else {
                    isZombie = org.nivut.app.util.AccessibilityEnforcer.isZombie(context)
                }
                delay(1000L)
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(alertDarkRed)
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = stringResource(if (isZombie) R.string.ui_block_acc_zombie_title else R.string.ui_block_acc_title).uppercase(),
            color = accentYellow,
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )
        
        Spacer(modifier = Modifier.height(20.dp))
        
        Text(
            text = stringResource(if (isZombie) R.string.ui_block_acc_zombie_desc else R.string.ui_block_acc_desc),
            color = Color.White,
            fontSize = 15.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 8.dp)
        )
        
        Spacer(modifier = Modifier.height(32.dp))
        
        Button(
            onClick = {
                // Pause the re-launch of this screen for 60 seconds so the user can navigate Settings
                org.nivut.app.service.WatchdogForegroundService.temporaryPauseUntil = 
                    android.os.SystemClock.elapsedRealtime() + 60 * 1000L
                try {
                    val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                } catch (e: Exception) {
                    e.printStackTrace()
                    Toast.makeText(context, context.getString(R.string.ui_open_settings_error), Toast.LENGTH_SHORT).show()
                }
            },
            colors = ButtonDefaults.buttonColors(
                containerColor = accentYellow,
                contentColor = alertDarkRed
            ),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
        ) {
            Text(
                text = stringResource(R.string.ui_block_acc_btn).uppercase(),
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold
            )
        }

        Spacer(modifier = Modifier.height(16.dp))

        // Emergency call button: this screen blocks the Back button and relaunches itself every
        // 15s while Accessibility is off, so it needs a real way out to call emergency services.
        TextButton(
            onClick = {
                try {
                    val dialIntent = Intent(Intent.ACTION_DIAL).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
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
    }
}

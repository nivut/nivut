package org.nivut.app.ui.dashboard

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import org.nivut.app.ui.theme.mikudColors
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.nivut.app.R
import org.nivut.app.ui.ltr
import org.nivut.app.mdm.EnrollmentProfiles
import org.nivut.app.mdm.GracePeriodManager
import org.nivut.app.mdm.IsraeliAppCatalog
import org.nivut.app.mdm.PolicyManager
import org.nivut.app.mdm.ProfileNotifier
import org.nivut.app.security.LockoutStatus
import org.nivut.app.security.PinGatePolicy
import org.nivut.app.security.PinManager
import org.nivut.app.security.SessionManager


/**
 * Dialog that asks for the PIN again for a specific action, even when the admin panel is
 * already open (see [PinGatePolicy]). Uses the same attempt counter as the login: when it
 * runs out, the session and the panel are closed.
 */
@Composable
fun PinConfirmDialog(message: String, onDismiss: () -> Unit, onConfirmed: () -> Unit) {
    val context = LocalContext.current
    var pin by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = mikudColors().surface,
        title = { Text(stringResource(R.string.pin_dialog_title), color = mikudColors().acc, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(message, color = mikudColors().ink, fontSize = 13.sp)
                OutlinedTextField(
                    value = pin,
                    onValueChange = { pin = it; error = "" },
                    label = { Text(stringResource(R.string.pin_dialog_label)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
                if (error.isNotEmpty()) Text(error, color = Color.Red, fontSize = 12.sp)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (PinManager.verifyPin(context, pin)) {
                    PinManager.resetAttempts(context)
                    pin = ""
                    onConfirmed()
                } else {
                    pin = ""
                    when (val st = PinManager.recordFailedAttempt(context)) {
                        is LockoutStatus.LockedOut -> {
                            Toast.makeText(context, context.getString(R.string.pin_dialog_locked), Toast.LENGTH_LONG).show()
                            SessionManager.closeSession()
                            (context as? Activity)?.finish()
                        }
                        is LockoutStatus.Warning -> {
                            error = context.getString(R.string.pin_dialog_wrong, st.remainingAttempts)
                        }
                    }
                }
            }) { Text(stringResource(R.string.pin_dialog_confirm), color = mikudColors().ok, fontWeight = FontWeight.Bold) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.pin_dialog_cancel), color = mikudColors().muted) }
        }
    )
}

/** Action waiting for a PIN: the text to show and what to do once confirmed. */
private class PendingPin(val message: String, val action: () -> Unit)

/**
 * Profiles card: Profile 1 / Profile 2, setup (grace) period status with an "end now"
 * button, the Profile 2 internet list with Israeli app suggestions, and the APK PIN switch.
 * Anything that changes behavior asks for the PIN on the spot.
 */
@Composable
fun MasterProfilesCard(policyManager: PolicyManager, onApplied: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var tick by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<PendingPin?>(null) }
    var showEndGraceChooser by remember { mutableStateOf(false) }

    val appliedId = remember(tick) { EnrollmentProfiles.canonicalId(policyManager.getAppliedMasterProfileId()) }
    val graceActive = remember(tick) { GracePeriodManager.isActive(context) }
    val graceRemaining = remember(tick) { GracePeriodManager.remainingMs(context) }
    val graceTarget = remember(tick) {
        if (GracePeriodManager.isTargetChosen(context)) GracePeriodManager.targetProfile(context) else null
    }
    val choicePending = remember(tick) { GracePeriodManager.isChoicePending(context) }
    val installPinRequired = remember(tick) { policyManager.isOfflineInstallPinRequired() }

    fun requirePin(action: PinGatePolicy.Action, message: String, block: () -> Unit) {
        val needs = PinGatePolicy.requiresPin(action, installPinRequired, graceActive)
        if (needs) pending = PendingPin(message, block) else block()
    }

    fun applyProfile(id: String) {
        busy = true
        scope.launch {
            val ok = withContext(Dispatchers.IO) { policyManager.applyMasterProfile(id) }
            busy = false
            tick++
            if (ok) {
                onApplied()
                Toast.makeText(
                    context,
                    context.getString(R.string.profiles_applied_toast, EnrollmentProfiles.presetNameFor(id)),
                    Toast.LENGTH_LONG
                ).show()
            } else {
                Toast.makeText(context, context.getString(R.string.profiles_apply_failed), Toast.LENGTH_LONG).show()
            }
        }
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = mikudColors().surface),
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.profiles_card_title), color = mikudColors().acc, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            Text(stringResource(R.string.profiles_card_subtitle), color = mikudColors().muted, fontSize = 12.sp)
            Text(stringResource(R.string.ui_profiles_explain), color = mikudColors().muted, fontSize = 12.sp)

            if (choicePending) {
                Banner(stringResource(R.string.profiles_choice_pending), mikudColors().warn)
            }
            if (graceActive) {
                Banner(
                    stringResource(R.string.grace_active, ProfileNotifier.formatRemaining(graceRemaining)),
                    mikudColors().acc
                )
                OutlinedButton(
                    onClick = {
                        requirePin(PinGatePolicy.Action.END_GRACE_NOW, context.getString(R.string.grace_end_now)) {
                            showEndGraceChooser = true
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth()
                ) { Text(stringResource(R.string.grace_end_now), color = mikudColors().acc, fontSize = 13.sp) }
            }

            EnrollmentProfiles.SELECTABLE.forEach { profile ->
                val isApplied = !graceActive && profile.id == appliedId
                val isTarget = graceActive && profile.id == graceTarget
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (isApplied || isTarget) mikudColors().ok.copy(alpha = 0.16f) else mikudColors().surface)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(profile.label, color = mikudColors().ink, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    if (isApplied) Text(stringResource(R.string.profiles_applied), color = mikudColors().ok, fontSize = 11.sp)
                    if (isTarget) Text(stringResource(R.string.profiles_chosen_for_grace), color = mikudColors().ok, fontSize = 11.sp)
                    Text(profile.summary, color = mikudColors().muted, fontSize = 12.sp)
                    profile.warning?.let { Text("⚠️ $it", color = mikudColors().acc, fontSize = 11.sp) }
                    Button(
                        onClick = {
                            val msg = profile.label
                            requirePin(PinGatePolicy.Action.CHOOSE_PROFILE, msg) {
                                if (graceActive) {
                                    // During the setup period: remember the choice for when it ends.
                                    GracePeriodManager.chooseTarget(context, profile.id)
                                    tick++
                                    Toast.makeText(
                                        context,
                                        context.getString(R.string.grace_choose_target_toast, profile.label),
                                        Toast.LENGTH_LONG
                                    ).show()
                                } else {
                                    applyProfile(profile.id)
                                }
                            }
                        },
                        enabled = !busy && !isApplied,
                        colors = ButtonDefaults.buttonColors(containerColor = mikudColors().ok),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            stringResource(if (graceActive) R.string.profiles_choose else R.string.profiles_apply_now),
                            color = mikudColors().ink, fontWeight = FontWeight.Bold, fontSize = 13.sp
                        )
                    }
                }
            }

            InternetAllowlistSection(
                policyManager = policyManager,
                profileUsesList = graceActive || appliedId == EnrollmentProfiles.PROFILE_SELECTED_APPS ||
                    graceTarget == EnrollmentProfiles.PROFILE_SELECTED_APPS,
                tick = tick,
                onChanged = { tick++ },
                requirePin = { action, msg, block -> requirePin(action, msg, block) }
            )

            // "Ask for PIN to install offline APKs" switch (PIN protected).
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(mikudColors().surface)
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.install_pin_switch_title),
                        color = mikudColors().ink, fontWeight = FontWeight.Bold, fontSize = 13.sp,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(
                        checked = installPinRequired,
                        enabled = !busy,
                        onCheckedChange = { wanted ->
                            requirePin(
                                PinGatePolicy.Action.TOGGLE_INSTALL_PIN_SWITCH,
                                context.getString(R.string.install_pin_switch_title)
                            ) {
                                scope.launch {
                                    withContext(Dispatchers.IO) { policyManager.setOfflineInstallPinRequired(wanted) }
                                    tick++
                                }
                            }
                        }
                    )
                }
                Text(
                    stringResource(if (installPinRequired) R.string.install_pin_switch_on else R.string.install_pin_switch_off),
                    color = mikudColors().muted, fontSize = 11.sp
                )
                if (graceActive) {
                    Text(stringResource(R.string.install_pin_switch_grace), color = mikudColors().acc, fontSize = 11.sp)
                }
            }
        }
    }

    pending?.let { p ->
        PinConfirmDialog(
            message = p.message,
            onDismiss = { pending = null },
            onConfirmed = {
                pending = null
                p.action()
            }
        )
    }

    if (showEndGraceChooser) {
        AlertDialog(
            onDismissRequest = { showEndGraceChooser = false },
            containerColor = mikudColors().surface,
            title = { Text(stringResource(R.string.grace_end_now_dialog_title), color = mikudColors().acc, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.grace_end_now_dialog_text), color = mikudColors().ink, fontSize = 13.sp)
                    EnrollmentProfiles.SELECTABLE.forEach { profile ->
                        Button(
                            onClick = {
                                showEndGraceChooser = false
                                // applyMasterProfile cancels the setup period before applying.
                                applyProfile(profile.id)
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = mikudColors().ok),
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(profile.label, color = mikudColors().ink, fontSize = 13.sp) }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showEndGraceChooser = false }) {
                    Text(stringResource(R.string.pin_dialog_cancel), color = mikudColors().muted)
                }
            }
        )
    }
}

@Composable
private fun Banner(text: String, color: Color) {
    Text(
        text,
        color = mikudColors().ink,
        fontSize = 12.sp,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(color.copy(alpha = 0.18f))
            .padding(10.dp)
    )
}

private data class InstalledApp(val packageName: String, val label: String)

private fun launchableApps(context: Context): List<InstalledApp> = try {
    val pm = context.packageManager
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    @Suppress("DEPRECATION")
    pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        .map { InstalledApp(it.activityInfo.packageName, it.loadLabel(pm).toString()) }
        .distinctBy { it.packageName }
        .sortedBy { it.label.lowercase() }
} catch (_: Exception) {
    emptyList()
}

private fun isInstalled(context: Context, pkg: String): Boolean = try {
    context.packageManager.getApplicationInfo(pkg, 0)
    true
} catch (_: Exception) {
    false
}

private fun labelOf(context: Context, pkg: String): String = try {
    val pm = context.packageManager
    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
} catch (_: Exception) {
    IsraeliAppCatalog.byPackage(pkg)?.label ?: pkg
}

@Composable
private fun InternetAllowlistSection(
    policyManager: PolicyManager,
    profileUsesList: Boolean,
    tick: Int,
    onChanged: () -> Unit,
    requirePin: (PinGatePolicy.Action, String, () -> Unit) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val list = remember(tick) { policyManager.getInternetAllowedApps().toList() }
    var showPicker by remember { mutableStateOf(false) }

    fun add(pkg: String) {
        val label = labelOf(context, pkg)
        requirePin(PinGatePolicy.Action.ADD_INTERNET_APP, "+ $label") {
            scope.launch {
                val ok = withContext(Dispatchers.IO) { policyManager.addInternetAllowedApp(pkg) }
                onChanged()
                Toast.makeText(
                    context,
                    if (ok) context.getString(R.string.internet_list_added, label)
                    else context.getString(R.string.internet_list_forbidden),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(mikudColors().surface)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(stringResource(R.string.internet_list_title), color = mikudColors().ink, fontWeight = FontWeight.Bold, fontSize = 14.sp)
        Text(stringResource(R.string.internet_list_subtitle), color = mikudColors().muted, fontSize = 11.sp)
        Text(
            stringResource(R.string.internet_list_filter_warning),
            color = mikudColors().warn,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(6.dp))
                .background(mikudColors().warnSoft)
                .padding(8.dp)
        )
        if (!profileUsesList) {
            Text(stringResource(R.string.internet_list_inactive), color = mikudColors().acc, fontSize = 11.sp)
        }
        if (list.isEmpty()) {
            Text(stringResource(R.string.internet_list_empty), color = mikudColors().muted, fontSize = 12.sp)
        }
        list.forEach { pkg ->
            val label = labelOf(context, pkg)
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(label, color = mikudColors().ink, fontSize = 13.sp)
                    Text(pkg.ltr(), color = mikudColors().muted, fontSize = 10.sp)
                }
                TextButton(onClick = {
                    requirePin(PinGatePolicy.Action.REMOVE_INTERNET_APP, "− $label") {
                        scope.launch {
                            withContext(Dispatchers.IO) { policyManager.removeInternetAllowedApp(pkg) }
                            onChanged()
                            Toast.makeText(context, context.getString(R.string.internet_list_removed, label), Toast.LENGTH_SHORT).show()
                        }
                    }
                }) { Text(stringResource(R.string.internet_list_remove), color = mikudColors().danger, fontSize = 12.sp) }
            }
        }
        OutlinedButton(onClick = { showPicker = true }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.internet_list_add_installed), color = mikudColors().acc, fontSize = 13.sp)
        }

        Text(stringResource(R.string.internet_list_suggestions), color = mikudColors().acc, fontWeight = FontWeight.Bold, fontSize = 12.sp)
        IsraeliAppCatalog.notYetIn(list).forEach { s ->
            val installed = remember(s.packageName, tick) { isInstalled(context, s.packageName) }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(6.dp))
                    .clickable { add(s.packageName) }
                    .padding(vertical = 6.dp, horizontal = 4.dp)
            ) {
                Text("+ ${s.label}", color = mikudColors().ink, fontSize = 13.sp, modifier = Modifier.weight(1f))
                if (!installed) {
                    Text(stringResource(R.string.internet_list_not_installed), color = mikudColors().muted, fontSize = 10.sp)
                }
            }
        }
    }

    if (showPicker) {
        var query by remember { mutableStateOf("") }
        val apps = remember { launchableApps(context).filter { policyManager.canHaveInternet(it.packageName) } }
        AlertDialog(
            onDismissRequest = { showPicker = false },
            containerColor = mikudColors().surface,
            title = { Text(stringResource(R.string.internet_list_pick_title), color = mikudColors().acc, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        label = { Text(stringResource(R.string.internet_list_search)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    val q = query.trim().lowercase()
                    val filtered = apps.filter {
                        it.packageName !in list &&
                            (q.isEmpty() || it.label.lowercase().contains(q) || it.packageName.contains(q))
                    }
                    LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
                        items(filtered, key = { it.packageName }) { app ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        showPicker = false
                                        add(app.packageName)
                                    }
                                    .padding(vertical = 8.dp)
                            ) {
                                Text(app.label, color = mikudColors().ink, fontSize = 13.sp)
                                Text(app.packageName.ltr(), color = mikudColors().muted, fontSize = 10.sp)
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showPicker = false }) {
                    Text(stringResource(R.string.pin_dialog_cancel), color = mikudColors().muted)
                }
            }
        )
    }
}

package org.nivut.app.ui.dashboard

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import org.nivut.app.ui.theme.mikudColors
import androidx.compose.ui.res.stringResource
import org.nivut.app.R
import org.nivut.app.ui.ltr
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import org.nivut.app.dns.DomainSafety
import org.nivut.app.mdm.AppController
import org.nivut.app.mdm.WhitelistBackupStore
import org.nivut.app.mdm.WhitelistCatalogIo
import org.nivut.app.mdm.WhitelistCatalogIo.DeviceWhitelistCatalog
import org.nivut.app.mdm.WhitelistCatalogIo.WhitelistAppEntry
import org.nivut.app.mdm.WhitelistManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Per-device "Whitelist" tab. Only visible when whitelist mode is turned on from Home.
 */
@Composable
fun WhitelistTabContent(
    context: android.content.Context,
    onDisableWhitelist: () -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    val wl = remember { WhitelistManager(context) }
    val backupStore = remember { WhitelistBackupStore(context) }

    var simulation by remember { mutableStateOf(wl.isSimulation()) }
    var sharedCdn by remember { mutableStateOf(wl.isSharedCdnAllowed()) }
    var catalog by remember { mutableStateOf(wl.getDeviceCatalog()) }
    var hasCustomCatalog by remember { mutableStateOf(wl.hasSavedDeviceCatalog()) }
    var domainCount by remember { mutableIntStateOf(wl.ruleCount()) }
    var audit by remember { mutableStateOf(WhitelistManager.auditSnapshot()) }

    var innerTab by remember { mutableIntStateOf(0) } // 0 = Apps, 1 = Phone, 2 = Blocked
    var searchQuery by remember { mutableStateOf("") }
    var appFilter by remember { mutableStateOf("all") } // all | enabled | disabled | blocked | noweb | installed
    var expandedApps by remember { mutableStateOf(setOf<String>()) }

    var globalAllowSearch by remember { mutableStateOf("") }
    var globalBlockSearch by remember { mutableStateOf("") }
    var globalAllowInput by remember { mutableStateOf("") }
    var globalBlockInput by remember { mutableStateOf("") }
    var auditSearch by remember { mutableStateOf("") }

    var editingApp by remember { mutableStateOf<WhitelistAppEntry?>(null) }
    var isCreatingApp by remember { mutableStateOf(false) }
    var showBackupsDialog by remember { mutableStateOf(false) }
    var confirmStrictDialog by remember { mutableStateOf(false) }
    var confirmResetDialog by remember { mutableStateOf(false) }
    var confirmDisableDialog by remember { mutableStateOf(false) }
    var auditPickAppDomain by remember { mutableStateOf<String?>(null) }
    var pendingCatalogImport by remember { mutableStateOf<WhitelistCatalogIo.CatalogParseResult?>(null) }
    var pendingListImport by remember { mutableStateOf<Pair<Boolean, WhitelistCatalogIo.DomainListParseResult>?>(null) }

    val navyDark = mikudColors().bg
    val navyMedium = mikudColors().surface
    val accentOrange = mikudColors().acc
    val greenOk = mikudColors().ok
    val redBad = mikudColors().danger

    val installedApps = remember {
        try {
            AppController(context).getUserApps(loadIcon = false)
                .sortedBy { it.label.lowercase(Locale.ROOT) }
        } catch (_: Exception) {
            emptyList()
        }
    }
    val installedPkgs = remember(installedApps) { installedApps.map { it.packageName }.toSet() }

    fun refreshLocalState() {
        catalog = wl.getDeviceCatalog()
        hasCustomCatalog = wl.hasSavedDeviceCatalog()
        domainCount = wl.ruleCount()
        simulation = wl.isSimulation()
        sharedCdn = wl.isSharedCdnAllowed()
        audit = WhitelistManager.auditSnapshot()
    }

    fun persistCatalog(next: DeviceWhitelistCatalog, reason: String, toastMsg: String) {
        scope.launch {
            withContext(Dispatchers.IO) {
                wl.saveDeviceCatalog(next, reason = reason, createBackup = true)
            }
            refreshLocalState()
            Toast.makeText(context, toastMsg, Toast.LENGTH_SHORT).show()
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                audit = WhitelistManager.auditSnapshot()
                delay(3000)
            }
        }
    }

    fun readUriText(uri: Uri): String {
        val name = uri.toString().lowercase(Locale.ROOT)
        val mime = context.contentResolver.getType(uri)?.lowercase(Locale.ROOT) ?: ""
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)
        val isDocx = name.endsWith(".docx") || mime.contains("wordprocessingml") ||
            (bytes.size >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte())
        return if (isDocx) WhitelistCatalogIo.extractTextFromDocx(bytes) else bytes.toString(Charsets.UTF_8)
    }

    // SAF launchers (set isLaunchingInternalFlow = true before opening so the session is not closed)
    val importCatalogLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        DashboardActivity.isLaunchingInternalFlow = false
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    WhitelistCatalogIo.parseCatalogText(readUriText(uri))
                } catch (e: Exception) {
                    WhitelistCatalogIo.CatalogParseResult(false, null, error = e.message ?: context.getString(R.string.ui_wl_read_file_error))
                }
            }
            if (!res.ok || res.catalog == null) {
                Toast.makeText(context, res.error ?: context.getString(R.string.ui_wl_read_catalog_failed), Toast.LENGTH_LONG).show()
            } else {
                pendingCatalogImport = res
            }
        }
    }

    val exportCatalogLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        DashboardActivity.isLaunchingInternalFlow = false
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                try {
                    val txt = WhitelistCatalogIo.formatCatalogText(catalog, reason = "Exported from Nivut")
                    context.contentResolver.openOutputStream(uri)?.use { it.write(txt.toByteArray(Charsets.UTF_8)) }
                    true
                } catch (_: Exception) {
                    false
                }
            }
            Toast.makeText(context, if (ok) context.getString(R.string.ui_wl_catalog_downloaded) else context.getString(R.string.ui_wl_save_file_error), Toast.LENGTH_SHORT).show()
        }
    }

    val importGlobalAllowLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        DashboardActivity.isLaunchingInternalFlow = false
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    WhitelistCatalogIo.parseDomainListText(readUriText(uri), isAllow = true)
                } catch (e: Exception) {
                    null
                }
            }
            if (res == null) {
                Toast.makeText(context, context.getString(R.string.ui_wl_read_file_failed), Toast.LENGTH_LONG).show()
            } else {
                pendingListImport = true to res
            }
        }
    }

    val importGlobalBlockLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        DashboardActivity.isLaunchingInternalFlow = false
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    WhitelistCatalogIo.parseDomainListText(readUriText(uri), isAllow = false)
                } catch (e: Exception) {
                    null
                }
            }
            if (res == null) {
                Toast.makeText(context, context.getString(R.string.ui_wl_read_file_failed), Toast.LENGTH_LONG).show()
            } else {
                pendingListImport = false to res
            }
        }
    }

    val exportGlobalAllowLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        DashboardActivity.isLaunchingInternalFlow = false
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            withContext(Dispatchers.IO) {
                val txt = WhitelistCatalogIo.formatDomainListText(catalog.globalAllow, "Allowed for the whole phone")
                context.contentResolver.openOutputStream(uri)?.use { it.write(txt.toByteArray(Charsets.UTF_8)) }
            }
            Toast.makeText(context, context.getString(R.string.ui_wl_list_exported), Toast.LENGTH_SHORT).show()
        }
    }

    val exportGlobalBlockLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        DashboardActivity.isLaunchingInternalFlow = false
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            withContext(Dispatchers.IO) {
                val txt = WhitelistCatalogIo.formatDomainListText(catalog.globalBlock, "Blocked for the whole phone")
                context.contentResolver.openOutputStream(uri)?.use { it.write(txt.toByteArray(Charsets.UTF_8)) }
            }
            Toast.makeText(context, context.getString(R.string.ui_wl_list_exported), Toast.LENGTH_SHORT).show()
        }
    }

    // ── Confirmation / editing dialogs ──

    if (confirmStrictDialog) {
        AlertDialog(
            onDismissRequest = { confirmStrictDialog = false },
            containerColor = navyMedium,
            title = { Text(stringResource(R.string.ui_wl_strict_title), color = accentOrange, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    stringResource(R.string.ui_wl_strict_text) + "\n\n" +
                        if (audit.isEmpty()) stringResource(R.string.ui_wl_strict_no_audit)
                        else stringResource(R.string.ui_wl_strict_audit, audit.size),
                    color = mikudColors().ink,
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirmStrictDialog = false
                        simulation = false
                        wl.setSimulation(false)
                        domainCount = wl.ruleCount()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = redBad, contentColor = navyDark)
                ) { Text(stringResource(R.string.ui_wl_strict_confirm), fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { confirmStrictDialog = false }) { Text(stringResource(R.string.ui_cancel), color = mikudColors().muted) }
            }
        )
    }

    if (confirmDisableDialog) {
        AlertDialog(
            onDismissRequest = { confirmDisableDialog = false },
            containerColor = navyMedium,
            title = { Text(stringResource(R.string.ui_wl_off_title), color = accentOrange, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    stringResource(R.string.ui_wl_off_text),
                    color = mikudColors().ink,
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirmDisableDialog = false
                        onDisableWhitelist()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = accentOrange, contentColor = navyDark)
                ) { Text(stringResource(R.string.ui_wl_off_confirm), fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDisableDialog = false }) { Text(stringResource(R.string.ui_cancel), color = mikudColors().muted) }
            }
        )
    }

    if (confirmResetDialog) {
        AlertDialog(
            onDismissRequest = { confirmResetDialog = false },
            containerColor = navyMedium,
            title = { Text(stringResource(R.string.ui_wl_reset_title), color = accentOrange, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    stringResource(R.string.ui_wl_reset_text),
                    color = mikudColors().ink,
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirmResetDialog = false
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                wl.resetDeviceCatalogToDefault()
                            }
                            refreshLocalState()
                            Toast.makeText(context, context.getString(R.string.ui_wl_reset_done), Toast.LENGTH_SHORT).show()
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = accentOrange, contentColor = navyDark)
                ) { Text(stringResource(R.string.ui_wl_reset_confirm), fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { confirmResetDialog = false }) { Text(stringResource(R.string.ui_cancel), color = mikudColors().muted) }
            }
        )
    }

    pendingCatalogImport?.let { imp ->
        val c = imp.catalog!!
        val st = WhitelistCatalogIo.stats(c)
        AlertDialog(
            onDismissRequest = { pendingCatalogImport = null },
            containerColor = navyMedium,
            title = { Text(stringResource(R.string.ui_wl_import_title), color = accentOrange, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        stringResource(
                            R.string.ui_wl_import_text,
                            st.appCount, st.appAllow, st.appBlock, st.globalAllow, st.globalBlock
                        ),
                        color = mikudColors().ink,
                        fontSize = 13.sp
                    )
                    if (imp.warnings.isNotEmpty()) {
                        Text(
                            stringResource(R.string.ui_wl_import_warnings, imp.warnings.size, imp.warnings.take(4).joinToString(", ")),
                            color = mikudColors().warn,
                            fontSize = 11.sp
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingCatalogImport = null
                        persistCatalog(c, "import_txt_docx", context.getString(R.string.ui_wl_import_done))
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = accentOrange, contentColor = navyDark)
                ) { Text(stringResource(R.string.ui_replace), fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { pendingCatalogImport = null }) { Text(stringResource(R.string.ui_cancel), color = mikudColors().muted) }
            }
        )
    }

    pendingListImport?.let { (isAllow, res) ->
        AlertDialog(
            onDismissRequest = { pendingListImport = null },
            containerColor = navyMedium,
            title = {
                Text(
                    stringResource(if (isAllow) R.string.ui_wl_replace_allowed_title else R.string.ui_wl_replace_blocked_title),
                    color = accentOrange,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        stringResource(R.string.ui_wl_replace_text, res.domains.size),
                        color = mikudColors().ink,
                        fontSize = 13.sp
                    )
                    if (res.rejected.isNotEmpty()) {
                        Text(
                            stringResource(R.string.ui_wl_replace_rejected, res.rejected.size, res.rejected.take(4).joinToString { "${it.first} (${it.second})" }),
                            color = mikudColors().warn,
                            fontSize = 11.sp
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingListImport = null
                        val next = if (isAllow) catalog.copy(globalAllow = res.domains) else catalog.copy(globalBlock = res.domains)
                        persistCatalog(next, if (isAllow) "import_global_allow" else "import_global_block", context.getString(R.string.ui_wl_list_replaced))
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = accentOrange, contentColor = navyDark)
                ) { Text(stringResource(R.string.ui_replace), fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { pendingListImport = null }) { Text(stringResource(R.string.ui_cancel), color = mikudColors().muted) }
            }
        )
    }

    editingApp?.let { target ->
        AppWhitelistEditorDialog(
            initial = target,
            isNew = isCreatingApp,
            installedApps = installedApps,
            onDismiss = {
                editingApp = null
                isCreatingApp = false
            },
            onDelete = if (isCreatingApp) null else {
                {
                    editingApp = null
                    val next = catalog.copy(apps = catalog.apps.filterNot { it.packageName == target.packageName })
                    persistCatalog(next, "delete_app_${target.packageName}", context.getString(R.string.ui_wl_app_removed))
                }
            },
            onSave = { updatedApp, rejectedMsgs ->
                editingApp = null
                isCreatingApp = false
                val others = catalog.apps.filterNot { it.packageName == updatedApp.packageName }
                val next = catalog.copy(apps = others + updatedApp)
                persistCatalog(next, "edit_app_${updatedApp.packageName}", context.getString(R.string.ui_wl_app_saved))
                if (rejectedMsgs.isNotEmpty()) {
                    Toast.makeText(context, context.getString(R.string.ui_wl_skipped_security, rejectedMsgs.take(3).joinToString()), Toast.LENGTH_LONG).show()
                }
            }
        )
    }

    if (showBackupsDialog) {
        WhitelistBackupsDialog(
            backupStore = backupStore,
            currentCatalog = catalog,
            onDismiss = { showBackupsDialog = false },
            onRestore = { restoredCat, meta ->
                showBackupsDialog = false
                persistCatalog(restoredCat, "restore_${meta.id}", context.getString(R.string.ui_wl_backup_restored))
            },
            onToast = { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
        )
    }

    auditPickAppDomain?.let { domToAssign ->
        AuditPickAppDialog(
            domain = domToAssign,
            apps = catalog.apps,
            onDismiss = { auditPickAppDomain = null },
            onSelectApp = { app ->
                auditPickAppDomain = null
                val (clean, why) = DomainSafety.cleanAndValidateAllow(domToAssign)
                if (clean == null) {
                    Toast.makeText(context, context.getString(R.string.ui_wl_cannot_allow, why), Toast.LENGTH_LONG).show()
                    return@AuditPickAppDialog
                }
                val updatedApp = app.copy(
                    status = WhitelistCatalogIo.STATUS_ENABLED,
                    allow = (app.allow + clean).distinct().sorted(),
                    block = app.block.filterNot { it == clean }
                )
                val next = catalog.copy(apps = catalog.apps.map { if (it.packageName == app.packageName) updatedApp else it })
                persistCatalog(next, "audit_add_${app.packageName}", context.getString(R.string.ui_wl_added_to, app.label))
            }
        )
    }

    // ── Main content ──

    val catStats = WhitelistCatalogIo.stats(catalog)

    LazyColumn(
        modifier = Modifier.fillMaxSize().background(navyDark),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Mode control card
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = navyMedium),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                stringResource(R.string.ui_wl_title),
                                color = accentOrange,
                                fontWeight = FontWeight.Bold,
                                fontSize = 17.sp
                            )
                            Text(
                                stringResource(
                                    R.string.ui_wl_summary,
                                    catStats.enabledAppCount, catStats.appCount,
                                    catStats.globalAllow, catStats.globalBlock, domainCount
                                ),
                                color = mikudColors().muted,
                                fontSize = 12.sp
                            )
                            Text(
                                stringResource(if (hasCustomCatalog) R.string.ui_wl_custom else R.string.ui_wl_default_catalog),
                                color = mikudColors().muted,
                                fontSize = 11.sp
                            )
                        }
                        TextButton(onClick = { confirmDisableDialog = true }) {
                            Text(stringResource(R.string.ui_wl_turn_off), color = redBad, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                stringResource(if (simulation) R.string.ui_wl_sim_on else R.string.ui_wl_strict_on),
                                color = if (simulation) accentOrange else redBad,
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp
                            )
                            Text(
                                stringResource(if (simulation) R.string.ui_wl_sim_desc else R.string.ui_wl_strict_desc),
                                color = mikudColors().muted,
                                fontSize = 11.sp
                            )
                        }
                        Switch(
                            checked = !simulation,
                            onCheckedChange = { wantStrict ->
                                if (wantStrict) {
                                    confirmStrictDialog = true
                                } else {
                                    simulation = true
                                    wl.setSimulation(true)
                                }
                            },
                            colors = SwitchDefaults.colors(checkedThumbColor = navyDark, checkedTrackColor = redBad)
                        )
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.ui_wl_cdn), color = mikudColors().ink, fontSize = 13.sp)
                            Text(
                                stringResource(R.string.ui_wl_cdn_desc),
                                color = mikudColors().muted,
                                fontSize = 11.sp
                            )
                        }
                        Switch(
                            checked = sharedCdn,
                            onCheckedChange = {
                                sharedCdn = it
                                wl.setSharedCdnAllowed(it)
                                domainCount = wl.ruleCount()
                            },
                            colors = SwitchDefaults.colors(checkedThumbColor = navyDark, checkedTrackColor = accentOrange)
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                isCreatingApp = true
                                editingApp = WhitelistAppEntry(packageName = "", label = "")
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = accentOrange, contentColor = navyDark)
                        ) { Text(stringResource(R.string.ui_wl_new_app), fontSize = 12.sp, fontWeight = FontWeight.Bold) }

                        OutlinedButton(onClick = { showBackupsDialog = true }) {
                            Text(stringResource(R.string.ui_wl_backups_btn), color = mikudColors().ink, fontSize = 12.sp)
                        }
                        OutlinedButton(onClick = {
                            DashboardActivity.isLaunchingInternalFlow = true
                            importCatalogLauncher.launch(arrayOf("text/plain", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", "*/*"))
                        }) { Text(stringResource(R.string.ui_wl_upload), color = mikudColors().ink, fontSize = 12.sp) }

                        OutlinedButton(onClick = {
                            DashboardActivity.isLaunchingInternalFlow = true
                            val ts = SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.US).format(Date())
                            exportCatalogLauncher.launch("nivut-domains-$ts.txt")
                        }) { Text(stringResource(R.string.ui_wl_download), color = mikudColors().ink, fontSize = 12.sp) }

                        OutlinedButton(onClick = { confirmResetDialog = true }) {
                            Text(stringResource(R.string.ui_wl_default_btn), color = mikudColors().ink, fontSize = 12.sp)
                        }
                    }
                }
            }
        }

        // Inner sub-navigation (Apps / Phone / Blocked)
        item {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val tabs = listOf(
                    0 to stringResource(R.string.ui_wl_tab_apps, catalog.apps.size),
                    1 to stringResource(R.string.ui_wl_tab_phone, catalog.globalAllow.size, catalog.globalBlock.size),
                    2 to stringResource(R.string.ui_wl_tab_blocked, audit.size)
                )
                tabs.forEach { (idx, title) ->
                    FilterChip(
                        selected = innerTab == idx,
                        onClick = { innerTab = idx },
                        label = { Text(title, fontSize = 12.sp, fontWeight = FontWeight.SemiBold) },
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = navyMedium,
                            labelColor = mikudColors().ink,
                            selectedContainerColor = accentOrange,
                            selectedLabelColor = navyDark
                        )
                    )
                }
            }
        }

        if (innerTab == 0) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = { Text(stringResource(R.string.ui_wl_search), color = mikudColors().muted) },
                        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, tint = accentOrange) },
                        trailingIcon = {
                            if (searchQuery.isNotEmpty()) {
                                IconButton(onClick = { searchQuery = "" }) {
                                    Icon(Icons.Default.Close, contentDescription = null, tint = mikudColors().ink)
                                }
                            }
                        },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = accentOrange,
                            unfocusedBorderColor = mikudColors().line,
                            focusedTextColor = mikudColors().ink,
                            unfocusedTextColor = mikudColors().ink,
                            focusedContainerColor = navyMedium,
                            unfocusedContainerColor = navyMedium
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf(
                            "all" to stringResource(R.string.ui_wl_filter_all),
                            "enabled" to stringResource(R.string.ui_wl_filter_enabled),
                            "disabled" to stringResource(R.string.ui_wl_filter_disabled),
                            "noweb" to stringResource(R.string.ui_wl_filter_noweb),
                            "installed" to stringResource(R.string.ui_wl_filter_installed)
                        ).forEach { (id, lbl) ->
                            FilterChip(
                                selected = appFilter == id,
                                onClick = { appFilter = id },
                                label = { Text(lbl, fontSize = 11.sp) },
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = navyMedium,
                                    labelColor = mikudColors().muted,
                                    selectedContainerColor = accentOrange,
                                    selectedLabelColor = navyDark
                                )
                            )
                        }
                    }
                }
            }

            val q = searchQuery.trim().lowercase(Locale.ROOT)
            val filteredApps = catalog.apps.filter { app ->
                val matchesSearch = q.isEmpty() ||
                    app.label.lowercase(Locale.ROOT).contains(q) ||
                    app.packageName.lowercase(Locale.ROOT).contains(q) ||
                    app.allow.any { it.contains(q) } ||
                    app.block.any { it.contains(q) }
                val matchesFilter = when (appFilter) {
                    "enabled" -> app.status == WhitelistCatalogIo.STATUS_ENABLED
                    "disabled" -> app.status != WhitelistCatalogIo.STATUS_ENABLED
                    "noweb" -> app.access == WhitelistCatalogIo.ACCESS_NOWEB
                    "installed" -> app.packageName in installedPkgs
                    else -> true
                }
                matchesSearch && matchesFilter
            }.sortedWith(compareBy<WhitelistAppEntry> { it.label.lowercase(Locale.ROOT) }.thenBy { it.packageName })

            if (filteredApps.isEmpty()) {
                item {
                    Text(
                        stringResource(R.string.ui_wl_no_match),
                        color = mikudColors().muted,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(vertical = 12.dp)
                    )
                }
            } else {
                items(filteredApps, key = { it.packageName }) { app ->
                    val isExp = app.packageName in expandedApps
                    val isEnabled = app.status == WhitelistCatalogIo.STATUS_ENABLED
                    val isInstalled = app.packageName in installedPkgs
                    Card(
                        colors = CardDefaults.cardColors(containerColor = navyMedium),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(app.label, color = mikudColors().ink, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                                    Text(
                                        app.packageName.ltr(),
                                        color = mikudColors().muted,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 4.dp)) {
                                        Text(
                                            stringResource(if (isEnabled) R.string.ui_wl_status_enabled else R.string.ui_wl_status_disabled),
                                            color = if (isEnabled) greenOk else redBad,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                        if (app.access == WhitelistCatalogIo.ACCESS_NOWEB) {
                                            Text(stringResource(R.string.ui_wl_noweb_badge), color = accentOrange, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                                        }
                                        if (isInstalled) {
                                            Text(stringResource(R.string.ui_wl_installed_badge), color = mikudColors().muted, fontSize = 11.sp)
                                        }
                                    }
                                }
                                Switch(
                                    checked = isEnabled,
                                    onCheckedChange = { checked ->
                                        val nextStatus = if (checked) WhitelistCatalogIo.STATUS_ENABLED else WhitelistCatalogIo.STATUS_DISABLED
                                        val next = catalog.copy(apps = catalog.apps.map {
                                            if (it.packageName == app.packageName) it.copy(status = nextStatus) else it
                                        })
                                        persistCatalog(next, "toggle_${app.packageName}", if (checked) context.getString(R.string.ui_wl_app_enabled_toast) else context.getString(R.string.ui_wl_app_disabled_toast))
                                    },
                                    colors = SwitchDefaults.colors(checkedThumbColor = navyDark, checkedTrackColor = accentOrange)
                                )
                            }

                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    stringResource(R.string.ui_wl_counts, app.allow.size, app.block.size),
                                    color = mikudColors().muted,
                                    fontSize = 12.sp,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(onClick = {
                                    expandedApps = if (isExp) expandedApps - app.packageName else expandedApps + app.packageName
                                }) {
                                    Text(stringResource(if (isExp) R.string.ui_wl_hide else R.string.ui_wl_domains), color = mikudColors().muted, fontSize = 12.sp)
                                }
                                TextButton(onClick = {
                                    isCreatingApp = false
                                    editingApp = app
                                }) {
                                    Text(stringResource(R.string.ui_wl_edit), color = accentOrange, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                }
                            }

                            if (isExp) {
                                if (app.allow.isNotEmpty()) {
                                    Text(stringResource(R.string.ui_wl_allowed_label), color = greenOk, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                    Text(
                                        app.allow.joinToString(", "),
                                        color = mikudColors().muted,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp
                                    )
                                }
                                if (app.block.isNotEmpty()) {
                                    Text(stringResource(R.string.ui_wl_blocked_label), color = redBad, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                    Text(
                                        app.block.joinToString(", "),
                                        color = mikudColors().muted,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp
                                    )
                                }
                            }
                        }
                    }
                }
            }
        } else if (innerTab == 1) {
            item {
                GlobalDomainBoxCard(
                    title = stringResource(R.string.ui_wl_global_allow_title, catalog.globalAllow.size),
                    hint = stringResource(R.string.ui_wl_global_allow_hint),
                    accentColor = greenOk,
                    domains = catalog.globalAllow,
                    inputValue = globalAllowInput,
                    onInputChange = { globalAllowInput = it },
                    searchValue = globalAllowSearch,
                    onSearchChange = { globalAllowSearch = it },
                    onAdd = {
                        val res = WhitelistCatalogIo.parseDomainListText(globalAllowInput, isAllow = true)
                        if (res.domains.isEmpty()) {
                            val why = res.rejected.firstOrNull()?.let { "${it.first}: ${it.second}" } ?: context.getString(R.string.ui_wl_enter_domain)
                            Toast.makeText(context, why, Toast.LENGTH_LONG).show()
                        } else {
                            val added = res.domains
                            val next = catalog.copy(
                                globalAllow = (catalog.globalAllow + added).distinct().sorted(),
                                globalBlock = catalog.globalBlock.filterNot { it in added }
                            )
                            globalAllowInput = ""
                            persistCatalog(next, "add_global_allow", context.getString(R.string.ui_wl_domains_allowed_toast, added.size))
                            if (res.rejected.isNotEmpty()) {
                                Toast.makeText(context, context.getString(R.string.ui_wl_skipped, res.rejected.joinToString { it.first }), Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                    onRemove = { dom ->
                        val next = catalog.copy(globalAllow = catalog.globalAllow.filterNot { it == dom })
                        persistCatalog(next, "remove_global_allow", context.getString(R.string.ui_wl_removed, dom))
                    },
                    onImportFile = {
                        DashboardActivity.isLaunchingInternalFlow = true
                        importGlobalAllowLauncher.launch(arrayOf("text/plain", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", "*/*"))
                    },
                    onExportFile = {
                        DashboardActivity.isLaunchingInternalFlow = true
                        exportGlobalAllowLauncher.launch("nivut-allowed-phone.txt")
                    }
                )
            }
            item {
                GlobalDomainBoxCard(
                    title = stringResource(R.string.ui_wl_global_block_title, catalog.globalBlock.size),
                    hint = stringResource(R.string.ui_wl_global_block_hint),
                    accentColor = redBad,
                    domains = catalog.globalBlock,
                    inputValue = globalBlockInput,
                    onInputChange = { globalBlockInput = it },
                    searchValue = globalBlockSearch,
                    onSearchChange = { globalBlockSearch = it },
                    onAdd = {
                        val res = WhitelistCatalogIo.parseDomainListText(globalBlockInput, isAllow = false)
                        if (res.domains.isEmpty()) {
                            Toast.makeText(context, context.getString(R.string.ui_wl_enter_domain), Toast.LENGTH_SHORT).show()
                        } else {
                            val added = res.domains
                            val next = catalog.copy(
                                globalBlock = (catalog.globalBlock + added).distinct().sorted(),
                                globalAllow = catalog.globalAllow.filterNot { it in added }
                            )
                            globalBlockInput = ""
                            persistCatalog(next, "add_global_block", context.getString(R.string.ui_wl_domains_blocked_toast, added.size))
                        }
                    },
                    onRemove = { dom ->
                        val next = catalog.copy(globalBlock = catalog.globalBlock.filterNot { it == dom })
                        persistCatalog(next, "remove_global_block", context.getString(R.string.ui_wl_removed, dom))
                    },
                    onImportFile = {
                        DashboardActivity.isLaunchingInternalFlow = true
                        importGlobalBlockLauncher.launch(arrayOf("text/plain", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", "*/*"))
                    },
                    onExportFile = {
                        DashboardActivity.isLaunchingInternalFlow = true
                        exportGlobalBlockLauncher.launch("nivut-blocked-phone.txt")
                    }
                )
            }
        } else {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = navyMedium),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                stringResource(if (simulation) R.string.ui_wl_audit_sim else R.string.ui_wl_audit_title, audit.size),
                                color = mikudColors().ink,
                                fontWeight = FontWeight.Bold,
                                fontSize = 15.sp,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = {
                                WhitelistManager.clearAudit()
                                audit = emptyList()
                            }) { Text(stringResource(R.string.ui_wl_clear), color = redBad, fontSize = 12.sp) }
                        }
                        OutlinedTextField(
                            value = auditSearch,
                            onValueChange = { auditSearch = it },
                            placeholder = { Text(stringResource(R.string.ui_wl_filter_domain), color = mikudColors().muted) },
                            singleLine = true,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = accentOrange,
                                unfocusedBorderColor = mikudColors().line,
                                focusedTextColor = mikudColors().ink,
                                unfocusedTextColor = mikudColors().ink
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }

            val aq = auditSearch.trim().lowercase(Locale.ROOT)
            val filteredAudit = audit.filter { aq.isEmpty() || it.first.contains(aq) }
            if (filteredAudit.isEmpty()) {
                item {
                    Text(
                        stringResource(R.string.ui_wl_audit_empty),
                        color = mikudColors().muted,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(vertical = 12.dp)
                    )
                }
            } else {
                items(filteredAudit.take(150), key = { it.first }) { (dom, hits) ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = navyMedium),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(dom.ltr(), color = mikudColors().ink, fontFamily = FontFamily.Monospace, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            Text(stringResource(R.string.ui_wl_attempts, hits), color = mikudColors().muted, fontSize = 11.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { auditPickAppDomain = dom }) {
                                    Text(stringResource(R.string.ui_wl_plus_app), color = accentOrange, fontSize = 11.sp)
                                }
                                OutlinedButton(onClick = {
                                    val (clean, why) = DomainSafety.cleanAndValidateAllow(dom)
                                    if (clean == null) {
                                        Toast.makeText(context, context.getString(R.string.ui_wl_cannot_allow, why), Toast.LENGTH_LONG).show()
                                    } else {
                                        val next = catalog.copy(
                                            globalAllow = (catalog.globalAllow + clean).distinct().sorted(),
                                            globalBlock = catalog.globalBlock.filterNot { it == clean }
                                        )
                                        persistCatalog(next, "audit_global_allow", context.getString(R.string.ui_wl_allowed_toast, clean))
                                    }
                                }) { Text(stringResource(R.string.ui_wl_allow_phone), color = greenOk, fontSize = 11.sp) }
                                OutlinedButton(onClick = {
                                    val next = catalog.copy(
                                        globalBlock = (catalog.globalBlock + dom).distinct().sorted(),
                                        globalAllow = catalog.globalAllow.filterNot { it == dom }
                                    )
                                    persistCatalog(next, "audit_global_block", context.getString(R.string.ui_wl_blocked_toast, dom))
                                }) { Text(stringResource(R.string.ui_wl_forbid), color = redBad, fontSize = 11.sp) }
                            }
                        }
                    }
                }
            }
        }

        item { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
private fun GlobalDomainBoxCard(
    title: String,
    hint: String,
    accentColor: Color,
    domains: List<String>,
    inputValue: String,
    onInputChange: (String) -> Unit,
    searchValue: String,
    onSearchChange: (String) -> Unit,
    onAdd: () -> Unit,
    onRemove: (String) -> Unit,
    onImportFile: () -> Unit,
    onExportFile: () -> Unit
) {
    val navyMedium = mikudColors().surface
    val q = searchValue.trim().lowercase(Locale.ROOT)
    val visible = remember(domains, q) {
        if (q.isEmpty()) domains else domains.filter { it.contains(q) }
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = navyMedium),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, color = accentColor, fontWeight = FontWeight.Bold, fontSize = 15.sp)
            Text(hint, color = mikudColors().muted, fontSize = 11.sp)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = inputValue,
                    onValueChange = onInputChange,
                    placeholder = { Text(stringResource(R.string.ui_wl_domain_placeholder), color = mikudColors().muted) },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = accentColor,
                        unfocusedBorderColor = mikudColors().line,
                        focusedTextColor = mikudColors().ink,
                        unfocusedTextColor = mikudColors().ink
                    ),
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = onAdd,
                    colors = ButtonDefaults.buttonColors(containerColor = accentColor, contentColor = mikudColors().onAcc)
                ) { Text("+", fontWeight = FontWeight.Bold) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onImportFile, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.ui_wl_upload), color = mikudColors().ink, fontSize = 11.sp)
                }
                OutlinedButton(onClick = onExportFile, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.ui_wl_export_txt), color = mikudColors().ink, fontSize = 11.sp)
                }
            }
            OutlinedTextField(
                value = searchValue,
                onValueChange = onSearchChange,
                placeholder = { Text(stringResource(R.string.ui_wl_search_list), color = mikudColors().muted) },
                singleLine = true,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = accentColor,
                    unfocusedBorderColor = mikudColors().line,
                    focusedTextColor = mikudColors().ink,
                    unfocusedTextColor = mikudColors().ink
                ),
                modifier = Modifier.fillMaxWidth()
            )
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 220.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                visible.take(150).forEach { dom ->
                    Row(
                        modifier = Modifier.fillMaxWidth().background(mikudColors().surfaceSub,RoundedCornerShape(8.dp)).padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(dom.ltr(), color = mikudColors().ink, fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.weight(1f))
                        Text(
                            "✕",
                            color = mikudColors().danger,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.clickable { onRemove(dom) }.padding(horizontal = 6.dp)
                        )
                    }
                }
                if (visible.size > 150) {
                    Text(stringResource(R.string.ui_wl_more, visible.size - 150), color = mikudColors().muted, fontSize = 11.sp)
                }
            }
        }
    }
}

@Composable
private fun AppWhitelistEditorDialog(
    initial: WhitelistAppEntry,
    isNew: Boolean,
    installedApps: List<org.nivut.app.mdm.AppInfoData>,
    onDismiss: () -> Unit,
    onDelete: (() -> Unit)?,
    onSave: (WhitelistAppEntry, List<String>) -> Unit
) {
    val navyMedium = mikudColors().surface
    val accentOrange = mikudColors().acc
    var label by remember { mutableStateOf(initial.label) }
    var pkg by remember { mutableStateOf(initial.packageName) }
    var enabled by remember { mutableStateOf(initial.status == WhitelistCatalogIo.STATUS_ENABLED) }
    var noWeb by remember { mutableStateOf(initial.access == WhitelistCatalogIo.ACCESS_NOWEB) }
    var allowText by remember { mutableStateOf(initial.allow.joinToString("\n")) }
    var blockText by remember { mutableStateOf(initial.block.joinToString("\n")) }
    var errorMsg by remember { mutableStateOf("") }
    var pickInstalledMenu by remember { mutableStateOf(false) }
    val packageInvalidText = stringResource(R.string.ui_wl_package_invalid)

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = navyMedium,
        title = {
            Text(
                if (isNew) stringResource(R.string.ui_wl_editor_new) else stringResource(R.string.ui_wl_editor_edit, initial.label),
                color = accentOrange,
                fontWeight = FontWeight.Bold,
                fontSize = 17.sp
            )
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (isNew && installedApps.isNotEmpty()) {
                    OutlinedButton(onClick = { pickInstalledMenu = true }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.ui_wl_pick_installed), color = mikudColors().ink, fontSize = 12.sp)
                    }
                    DropdownMenu(
                        expanded = pickInstalledMenu,
                        onDismissRequest = { pickInstalledMenu = false },
                        modifier = Modifier.background(navyMedium).heightIn(max = 280.dp)
                    ) {
                        installedApps.take(80).forEach { ia ->
                            DropdownMenuItem(
                                text = { Text("${ia.label} (${ia.packageName.ltr()})", color = mikudColors().ink, fontSize = 12.sp) },
                                onClick = {
                                    pickInstalledMenu = false
                                    pkg = ia.packageName
                                    if (label.isBlank()) label = ia.label
                                }
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it },
                    label = { Text(stringResource(R.string.ui_wl_name), color = mikudColors().muted) },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accentOrange, focusedTextColor = mikudColors().ink, unfocusedTextColor = mikudColors().ink),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = pkg,
                    onValueChange = { pkg = it },
                    enabled = isNew,
                    label = { Text(stringResource(R.string.ui_wl_package_label), color = mikudColors().muted) },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accentOrange, focusedTextColor = mikudColors().ink, unfocusedTextColor = mikudColors().ink),
                    modifier = Modifier.fillMaxWidth()
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = enabled, onCheckedChange = { enabled = it }, colors = CheckboxDefaults.colors(checkedColor = accentOrange))
                    Text(stringResource(R.string.ui_wl_enabled_check), color = mikudColors().ink, fontSize = 12.sp)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = noWeb, onCheckedChange = { noWeb = it }, colors = CheckboxDefaults.colors(checkedColor = accentOrange))
                    Text(stringResource(R.string.ui_wl_noweb_check), color = mikudColors().ink, fontSize = 12.sp)
                }
                OutlinedTextField(
                    value = allowText,
                    onValueChange = { allowText = it },
                    label = { Text(stringResource(R.string.ui_wl_allow_domains), color = mikudColors().ok) },
                    minLines = 3,
                    maxLines = 6,
                    colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accentOrange, focusedTextColor = mikudColors().ink, unfocusedTextColor = mikudColors().ink),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = blockText,
                    onValueChange = { blockText = it },
                    label = { Text(stringResource(R.string.ui_wl_block_domains), color = mikudColors().danger) },
                    minLines = 2,
                    maxLines = 5,
                    colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accentOrange, focusedTextColor = mikudColors().ink, unfocusedTextColor = mikudColors().ink),
                    modifier = Modifier.fillMaxWidth()
                )
                if (errorMsg.isNotEmpty()) {
                    Text(errorMsg, color = mikudColors().danger, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
                if (onDelete != null) {
                    TextButton(onClick = onDelete) {
                        Text(stringResource(R.string.ui_wl_remove_app), color = mikudColors().danger, fontSize = 12.sp)
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val cleanPkg = pkg.trim()
                    if (!Regex("^[a-zA-Z0-9_.]+$").matches(cleanPkg) || '.' !in cleanPkg) {
                        errorMsg = packageInvalidText
                        return@Button
                    }
                    val allowRes = WhitelistCatalogIo.parseDomainListText(allowText, isAllow = true)
                    val blockRes = WhitelistCatalogIo.parseDomainListText(blockText, isAllow = false)
                    val entry = WhitelistAppEntry(
                        packageName = cleanPkg,
                        label = label.trim().ifEmpty { cleanPkg },
                        status = if (enabled) WhitelistCatalogIo.STATUS_ENABLED else WhitelistCatalogIo.STATUS_DISABLED,
                        access = if (noWeb) WhitelistCatalogIo.ACCESS_NOWEB else WhitelistCatalogIo.ACCESS_DOMAINS,
                        allow = allowRes.domains,
                        block = blockRes.domains
                    )
                    onSave(entry, allowRes.rejected.map { "${it.first} (${it.second})" })
                },
                colors = ButtonDefaults.buttonColors(containerColor = accentOrange, contentColor = mikudColors().onAcc)
            ) { Text(stringResource(R.string.ui_save), fontWeight = FontWeight.Bold) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.ui_cancel), color = mikudColors().muted) }
        }
    )
}

@Composable
private fun WhitelistBackupsDialog(
    backupStore: WhitelistBackupStore,
    currentCatalog: DeviceWhitelistCatalog,
    onDismiss: () -> Unit,
    onRestore: (DeviceWhitelistCatalog, WhitelistBackupStore.BackupMeta) -> Unit,
    onToast: (String) -> Unit
) {
    val navyMedium = mikudColors().surface
    val accentOrange = mikudColors().acc
    var backups by remember { mutableStateOf(backupStore.list()) }
    var onlyFavs by remember { mutableStateOf(false) }
    val backupSavedText = stringResource(R.string.ui_wl_backup_saved)
    val backupUnreadableText = stringResource(R.string.ui_wl_backup_unreadable)
    var noteEditing by remember { mutableStateOf<WhitelistBackupStore.BackupMeta?>(null) }
    var noteDraft by remember { mutableStateOf("") }
    val sdf = remember { SimpleDateFormat("dd/MM/yy HH:mm", Locale.getDefault()) }

    if (noteEditing != null) {
        AlertDialog(
            onDismissRequest = { noteEditing = null },
            containerColor = navyMedium,
            title = { Text(stringResource(R.string.ui_wl_backup_note_title), color = accentOrange, fontWeight = FontWeight.Bold) },
            text = {
                OutlinedTextField(
                    value = noteDraft,
                    onValueChange = { noteDraft = it },
                    placeholder = { Text(stringResource(R.string.ui_wl_backup_note_hint), color = mikudColors().muted) },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accentOrange, focusedTextColor = mikudColors().ink, unfocusedTextColor = mikudColors().ink),
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val m = noteEditing!!
                        backupStore.setNote(m.id, noteDraft)
                        backups = backupStore.list()
                        noteEditing = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = accentOrange, contentColor = mikudColors().onAcc)
                ) { Text(stringResource(R.string.ui_save), fontWeight = FontWeight.Bold) }
            },
            dismissButton = { TextButton(onClick = { noteEditing = null }) { Text(stringResource(R.string.ui_cancel), color = mikudColors().muted) } }
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = navyMedium,
        title = { Text(stringResource(R.string.ui_wl_backups_title), color = accentOrange, fontWeight = FontWeight.Bold, fontSize = 17.sp) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            backupStore.saveSnapshot(currentCatalog, reason = "manual")
                            backups = backupStore.list()
                            onToast(backupSavedText)
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = accentOrange, contentColor = mikudColors().onAcc)
                    ) { Text(stringResource(R.string.ui_wl_backup_save_now), fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { onlyFavs = !onlyFavs }) {
                        Checkbox(checked = onlyFavs, onCheckedChange = { onlyFavs = it }, colors = CheckboxDefaults.colors(checkedColor = accentOrange))
                        Text(stringResource(R.string.ui_wl_favs), color = mikudColors().ink, fontSize = 12.sp)
                    }
                }
                val visible = if (onlyFavs) backups.filter { it.favorite } else backups
                if (visible.isEmpty()) {
                    Text(stringResource(R.string.ui_wl_backups_empty), color = mikudColors().muted, fontSize = 12.sp)
                } else {
                    Column(
                        modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        visible.forEach { m ->
                            Column(
                                modifier = Modifier.fillMaxWidth().background(mikudColors().surfaceSub,RoundedCornerShape(10.dp)).padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    "${sdf.format(Date(m.createdAt))} · ${m.reason}",
                                    color = mikudColors().ink,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 12.sp
                                )
                                Text(
                                    stringResource(R.string.ui_wl_backup_counts, m.appCount, m.globalAllow, m.globalBlock),
                                    color = mikudColors().muted,
                                    fontSize = 11.sp
                                )
                                if (m.note.isNotBlank()) {
                                    Text("📝 ${m.note}", color = accentOrange, fontSize = 11.sp)
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    TextButton(onClick = {
                                        backupStore.setFavorite(m.id, !m.favorite)
                                        backups = backupStore.list()
                                    }) { Text(if (m.favorite) "⭐" else "☆", fontSize = 14.sp) }
                                    TextButton(onClick = {
                                        noteDraft = m.note
                                        noteEditing = m
                                    }) { Text("📝", fontSize = 12.sp) }
                                    TextButton(onClick = {
                                        val raw = backupStore.readText(m.id) ?: ""
                                        val parsed = WhitelistCatalogIo.parseCatalogText(raw)
                                        if (parsed.ok && parsed.catalog != null) onRestore(parsed.catalog, m)
                                        else onToast(backupUnreadableText)
                                    }) { Text(stringResource(R.string.ui_wl_restore_btn), color = mikudColors().ok, fontSize = 11.sp) }
                                    TextButton(onClick = {
                                        backupStore.delete(m.id)
                                        backups = backupStore.list()
                                    }) { Text("🗑️", fontSize = 12.sp) }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.ui_close), color = accentOrange, fontWeight = FontWeight.Bold) }
        }
    )
}

@Composable
private fun AuditPickAppDialog(
    domain: String,
    apps: List<WhitelistAppEntry>,
    onDismiss: () -> Unit,
    onSelectApp: (WhitelistAppEntry) -> Unit
) {
    val navyMedium = mikudColors().surface
    val accentOrange = mikudColors().acc
    var q by remember { mutableStateOf("") }
    val filtered = apps.filter {
        q.isBlank() || it.label.contains(q, ignoreCase = true) || it.packageName.contains(q, ignoreCase = true)
    }.sortedBy { it.label.lowercase(Locale.ROOT) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = navyMedium,
        title = { Text(stringResource(R.string.ui_wl_add_to_app, domain.ltr()), color = accentOrange, fontWeight = FontWeight.Bold, fontSize = 15.sp) },
        text = {
            Column(modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = q,
                    onValueChange = { q = it },
                    placeholder = { Text(stringResource(R.string.ui_search_app), color = mikudColors().muted) },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accentOrange, focusedTextColor = mikudColors().ink, unfocusedTextColor = mikudColors().ink),
                    modifier = Modifier.fillMaxWidth()
                )
                Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    filtered.forEach { app ->
                        Row(
                            modifier = Modifier.fillMaxWidth()
                                .background(mikudColors().surfaceSub,RoundedCornerShape(8.dp))
                                .clickable { onSelectApp(app) }
                                .padding(10.dp)
                        ) {
                            Column {
                                Text(app.label, color = mikudColors().ink, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                Text(app.packageName.ltr(), color = mikudColors().muted, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.ui_cancel), color = mikudColors().muted) } }
    )
}

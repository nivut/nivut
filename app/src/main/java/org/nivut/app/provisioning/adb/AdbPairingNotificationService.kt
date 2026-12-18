package org.nivut.app.provisioning.adb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import org.nivut.app.R
import org.nivut.app.mdm.PolicyManager
import org.nivut.app.provisioning.MultimediaDeviceOwnerActivator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.Closeable

/**
 * Foreground service with an interactive notification (`RemoteInput`) that pairs wireless ADB
 * on Android 11+ while the user stays inside Developer options.
 *
 * Keeping the user in Settings matters: switching apps makes Android close or rotate the
 * pairing-code dialog and its ephemeral `_adb-tls-pairing._tcp` port.
 */
class AdbPairingNotificationService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pairingDiscovery: Closeable? = null
    private var connectDiscovery: Closeable? = null
    private var activeWorkJob: Job? = null
    private var inactivityTimeoutJob: Job? = null

    @Volatile
    private var latestPairingService: WirelessDebugLocator.DiscoveredService? = null

    @Volatile
    private var latestConnectService: WirelessDebugLocator.DiscoveredService? = null

    @Volatile
    private var currentMode: WirelessProvisioningState.Mode =
        WirelessProvisioningState.Mode.ACTIVATE_DEVICE_OWNER

    @Volatile
    private var isForegroundActive: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureNotificationChannel()

        when (intent?.action) {
            ACTION_STOP -> {
                stopProvisioningService(resetErrorIfIdle = true)
                return START_NOT_STICKY
            }
            ACTION_SUBMIT_CODE -> {
                ensureForegroundActive(
                    title = getString(R.string.adb_title_pairing),
                    body = getString(R.string.adb_body_processing_code)
                )
                val remoteInputCode = RemoteInput.getResultsFromIntent(intent)
                    ?.getCharSequence(EXTRA_REMOTE_INPUT_CODE)
                    ?.toString()
                val explicitCode = intent.getStringExtra(EXTRA_PAIRING_CODE)
                val code = (remoteInputCode ?: explicitCode)?.trim().orEmpty()
                val manualHost = intent.getStringExtra(EXTRA_MANUAL_HOST)?.trim()?.takeIf { it.isNotEmpty() }
                val manualPort = intent.getIntExtra(EXTRA_MANUAL_PORT, -1).takeIf { it in 1..65535 }
                handleCodeSubmission(code, manualHost, manualPort)
                return START_NOT_STICKY
            }
            ACTION_OPEN_DEV_OPTIONS -> {
                openDeveloperSettings(this)
                return START_NOT_STICKY
            }
            ACTION_CONNECT_EXISTING -> {
                ensureForegroundActive(
                    title = getString(R.string.adb_title_connecting),
                    body = getString(R.string.adb_body_connecting)
                )
                handleConnectExisting()
                return START_NOT_STICKY
            }
            else -> {
                val modeName = intent?.getStringExtra(EXTRA_MODE)
                val mode = if (modeName == WirelessProvisioningState.Mode.GRANT_PRIVILEGED_PERMISSIONS.name) {
                    WirelessProvisioningState.Mode.GRANT_PRIVILEGED_PERMISSIONS
                } else {
                    WirelessProvisioningState.Mode.ACTIVATE_DEVICE_OWNER
                }
                startFlow(mode)
                return START_NOT_STICKY
            }
        }
    }

    private fun startFlow(mode: WirelessProvisioningState.Mode) {
        activeWorkJob?.cancel()
        currentMode = mode
        latestPairingService = null
        latestConnectService = null

        if (mode == WirelessProvisioningState.Mode.GRANT_PRIVILEGED_PERMISSIONS) {
            try {
                PolicyManager(applicationContext).beginTemporaryDebuggingUnlock()
            } catch (_: Exception) {
            }
        }

        val initialText = getString(R.string.adb_instructions)
        updateStateAndNotification(
            phase = WirelessProvisioningState.Phase.SEARCHING_PAIRING,
            statusMessage = initialText,
            errorMessage = null,
            allowReplyInput = true,
            promoteForeground = true
        )

        startMdnsDiscoveries()
        scheduleInactivityTimeout()
    }

    private fun startMdnsDiscoveries() {
        closeDiscoveries()

        pairingDiscovery = WirelessDebugLocator.startDiscovery(
            context = applicationContext,
            serviceType = WirelessDebugLocator.SERVICE_TYPE_PAIRING,
            onResolved = { service ->
                latestPairingService = service
                val currentPhase = WirelessProvisioningState.current().phase
                if (currentPhase == WirelessProvisioningState.Phase.SEARCHING_PAIRING ||
                    currentPhase == WirelessProvisioningState.Phase.WAITING_PAIRING_CODE ||
                    currentPhase == WirelessProvisioningState.Phase.ERROR
                ) {
                    updateStateAndNotification(
                        phase = WirelessProvisioningState.Phase.WAITING_PAIRING_CODE,
                        pairingHost = service.host,
                        pairingPort = service.port,
                        statusMessage = getString(R.string.adb_status_port_found),
                        errorMessage = null,
                        allowReplyInput = true
                    )
                } else {
                    WirelessProvisioningState.update {
                        it.copy(pairingHost = service.host, pairingPort = service.port)
                    }
                }
            },
            onLost = { lostName ->
                val current = latestPairingService
                if (current != null && (lostName.isBlank() || current.serviceName == lostName)) {
                    latestPairingService = null
                    val phase = WirelessProvisioningState.current().phase
                    if (phase == WirelessProvisioningState.Phase.WAITING_PAIRING_CODE) {
                        updateStateAndNotification(
                            phase = WirelessProvisioningState.Phase.SEARCHING_PAIRING,
                            pairingHost = null,
                            pairingPort = null,
                            statusMessage = getString(R.string.adb_status_dialog_closed),
                            errorMessage = null,
                            allowReplyInput = true
                        )
                    } else {
                        WirelessProvisioningState.update {
                            it.copy(pairingHost = null, pairingPort = null)
                        }
                    }
                }
            },
            onFailure = { reason ->
                WirelessProvisioningState.update {
                    it.copy(errorMessage = reason)
                }
            }
        )

        connectDiscovery = WirelessDebugLocator.startDiscovery(
            context = applicationContext,
            serviceType = WirelessDebugLocator.SERVICE_TYPE_CONNECT,
            onResolved = { service ->
                latestConnectService = service
                WirelessProvisioningState.update {
                    it.copy(connectHost = service.host, connectPort = service.port)
                }
            },
            onLost = { lostName ->
                val current = latestConnectService
                if (current != null && (lostName.isBlank() || current.serviceName == lostName)) {
                    latestConnectService = null
                    WirelessProvisioningState.update {
                        it.copy(connectHost = null, connectPort = null)
                    }
                }
            }
        )
    }

    private fun handleCodeSubmission(
        code: String,
        manualHost: String?,
        manualPort: Int?
    ) {
        if (activeWorkJob?.isActive == true) {
            updateNotificationOnly(
                title = getString(R.string.adb_title_busy),
                body = getString(R.string.adb_body_busy),
                allowReply = false
            )
            return
        }

        if (code.isBlank()) {
            updateStateAndNotification(
                phase = WirelessProvisioningState.Phase.WAITING_PAIRING_CODE,
                statusMessage = getString(R.string.adb_status_empty_code),
                errorMessage = "Empty code",
                allowReplyInput = true
            )
            return
        }

        scheduleInactivityTimeout()
        activeWorkJob = serviceScope.launch {
            val targetPair = resolvePairingTarget(manualHost, manualPort)
            if (targetPair == null) {
                updateStateAndNotification(
                    phase = WirelessProvisioningState.Phase.WAITING_PAIRING_CODE,
                    statusMessage = getString(R.string.adb_status_no_pairing_port),
                    errorMessage = "Service _adb-tls-pairing._tcp not detected yet.",
                    allowReplyInput = true
                )
                return@launch
            }

            updateStateAndNotification(
                phase = WirelessProvisioningState.Phase.PAIRING_IN_PROGRESS,
                pairingHost = targetPair.first,
                pairingPort = targetPair.second,
                statusMessage = getString(R.string.adb_status_verifying, targetPair.second),
                errorMessage = null,
                allowReplyInput = false
            )

            val pairResult = pairWithLocalFallback(targetPair.first, targetPair.second, code)
            when (pairResult) {
                is AdbPairingClient.PairingResult.InvalidCodeOrRejected -> {
                    updateStateAndNotification(
                        phase = WirelessProvisioningState.Phase.WAITING_PAIRING_CODE,
                        statusMessage = getString(R.string.adb_status_code_rejected, pairResult.message),
                        errorMessage = pairResult.message,
                        allowReplyInput = true
                    )
                    return@launch
                }
                is AdbPairingClient.PairingResult.TransportError -> {
                    // The cached port probably closed or rotated: drop it to discover the new one.
                    latestPairingService = null
                    updateStateAndNotification(
                        phase = WirelessProvisioningState.Phase.WAITING_PAIRING_CODE,
                        pairingHost = null,
                        pairingPort = null,
                        statusMessage = getString(R.string.adb_status_pair_transport),
                        errorMessage = pairResult.message,
                        allowReplyInput = true
                    )
                    return@launch
                }
                is AdbPairingClient.PairingResult.Success -> {
                    updateStateAndNotification(
                        phase = WirelessProvisioningState.Phase.CONNECTING_TLS,
                        statusMessage = getString(R.string.adb_status_paired),
                        errorMessage = null,
                        allowReplyInput = false
                    )
                }
            }

            executePostPairingAction()
        }
    }

    private fun handleConnectExisting() {
        if (activeWorkJob?.isActive == true) return
        scheduleInactivityTimeout()
        activeWorkJob = serviceScope.launch {
            updateStateAndNotification(
                phase = WirelessProvisioningState.Phase.CONNECTING_TLS,
                statusMessage = getString(R.string.adb_body_connecting),
                errorMessage = null,
                allowReplyInput = false
            )
            executePostPairingAction()
        }
    }

    private suspend fun resolvePairingTarget(
        manualHost: String?,
        manualPort: Int?
    ): Pair<String, Int>? {
        if (manualPort != null) {
            return (manualHost ?: latestPairingService?.host ?: "127.0.0.1") to manualPort
        }
        latestPairingService?.let { return it.host to it.port }
        val discovered = WirelessDebugLocator.discoverFirstLocalService(
            context = applicationContext,
            serviceType = WirelessDebugLocator.SERVICE_TYPE_PAIRING,
            timeoutMs = 3_500L
        )
        if (discovered != null) {
            latestPairingService = discovered
            return discovered.host to discovered.port
        }
        return null
    }

    private suspend fun pairWithLocalFallback(
        host: String,
        port: Int,
        code: String
    ): AdbPairingClient.PairingResult {
        var lastResult: AdbPairingClient.PairingResult? = null
        for (candidate in MultimediaDeviceOwnerActivator.candidateLocalHosts(host)) {
            val result = AdbPairingClient.pair(applicationContext, candidate, port, code)
            when (result) {
                is AdbPairingClient.PairingResult.Success,
                is AdbPairingClient.PairingResult.InvalidCodeOrRejected -> return result
                is AdbPairingClient.PairingResult.TransportError -> lastResult = result
            }
        }
        return lastResult ?: AdbPairingClient.PairingResult.TransportError(getString(R.string.adb_no_response, port))
    }

    private suspend fun executePostPairingAction() {
        var connectSvc = awaitConnectService(timeoutMs = 10_000L)
        if (connectSvc == null) {
            failAndFinish(
                title = getString(R.string.adb_err_no_connect_port_title),
                detail = getString(R.string.adb_err_no_connect_port_detail)
            )
            return
        }

        if (currentMode == WirelessProvisioningState.Mode.ACTIVATE_DEVICE_OWNER) {
            updateStateAndNotification(
                phase = WirelessProvisioningState.Phase.ACTIVATING_DEVICE_OWNER,
                connectHost = connectSvc.host,
                connectPort = connectSvc.port,
                statusMessage = getString(R.string.adb_status_activating, connectSvc.port),
                errorMessage = null,
                allowReplyInput = false
            )
            var outcome = MultimediaDeviceOwnerActivator.activateOverTls(
                context = applicationContext,
                host = connectSvc.host,
                connectPort = connectSvc.port
            )
            if (outcome is MultimediaDeviceOwnerActivator.Outcome.Failed && outcome.connectFailed) {
                // Some OEMs rotate the _adb-tls-connect port after pairing: refresh once.
                latestConnectService = null
                delay(700L)
                val refreshed = awaitConnectService(timeoutMs = 7_000L)
                if (refreshed != null && refreshed.port != connectSvc.port) {
                    connectSvc = refreshed
                    outcome = MultimediaDeviceOwnerActivator.activateOverTls(
                        context = applicationContext,
                        host = refreshed.host,
                        connectPort = refreshed.port
                    )
                }
            }

            when (outcome) {
                is MultimediaDeviceOwnerActivator.Outcome.Activated -> {
                    succeedAndFinish(
                        title = getString(R.string.adb_done_activated_title),
                        detail = getString(R.string.adb_done_activated_detail, outcome.channel)
                    )
                }
                is MultimediaDeviceOwnerActivator.Outcome.Failed -> {
                    failAndFinish(
                        title = outcome.reason,
                        detail = outcome.technicalDetail
                    )
                }
            }
        } else {
            updateStateAndNotification(
                phase = WirelessProvisioningState.Phase.GRANTING_PERMISSIONS,
                connectHost = connectSvc.host,
                connectPort = connectSvc.port,
                statusMessage = getString(R.string.adb_status_granting),
                errorMessage = null,
                allowReplyInput = false
            )
            var outcome = MultimediaDeviceOwnerActivator.grantPrivilegedPermissionsOverTls(
                context = applicationContext,
                host = connectSvc.host,
                connectPort = connectSvc.port
            )
            if (outcome is MultimediaDeviceOwnerActivator.PrivilegedGrantOutcome.Failed && outcome.connectFailed) {
                latestConnectService = null
                delay(700L)
                val refreshed = awaitConnectService(timeoutMs = 7_000L)
                if (refreshed != null && refreshed.port != connectSvc.port) {
                    connectSvc = refreshed
                    outcome = MultimediaDeviceOwnerActivator.grantPrivilegedPermissionsOverTls(
                        context = applicationContext,
                        host = refreshed.host,
                        connectPort = refreshed.port
                    )
                }
            }
            when (outcome) {
                is MultimediaDeviceOwnerActivator.PrivilegedGrantOutcome.Granted -> {
                    succeedAndFinish(
                        title = getString(R.string.adb_done_granted_title),
                        detail = getString(R.string.adb_done_granted_detail)
                    )
                }
                is MultimediaDeviceOwnerActivator.PrivilegedGrantOutcome.Failed -> {
                    failAndFinish(
                        title = outcome.reason,
                        detail = outcome.technicalDetail
                    )
                }
            }
        }
    }

    private suspend fun awaitConnectService(timeoutMs: Long): WirelessDebugLocator.DiscoveredService? {
        latestConnectService?.let { return it }
        val found = WirelessDebugLocator.discoverFirstLocalService(
            context = applicationContext,
            serviceType = WirelessDebugLocator.SERVICE_TYPE_CONNECT,
            timeoutMs = timeoutMs
        )
        if (found != null) {
            latestConnectService = found
        }
        return found
    }

    private fun succeedAndFinish(title: String, detail: String) {
        closeDiscoveries()
        inactivityTimeoutJob?.cancel()
        WirelessProvisioningState.update {
            it.copy(
                mode = currentMode,
                phase = WirelessProvisioningState.Phase.SUCCEEDED,
                serviceRunning = false,
                statusMessage = "$title $detail",
                errorMessage = null
            )
        }
        postCompletionNotification(title, detail)
        stopSelfCleanly()
    }

    private fun failAndFinish(title: String, detail: String) {
        closeDiscoveries()
        inactivityTimeoutJob?.cancel()
        if (currentMode == WirelessProvisioningState.Mode.GRANT_PRIVILEGED_PERMISSIONS) {
            try {
                PolicyManager(applicationContext).finishTemporaryDebuggingUnlock()
            } catch (_: Exception) {
            }
        }
        val combined = if (detail.isNotBlank()) "$title ($detail)" else title
        WirelessProvisioningState.update {
            it.copy(
                mode = currentMode,
                phase = WirelessProvisioningState.Phase.ERROR,
                serviceRunning = false,
                statusMessage = title,
                errorMessage = combined
            )
        }
        postCompletionNotification("⚠️ $title", detail.ifBlank { getString(R.string.adb_tap_to_return) })
        stopSelfCleanly()
    }

    private fun stopProvisioningService(resetErrorIfIdle: Boolean) {
        activeWorkJob?.cancel()
        inactivityTimeoutJob?.cancel()
        closeDiscoveries()
        if (currentMode == WirelessProvisioningState.Mode.GRANT_PRIVILEGED_PERMISSIONS) {
            try {
                PolicyManager(applicationContext).finishTemporaryDebuggingUnlock()
            } catch (_: Exception) {
            }
        }
        WirelessProvisioningState.update { prev ->
            if (prev.phase == WirelessProvisioningState.Phase.SUCCEEDED) {
                prev.copy(serviceRunning = false)
            } else {
                prev.copy(
                    phase = if (resetErrorIfIdle) WirelessProvisioningState.Phase.IDLE else prev.phase,
                    serviceRunning = false
                )
            }
        }
        stopSelfCleanly()
    }

    private fun stopSelfCleanly() {
        isForegroundActive = false
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {
        }
        stopSelf()
    }

    private fun ensureForegroundActive(title: String, body: String) {
        if (isForegroundActive) return
        val notif = buildProgressNotification(title, body, allowReplyInput = false)
        promoteToForeground(notif)
    }

    private fun promoteToForeground(notif: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }
        isForegroundActive = true
    }

    private fun scheduleInactivityTimeout() {
        inactivityTimeoutJob?.cancel()
        inactivityTimeoutJob = serviceScope.launch {
            delay(INACTIVITY_TIMEOUT_MS)
            failAndFinish(
                title = getString(R.string.adb_expired_title),
                detail = getString(R.string.adb_expired_detail)
            )
        }
    }

    private fun closeDiscoveries() {
        try {
            pairingDiscovery?.close()
        } catch (_: Exception) {
        }
        pairingDiscovery = null
        try {
            connectDiscovery?.close()
        } catch (_: Exception) {
        }
        connectDiscovery = null
    }

    private fun updateStateAndNotification(
        phase: WirelessProvisioningState.Phase,
        pairingHost: String? = WirelessProvisioningState.current().pairingHost,
        pairingPort: Int? = WirelessProvisioningState.current().pairingPort,
        connectHost: String? = WirelessProvisioningState.current().connectHost,
        connectPort: Int? = WirelessProvisioningState.current().connectPort,
        statusMessage: String,
        errorMessage: String?,
        allowReplyInput: Boolean,
        promoteForeground: Boolean = false
    ) {
        WirelessProvisioningState.update {
            it.copy(
                mode = currentMode,
                phase = phase,
                serviceRunning = true,
                pairingHost = pairingHost,
                pairingPort = pairingPort,
                connectHost = connectHost,
                connectPort = connectPort,
                statusMessage = statusMessage,
                errorMessage = errorMessage
            )
        }
        val title = when (phase) {
            WirelessProvisioningState.Phase.SEARCHING_PAIRING -> getString(R.string.adb_title_searching)
            WirelessProvisioningState.Phase.WAITING_PAIRING_CODE ->
                getString(R.string.adb_title_enter_code, (pairingPort ?: "ADB").toString())
            WirelessProvisioningState.Phase.PAIRING_IN_PROGRESS -> getString(R.string.adb_title_pairing)
            WirelessProvisioningState.Phase.CONNECTING_TLS -> getString(R.string.adb_title_connecting)
            WirelessProvisioningState.Phase.ACTIVATING_DEVICE_OWNER -> getString(R.string.adb_title_activating)
            WirelessProvisioningState.Phase.GRANTING_PERMISSIONS -> getString(R.string.adb_title_granting)
            else -> getString(R.string.adb_title_default)
        }
        val notif = buildProgressNotification(title, statusMessage, allowReplyInput)
        if (promoteForeground || !isForegroundActive) {
            promoteToForeground(notif)
        } else {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notif)
        }
    }

    private fun updateNotificationOnly(title: String, body: String, allowReply: Boolean) {
        val notif = buildProgressNotification(title, body, allowReply)
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notif)
    }

    private fun buildProgressNotification(
        title: String,
        body: String,
        allowReplyInput: Boolean
    ): Notification {
        val immutableFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0

        val openDevIntent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val openDevPending = PendingIntent.getActivity(this, REQ_OPEN_DEV, openDevIntent, immutableFlags)

        val cancelIntent = Intent(this, AdbPairingNotificationService::class.java).apply {
            action = ACTION_STOP
        }
        val cancelPending = PendingIntent.getService(this, REQ_CANCEL, cancelIntent, immutableFlags)

        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this).setPriority(Notification.PRIORITY_HIGH)
        }

        builder
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setOngoing(true)
            .setOnlyAlertOnce(false)
            .setContentIntent(openDevPending)

        if (allowReplyInput) {
            val remoteInput = RemoteInput.Builder(EXTRA_REMOTE_INPUT_CODE)
                .setLabel(getString(R.string.adb_input_label))
                .build()
            val replyIntent = Intent(this, AdbPairingNotificationService::class.java).apply {
                action = ACTION_SUBMIT_CODE
            }
            val replyFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val replyPending = PendingIntent.getService(this, REQ_REPLY, replyIntent, replyFlags)
            @Suppress("DEPRECATION")
            val replyAction = Notification.Action.Builder(
                android.R.drawable.ic_menu_send,
                getString(R.string.adb_action_enter_code),
                replyPending
            )
                .addRemoteInput(remoteInput)
                .setAllowGeneratedReplies(false)
                .build()
            builder.addAction(replyAction)
        }

        @Suppress("DEPRECATION")
        val stopAction = Notification.Action.Builder(
            android.R.drawable.ic_menu_close_clear_cancel,
            getString(R.string.adb_action_cancel),
            cancelPending
        ).build()
        builder.addAction(stopAction)

        return builder.build()
    }

    private fun postCompletionNotification(title: String, body: String) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val immutableFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0

        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this).setPriority(Notification.PRIORITY_HIGH)
        }

        builder
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setOngoing(false)

        if (launchIntent != null) {
            builder.setContentIntent(
                PendingIntent.getActivity(this, REQ_RESULT, launchIntent, immutableFlags)
            )
        }

        manager.notify(RESULT_NOTIFICATION_ID, builder.build())
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            val existing = manager.getNotificationChannel(CHANNEL_ID)
            if (existing == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.adb_chan_name),
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = getString(R.string.adb_chan_desc)
                    setSound(null, null)
                    enableVibration(false)
                }
                manager.createNotificationChannel(channel)
            }
        }
    }

    override fun onDestroy() {
        isForegroundActive = false
        closeDiscoveries()
        inactivityTimeoutJob?.cancel()
        if (currentMode == WirelessProvisioningState.Mode.GRANT_PRIVILEGED_PERMISSIONS) {
            val phase = WirelessProvisioningState.current().phase
            if (phase != WirelessProvisioningState.Phase.SUCCEEDED) {
                try {
                    PolicyManager(applicationContext).finishTemporaryDebuggingUnlock()
                } catch (_: Exception) {
                }
            }
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "nivut_adb_wireless_pairing"
        private const val NOTIFICATION_ID = 4401
        private const val RESULT_NOTIFICATION_ID = 4402
        private const val INACTIVITY_TIMEOUT_MS = 300_000L

        private const val REQ_REPLY = 101
        private const val REQ_CANCEL = 102
        private const val REQ_OPEN_DEV = 103
        private const val REQ_RESULT = 104

        const val ACTION_START = "org.nivut.app.action.ADB_PAIRING_START"
        const val ACTION_SUBMIT_CODE = "org.nivut.app.action.ADB_PAIRING_SUBMIT_CODE"
        const val ACTION_STOP = "org.nivut.app.action.ADB_PAIRING_STOP"
        const val ACTION_OPEN_DEV_OPTIONS = "org.nivut.app.action.ADB_PAIRING_OPEN_DEV"
        const val ACTION_CONNECT_EXISTING = "org.nivut.app.action.ADB_PAIRING_CONNECT_EXISTING"

        const val EXTRA_MODE = "extra_mode"
        const val EXTRA_PAIRING_CODE = "extra_pairing_code"
        const val EXTRA_REMOTE_INPUT_CODE = "remote_input_pairing_code"
        const val EXTRA_MANUAL_HOST = "extra_manual_host"
        const val EXTRA_MANUAL_PORT = "extra_manual_port"

        fun start(
            context: Context,
            mode: WirelessProvisioningState.Mode = WirelessProvisioningState.Mode.ACTIVATE_DEVICE_OWNER
        ) {
            val intent = Intent(context, AdbPairingNotificationService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_MODE, mode.name)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun submitCode(
            context: Context,
            code: String,
            manualHost: String? = null,
            manualPort: Int? = null
        ) {
            val intent = Intent(context, AdbPairingNotificationService::class.java).apply {
                action = ACTION_SUBMIT_CODE
                putExtra(EXTRA_PAIRING_CODE, code)
                if (!manualHost.isNullOrBlank()) putExtra(EXTRA_MANUAL_HOST, manualHost)
                if (manualPort != null && manualPort in 1..65535) putExtra(EXTRA_MANUAL_PORT, manualPort)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, AdbPairingNotificationService::class.java).apply {
                action = ACTION_STOP
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
            }
        }

        fun connectExisting(context: Context) {
            val intent = Intent(context, AdbPairingNotificationService::class.java).apply {
                action = ACTION_CONNECT_EXISTING
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun openDeveloperSettings(context: Context) {
            val intents = listOf(
                Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
                Intent(Settings.ACTION_SETTINGS)
            )
            for (intent in intents) {
                try {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                    return
                } catch (_: Exception) {
                }
            }
        }
    }
}

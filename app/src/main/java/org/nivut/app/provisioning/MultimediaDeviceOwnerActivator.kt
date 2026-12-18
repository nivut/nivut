package org.nivut.app.provisioning

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import org.nivut.app.R
import org.nivut.app.mdm.EnrollmentProfiles
import org.nivut.app.util.AppText
import org.nivut.app.mdm.PolicyManager
import org.nivut.app.provisioning.adb.AuthenticatorPauseScript
import org.nivut.app.provisioning.adb.ClassicAdbChannelOpener
import org.nivut.app.provisioning.adb.LocalAdbClient
import org.nivut.app.receiver.NivutAdminReceiver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

object MultimediaDeviceOwnerActivator {
    private const val PREFS_NAME = "nivut_multimedia_provisioning"
    private const val KEY_PENDING_RESTORE = "pending_restore_packages"

    sealed class Outcome {
        data class Activated(
            val channel: String,
            val temporarilyDisabledPackages: List<String>,
            val failedToReenablePackages: List<String>
        ) : Outcome()

        data class Failed(
            val reason: String,
            val technicalDetail: String = "",
            val failedToReenablePackages: List<String> = emptyList(),
            /** True when the ADB channel itself could not be reached (callers may retry with a fresh port). */
            val connectFailed: Boolean = false
        ) : Outcome()
    }

    sealed class PrivilegedGrantOutcome {
        data object Granted : PrivilegedGrantOutcome()
        data class Failed(
            val reason: String,
            val technicalDetail: String = "",
            val connectFailed: Boolean = false
        ) : PrivilegedGrantOutcome()
    }

    fun getPendingRestorePackages(context: Context): Set<String> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getStringSet(KEY_PENDING_RESTORE, emptySet()) ?: emptySet()
    }

    private fun savePendingRestorePackages(context: Context, packages: Collection<String>) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (packages.isEmpty()) {
            prefs.edit().remove(KEY_PENDING_RESTORE).apply()
        } else {
            prefs.edit().putStringSet(KEY_PENDING_RESTORE, packages.toSet()).apply()
        }
    }

    suspend fun activate(
        context: Context,
        preferredAdbPort: Int? = null,
        onAdbAuthPrompt: (() -> Unit)? = null
    ): Outcome = withContext(Dispatchers.IO) {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val pkg = context.packageName
        val adminComponent = ComponentName(context, NivutAdminReceiver::class.java).flattenToString()

        if (dpm.isDeviceOwnerApp(pkg)) {
            applyDefaultPostActivationProtection(context)
            return@withContext Outcome.Activated(
                channel = AppText.get(R.string.adb_channel_already_active),
                temporarilyDisabledPackages = emptyList(),
                failedToReenablePackages = emptyList()
            )
        }

        val appCtx = context.applicationContext
        val probe = LocalProvisioningProbe.run(appCtx)
        val script = AuthenticatorPauseScript.buildActivation(pkg, adminComponent)

        var rawOutput = ""
        var channelUsed = ""
        var portForCleanup: Int? = preferredAdbPort
            ?: probe.adbOpenPort
            ?: probe.adbConfiguredPort
        var scriptStarted = false
        var restorationDone = false

        try {
            // 1. Try root (su) if available.
            if (probe.rootAvailable) {
                scriptStarted = true
                val rootOut = runRootShell(script)
                if (rootOut != null) {
                    rawOutput = rootOut
                    channelUsed = "Root (su)"
                }
            }

            // 2. If there was no root or it failed, try local ADB (127.0.0.1:port).
            if (channelUsed.isEmpty()) {
                val port = preferredAdbPort
                    ?: probe.adbOpenPort
                    ?: probe.adbConfiguredPort
                    ?: ClassicAdbChannelOpener.DEFAULT_PORT
                portForCleanup = port

                if (!ClassicAdbChannelOpener.isLocalPortOpen(port, 500)) {
                    return@withContext Outcome.Failed(
                        reason = AppText.get(R.string.adb_err_port_closed, port),
                        technicalDetail = AppText.get(R.string.adb_err_port_closed_hint)
                    )
                }

                try {
                    scriptStarted = true
                    val client = LocalAdbClient(appCtx, "127.0.0.1", port)
                    rawOutput = client.executeShell(script) {
                        onAdbAuthPrompt?.invoke()
                    }
                    channelUsed = "Local ADB (127.0.0.1:$port)"
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val pendingAfterFail = try {
                        restoreAccounts(appCtx, port)
                    } catch (_: Exception) {
                        getPendingRestorePackages(appCtx).toList()
                    }
                    restorationDone = true
                    return@withContext Outcome.Failed(
                        reason = AppText.get(R.string.adb_err_local_connect, port),
                        technicalDetail = e.message ?: e.javaClass.simpleName,
                        failedToReenablePackages = pendingAfterFail,
                        connectFailed = true
                    )
                }
            }

            val result = finalizeActivationOutput(
                appCtx = appCtx,
                pkg = pkg,
                dpm = dpm,
                rawOutput = rawOutput,
                channelUsed = channelUsed,
                portForCleanup = portForCleanup,
                preferRoot = probe.rootAvailable,
                useTlsShutdown = false,
                tlsHostForCleanup = null
            ) {
                restorationDone = true
            }
            return@withContext result
        } finally {
            if (scriptStarted && !restorationDone) {
                withContext(NonCancellable) {
                    try {
                        restoreAccounts(appCtx, portForCleanup)
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    /**
     * Activates Device Owner without a PC or root through the already-paired TLS 1.3 channel of
     * Wireless debugging (`_adb-tls-connect._tcp`).
     */
    suspend fun activateOverTls(
        context: Context,
        host: String,
        connectPort: Int
    ): Outcome = withContext(Dispatchers.IO) {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val pkg = context.packageName
        val adminComponent = ComponentName(context, NivutAdminReceiver::class.java).flattenToString()
        val appCtx = context.applicationContext

        if (dpm.isDeviceOwnerApp(pkg)) {
            applyDefaultPostActivationProtection(appCtx)
            return@withContext Outcome.Activated(
                channel = AppText.get(R.string.adb_channel_already_active),
                temporarilyDisabledPackages = emptyList(),
                failedToReenablePackages = emptyList()
            )
        }

        val script = AuthenticatorPauseScript.buildActivation(pkg, adminComponent)
        var scriptStarted = false
        var restorationDone = false

        try {
            scriptStarted = true
            val (usedHost, rawOutput) = try {
                executeShellTlsWithFallback(appCtx, candidateLocalHosts(host), connectPort, script)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val pendingAfterFail = try {
                    restoreAccounts(
                        context = appCtx,
                        preferredAdbPort = connectPort,
                        preferredAdbHost = host,
                        preferTls = true
                    )
                } catch (_: Exception) {
                    getPendingRestorePackages(appCtx).toList()
                }
                restorationDone = true
                return@withContext Outcome.Failed(
                    reason = AppText.get(R.string.adb_err_tls_connect, connectPort),
                    technicalDetail = e.message ?: e.javaClass.simpleName,
                    failedToReenablePackages = pendingAfterFail,
                    connectFailed = true
                )
            }

            finalizeActivationOutput(
                appCtx = appCtx,
                pkg = pkg,
                dpm = dpm,
                rawOutput = rawOutput,
                channelUsed = "Wireless ADB TLS ($usedHost:$connectPort)",
                portForCleanup = connectPort,
                preferRoot = false,
                useTlsShutdown = true,
                tlsHostForCleanup = usedHost
            ) {
                restorationDone = true
            }
        } finally {
            if (scriptStarted && !restorationDone) {
                withContext(NonCancellable) {
                    try {
                        restoreAccounts(
                            context = appCtx,
                            preferredAdbPort = connectPort,
                            preferredAdbHost = host,
                            preferTls = true
                        )
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    /**
     * Grants privileged permissions (`WRITE_SECURE_SETTINGS`, `ACTIVATE_VPN`, accessibility)
     * on devices that are already Device Owner (e.g. enrolled by QR) over wireless ADB TLS.
     */
    suspend fun grantPrivilegedPermissionsOverTls(
        context: Context,
        host: String,
        connectPort: Int
    ): PrivilegedGrantOutcome = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val pm = PolicyManager(appCtx)
        val script = AuthenticatorPauseScript.buildPrivilegedGrantOnly(appCtx.packageName)

        val (usedHost, rawOutput) = try {
            executeShellTlsWithFallback(appCtx, candidateLocalHosts(host), connectPort, script)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return@withContext PrivilegedGrantOutcome.Failed(
                reason = AppText.get(R.string.adb_err_wireless_connect, connectPort),
                technicalDetail = e.message ?: e.javaClass.simpleName,
                connectFailed = true
            )
        }

        val hasGrant = LocalProvisioningProbe.hasWriteSecureSettings(appCtx) ||
            rawOutput.contains(AuthenticatorPauseScript.MARKER_PRIV_GRANT_DONE)

        closeWirelessAdbSafely(
            context = appCtx,
            adbPort = connectPort,
            preferRoot = false,
            useTlsShutdown = true,
            tlsHost = usedHost
        )
        pm.finishTemporaryDebuggingUnlock()
        try {
            pm.reapplyAllRestrictions()
        } catch (_: Exception) {
        }

        if (hasGrant) {
            PrivilegedGrantOutcome.Granted
        } else {
            PrivilegedGrantOutcome.Failed(
                reason = AppText.get(R.string.adb_err_grant_unconfirmed),
                technicalDetail = rawOutput.take(300)
            )
        }
    }

    private suspend fun finalizeActivationOutput(
        appCtx: Context,
        pkg: String,
        dpm: DevicePolicyManager,
        rawOutput: String,
        channelUsed: String,
        portForCleanup: Int?,
        preferRoot: Boolean,
        useTlsShutdown: Boolean,
        tlsHostForCleanup: String?,
        onRestorationComplete: () -> Unit
    ): Outcome {
        val parsed = AuthenticatorPauseScript.parse(rawOutput)

        val stillDisabled = parsed.failedToReenablePackages.toMutableSet()
        for (p in parsed.disabledPackages) {
            if (!parsed.reenabledPackages.contains(p)) {
                stillDisabled.add(p)
            }
        }
        if (stillDisabled.isNotEmpty()) {
            savePendingRestorePackages(appCtx, stillDisabled)
            val retryResult = restoreAccounts(
                context = appCtx,
                preferredAdbPort = portForCleanup,
                preferredAdbHost = tlsHostForCleanup,
                preferTls = useTlsShutdown
            )
            stillDisabled.clear()
            stillDisabled.addAll(retryResult)
        } else {
            savePendingRestorePackages(appCtx, emptyList())
        }
        onRestorationComplete()

        var becameDo = false
        for (i in 0 until 10) {
            if (dpm.isDeviceOwnerApp(pkg)) {
                becameDo = true
                break
            }
            delay(200)
        }

        if (becameDo) {
            closeWirelessAdbSafely(
                context = appCtx,
                adbPort = portForCleanup,
                preferRoot = preferRoot,
                useTlsShutdown = useTlsShutdown,
                tlsHost = tlsHostForCleanup
            )
            applyDefaultPostActivationProtection(appCtx)
            return Outcome.Activated(
                channel = channelUsed,
                temporarilyDisabledPackages = parsed.disabledPackages,
                failedToReenablePackages = stillDisabled.toList()
            )
        }

        val reason = when {
            parsed.multiUserCount != null && parsed.multiUserCount > 1 ->
                AppText.get(R.string.adb_err_multiuser, parsed.multiUserCount)
            parsed.disableAbortedBeforeDpm ->
                AppText.get(R.string.adb_err_disable_blocked)
            parsed.dpmOutput.contains("Not allowed to set the device owner", ignoreCase = true) -> {
                val skippedHint = if (parsed.skippedDisablePackages.isNotEmpty()) {
                    " " + AppText.get(R.string.adb_err_skipped_hint, parsed.skippedDisablePackages.joinToString(", "))
                } else {
                    ""
                }
                AppText.get(R.string.adb_err_accounts_detected, skippedHint)
            }
            else ->
                AppText.get(R.string.adb_err_dpm_refused)
        }

        return Outcome.Failed(
            reason = reason,
            technicalDetail = parsed.dpmOutput.ifEmpty { rawOutput.take(400) },
            failedToReenablePackages = stillDisabled.toList()
        )
    }

    internal fun candidateLocalHosts(primaryHost: String?): List<String> {
        val clean = primaryHost?.trim()?.takeIf { it.isNotEmpty() }
        return buildList {
            // Loopback first avoids Wi-Fi client isolation (AP isolation); if adbd does not bind on loopback, fall back to the resolved host.
            add("127.0.0.1")
            if (clean != null && clean != "127.0.0.1" && clean != "::1") {
                add(clean)
            }
        }
    }

    private suspend fun executeShellTlsWithFallback(
        context: Context,
        hosts: List<String>,
        port: Int,
        script: String
    ): Pair<String, String> {
        var lastError: Exception? = null
        for (candidate in hosts.distinct()) {
            try {
                val out = LocalAdbClient(context, candidate, port).executeShellOverTls(script)
                return candidate to out
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("No candidate host for ADB TLS")
    }

    suspend fun restoreAccounts(
        context: Context,
        preferredAdbPort: Int? = null,
        preferredAdbHost: String? = null,
        preferTls: Boolean = false
    ): List<String> = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val pending = getPendingRestorePackages(appCtx)
        val script = AuthenticatorPauseScript.buildRestoration(pending)
        val probe = LocalProvisioningProbe.run(appCtx)

        var raw = ""
        if (probe.rootAvailable) {
            raw = runRootShell(script) ?: ""
        }
        if (raw.isEmpty() && preferTls && preferredAdbPort != null) {
            try {
                raw = executeShellTlsWithFallback(
                    appCtx,
                    candidateLocalHosts(preferredAdbHost),
                    preferredAdbPort,
                    script
                ).second
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
        if (raw.isEmpty()) {
            val port = preferredAdbPort
                ?: probe.adbOpenPort
                ?: probe.adbConfiguredPort
                ?: ClassicAdbChannelOpener.DEFAULT_PORT
            if (ClassicAdbChannelOpener.isLocalPortOpen(port, 500)) {
                try {
                    raw = LocalAdbClient(appCtx, "127.0.0.1", port).executeShell(script)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
        }

        if (raw.isBlank()) {
            return@withContext pending.toList()
        }

        val parsed = AuthenticatorPauseScript.parse(raw)
        val remaining = LinkedHashSet<String>(parsed.failedToReenablePackages)
        for (p in pending) {
            if (!parsed.reenabledPackages.contains(p)) {
                remaining.add(p)
            }
        }
        val remainingList = remaining.toList()
        savePendingRestorePackages(appCtx, remainingList)
        remainingList
    }

    private suspend fun closeWirelessAdbSafely(
        context: Context,
        adbPort: Int?,
        preferRoot: Boolean,
        useTlsShutdown: Boolean = false,
        tlsHost: String? = null
    ) {
        val resetScript =
            "setprop service.adb.tcp.port -1 >/dev/null 2>&1 || true; " +
                "setprop persist.adb.tcp.port -1 >/dev/null 2>&1 || true; " +
                "settings put global adb_wifi_enabled 0 >/dev/null 2>&1 || true; " +
                "settings put global adb_enabled 0 >/dev/null 2>&1 || true; " +
                "stop adbd >/dev/null 2>&1 || true"
        var clearedViaShell = false
        if (preferRoot) {
            if (runRootShell(resetScript) != null) {
                clearedViaShell = true
            }
        }
        if (!clearedViaShell && useTlsShutdown && adbPort != null) {
            try {
                // `adb_wifi_enabled 0` shuts adbd down mid-command, so the socket disconnect is expected.
                LocalAdbClient(context, tlsHost ?: "127.0.0.1", adbPort).executeShellOverTls(
                    command = resetScript,
                    connectTimeoutMs = 1_500,
                    authTimeoutMs = 5_000,
                    commandTimeoutMs = 3_000
                )
                clearedViaShell = true
            } catch (_: Exception) {
            }
        }
        if (!clearedViaShell) {
            val port = adbPort ?: ClassicAdbChannelOpener.DEFAULT_PORT
            if (ClassicAdbChannelOpener.isLocalPortOpen(port, 250)) {
                try {
                    LocalAdbClient(context, "127.0.0.1", port).executeShell(
                        command = resetScript,
                        connectTimeoutMs = 1_500,
                        authTimeoutMs = 5_000,
                        commandTimeoutMs = 3_000
                    )
                } catch (_: Exception) {
                }
            }
        }
        try {
            android.provider.Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", 0)
        } catch (_: Exception) {
        }
        try {
            android.provider.Settings.Global.putInt(
                context.contentResolver,
                android.provider.Settings.Global.ADB_ENABLED,
                0
            )
        } catch (_: Exception) {
        }
    }

    private fun applyDefaultPostActivationProtection(context: Context) {
        try {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            if (dpm.isDeviceOwnerApp(context.packageName)) {
                // First setup: starts the 3-day grace period (filtered internet to install and
                // configure). When it ends, Profile 1 or 2 is chosen.
                val pm = PolicyManager(context)
                pm.applyMasterProfile(
                    profileId = EnrollmentProfiles.PROFILE_GRACE,
                    graceDurationMs = org.nivut.app.mdm.GracePeriodManager.GRACE_DURATION_MS,
                    incluirPostAlta = false
                )
            }
        } catch (_: Exception) {
        }
    }

    private fun runRootShell(script: String): String? {
        return try {
            val proc = ProcessBuilder("su", "-c", script)
                .redirectErrorStream(true)
                .start()
            val finished = proc.waitFor(25_000L, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                null
            } else {
                proc.inputStream.bufferedReader().readText()
            }
        } catch (_: Exception) {
            null
        }
    }
}

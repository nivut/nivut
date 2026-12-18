package org.nivut.app.provisioning.adb

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * In-process observable state of wireless ADB provisioning (pairing and TLS connection).
 * Updated by `AdbPairingNotificationService` and observed by the easy-install dialog and the dashboard.
 */
object WirelessProvisioningState {

    enum class Mode {
        ACTIVATE_DEVICE_OWNER,
        GRANT_PRIVILEGED_PERMISSIONS
    }

    enum class Phase {
        IDLE,
        SEARCHING_PAIRING,
        WAITING_PAIRING_CODE,
        PAIRING_IN_PROGRESS,
        CONNECTING_TLS,
        ACTIVATING_DEVICE_OWNER,
        GRANTING_PERMISSIONS,
        SUCCEEDED,
        ERROR
    }

    data class Snapshot(
        val mode: Mode = Mode.ACTIVATE_DEVICE_OWNER,
        val phase: Phase = Phase.IDLE,
        val serviceRunning: Boolean = false,
        val pairingHost: String? = null,
        val pairingPort: Int? = null,
        val connectHost: String? = null,
        val connectPort: Int? = null,
        val statusMessage: String = "",
        val errorMessage: String? = null
    )

    private val _snapshot = MutableStateFlow(Snapshot())
    val snapshot: StateFlow<Snapshot> = _snapshot.asStateFlow()

    fun current(): Snapshot = _snapshot.value

    fun update(transform: (Snapshot) -> Snapshot) {
        _snapshot.value = transform(_snapshot.value)
    }

    fun reset() {
        _snapshot.value = Snapshot()
    }
}

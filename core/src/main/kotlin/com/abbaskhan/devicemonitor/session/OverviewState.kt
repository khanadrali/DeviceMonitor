package com.abbaskhan.devicemonitor.session

import com.abbaskhan.devicemonitor.device.DeviceConnectionState
import com.abbaskhan.devicemonitor.device.DeviceState
import com.abbaskhan.devicemonitor.protocol.DeviceEndpoint

/** This interface to show the status of the discovery service  */
sealed interface DiscoveryState {
    /** Waiting for the answer of the discovery service. */
    data object Loading : DiscoveryState

    /** [devices] may be empty: the service works but knows no devices (FR-01). */
    data class Found(val devices: List<DeviceEndpoint>) : DiscoveryState

    /** The service could not be reached or its answer was unusable. Retry case */
    data class Failed(val reason: String) : DiscoveryState
}

sealed interface SessionLifecycle {
    data object Idle : SessionLifecycle

    /** The session is being created and the devices are being set up. */
    data object Starting : SessionLifecycle

    /** The session is started. */
    data class Recording(val startedAtMs: Long) : SessionLifecycle

    /** Connections are being closed and the last data is being written. */
    data object Stopping : SessionLifecycle
}

/**
 * Everything the two screens show. One immutable snapshot, published at most about 5 times per second (NFR-04).
 *
 * @property devices one entry per device. Before a session they come from the discovery (connection IDLE, no values);
 *   during a session they are the snapshots of the workers.
 * @property storageError why storage is failing right now, or null (A-18).
 * @property notice a message the screen should show once, for example about a session that was cut short.
 */
data class OverviewState(
    val discovery: DiscoveryState = DiscoveryState.Loading,
    val sessionLifecycle: SessionLifecycle = SessionLifecycle.Idle,
    val devices: List<DeviceState> = emptyList(),
    val storageError: String? = null,
    val notice: String? = null
) {
    /** The Start button is enabled only then (FR-02). */
    val canStart: Boolean
        get() = sessionLifecycle == SessionLifecycle.Idle && (discovery as? DiscoveryState.Found)?.devices?.isNotEmpty() == true

    /** The Stop button is enabled only then (FR-02). */
    val canStop: Boolean
        get() = sessionLifecycle is SessionLifecycle.Recording

    /** Number of devices per status, for the summary line (FR-05). */
    val connectionCounts: Map<DeviceConnectionState, Int>
        get() = devices.groupingBy { it.connection }.eachCount()
}

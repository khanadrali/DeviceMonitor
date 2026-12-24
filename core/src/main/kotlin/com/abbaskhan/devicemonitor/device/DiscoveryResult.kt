package com.abbaskhan.devicemonitor.device

import com.abbaskhan.devicemonitor.protocol.DeviceEndpoint

/** Result of asking the discovery service which devices exist. */
sealed interface DiscoveryResult {
    /** The service answered. An empty list is valid: "no devices" (FR-01). */
    data class Found(val devices: List<DeviceEndpoint>) : DiscoveryResult

    /** The service could not be reached or its answer was unusable. [reason] is shown to the user (FR-01). */
    data class Failed(val reason: String) : DiscoveryResult
}

/** Finds the devices (FR-01). The TCP version is in the data module; tests use a fake. */
fun interface DeviceDiscovery {
    suspend fun discover(): DiscoveryResult
}

/**
 * Creates a connector for one device.
 * The session controller uses it to build one worker per device.
 */

fun interface DeviceConnectorFactory {
    fun create(endpoint: DeviceEndpoint): DeviceConnector
}

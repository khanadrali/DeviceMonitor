package com.abbaskhan.devicemonitor.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.abbaskhan.devicemonitor.device.DeviceConnectionState
import com.abbaskhan.devicemonitor.device.DeviceState
import com.abbaskhan.devicemonitor.session.DiscoveryState
import com.abbaskhan.devicemonitor.session.OverviewState
import com.abbaskhan.devicemonitor.session.SessionLifecycle
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.time.Duration.Companion.milliseconds

/** Screen 1 (FR-01, FR-02, FR-04, FR-05): summary line, REC timer, Start/Stop, one card per device. */
@Composable
fun OverviewScreen(
    state: OverviewState,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRetry: () -> Unit,
    onOpenDevice: (String) -> Unit,
) {
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            TopBar(state, onStart, onStop)
            state.notice?.let { Banner(it, MaterialTheme.colorScheme.secondaryContainer) }
            state.storageError?.let {
                Banner(
                    "Storage problem, data is NOT being saved right now: $it",
                    MaterialTheme.colorScheme.errorContainer
                )
            }
            when (val d = state.discovery) {
                DiscoveryState.Loading -> Text("Looking for devices…")
                is DiscoveryState.Failed -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Devices could not be found: ${d.reason}",
                        color = MaterialTheme.colorScheme.error
                    )
                    OutlinedButton(onClick = onRetry) { Text("Retry") }
                }

                is DiscoveryState.Found ->
                    if (d.devices.isEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("The discovery service works, but it reports no devices.")
                            OutlinedButton(
                                onClick = onRetry,
                                enabled = state.sessionLifecycle == SessionLifecycle.Idle
                            ) { Text("Check again") }
                        }
                    } else {
                        LazyVerticalGrid(
                            columns = GridCells.Adaptive(190.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            items(
                                state.devices,
                                key = { it.id }) { DeviceCard(it) { onOpenDevice(it.id) } }
                        }
                    }
            }
        }
    }
}

@Composable
private fun TopBar(state: OverviewState, onStart: () -> Unit, onStop: () -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Column(Modifier.weight(1f)) {
            Text("Device Monitor", style = MaterialTheme.typography.headlineSmall)
            Text(summaryLine(state), style = MaterialTheme.typography.bodyMedium)
        }
        when (val phase = state.sessionLifecycle) {
            is SessionLifecycle.Recording -> {
                // Timer
                val elapsed by produceState(0L, phase.startedAtMs) {
                    while (true) {
                        value = System.currentTimeMillis() - phase.startedAtMs
                        delay(500.milliseconds)
                    }
                }
                Text(
                    "● REC  ${formatDuration(elapsed)}",
                    color = Color(0xFFC62828),
                    fontWeight = FontWeight.Bold
                )
            }

            SessionLifecycle.Starting -> {
                Text("Starting…")
            }

            SessionLifecycle.Stopping -> {
                Text("Stopping, writing data…")
            }

            SessionLifecycle.Idle -> {
                // Nothing.
            }
        }
        Button(onClick = onStart, enabled = state.canStart) { Text("Start") }
        OutlinedButton(onClick = onStop, enabled = state.canStop) { Text("Stop") }
    }
}

private fun summaryLine(state: OverviewState): String {
    if (state.devices.isEmpty()) return "No devices"
    val c = state.connectionCounts
    if (state.sessionLifecycle == SessionLifecycle.Idle) return "${state.devices.size} devices found, no session running"
    fun n(x: DeviceConnectionState) = c[x] ?: 0
    return "${state.devices.size} devices: ${n(DeviceConnectionState.LIVE)} live, ${n(DeviceConnectionState.SILENT)} silent, " +
            "${n(DeviceConnectionState.CONNECTING)} connecting, ${n(DeviceConnectionState.RECONNECTING)} reconnecting"
}

@Composable
private fun Banner(text: String, color: Color) {
    Surface(color = color, shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxWidth()) {
        Text(text, Modifier.padding(10.dp))
    }
}

@Composable
private fun DeviceCard(d: DeviceState, onClick: () -> Unit) {
    val [label, color] = statusStyle(d.connection)
    // Fixed height: every card is equally tall, so an error message cannot push the other rows around.
    Card(
        modifier = Modifier.fillMaxWidth().height(140.dp).clickable(onClick = onClick),
        border = BorderStroke(2.dp, color),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(d.id, fontWeight = FontWeight.Bold)
                d.type?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
            // Status is always a TEXT label, colour only supports it (NFR-06).
            Text(label, color = color, fontWeight = FontWeight.SemiBold)
            val v = d.currentValue
            Text(
                if (v == null) "–" else String.format(Locale.ROOT, "%.1f %s", v, d.unit ?: ""),
                style = MaterialTheme.typography.headlineMedium,
            )
            // One line only; the full text is on the detail screen. The line is always reserved.
            Text(
                d.connectionError ?: " ",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

internal fun statusStyle(c: DeviceConnectionState): Pair<String, Color> = when (c) {
    DeviceConnectionState.IDLE -> "Idle" to Color(0xFF757575)
    DeviceConnectionState.CONNECTING -> "Connecting" to Color(0xFF1565C0)
    DeviceConnectionState.LIVE -> "Live" to Color(0xFF2E7D32)
    DeviceConnectionState.SILENT -> "Silent" to Color(0xFFEF6C00)
    DeviceConnectionState.RECONNECTING -> "Reconnecting" to Color(0xFFC62828)
}

private fun formatDuration(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return String.format(Locale.ROOT, "%02d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
}
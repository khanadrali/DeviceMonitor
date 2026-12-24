package com.abbaskhan.devicemonitor.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.abbaskhan.devicemonitor.device.DeviceState
import java.util.Locale

/** Screen 2 (FR-06, FR-07): header, current value, 30 s min/avg/max and the counters of one device. */
@Composable
fun DeviceDetailScreen(device: DeviceState?, onBack: () -> Unit) {
    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier.padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedButton(onClick = onBack) { Text("← Back to overview") }
            if (device == null) {
                Text("This device is no longer in the list.")
                return@Column
            }
            val [label, color] = statusStyle(device.connection)
            Text(device.id, style = MaterialTheme.typography.headlineSmall)
            Text(label, color = color, fontWeight = FontWeight.SemiBold)
            Text(
                listOfNotNull(
                    device.type,
                    device.unit?.let { "unit $it" },
                    if (device.min != null && device.max != null) "normal range ${fmt(device.min!!)} to ${fmt(device.max!!)}" else null,
                ).joinToString(" · ").ifEmpty { "Type and range are known after the first connection." },
                style = MaterialTheme.typography.bodyMedium,
            )
            device.connectionError?.let { Text(it, color = MaterialTheme.colorScheme.error) }

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text("Current value", style = MaterialTheme.typography.labelLarge)
                    val v = device.currentValue
                    Text(
                        if (v == null) "–" else "${fmt(v)} ${device.unit ?: ""}",
                        style = MaterialTheme.typography.displayMedium,
                    )
                }
            }

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Last 30 seconds", style = MaterialTheme.typography.labelLarge)
                    val w = device.windowStats
                    if (w == null) {
                        Text("No values in the last 30 seconds.")
                    } else {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Stat("Min", fmt(w.min)); Stat("Average", fmt(w.avg)); Stat("Max", fmt(w.max)); Stat("Values", w.count.toString())
                        }
                    }
                }
            }

            val c = device.counters
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Counters since the session started", style = MaterialTheme.typography.labelLarge)
                    CounterRow("Values received", c.valuesReceived)
                    CounterRow("Values outside the normal range", c.outsideRange)
                    CounterRow("Status messages: info", c.infoMessages)
                    CounterRow("Status messages: warning", c.warnMessages)
                    CounterRow("Status messages: error", c.errorMessages)
                    CounterRow("Broken lines (could not be read)", c.brokenLines)
                    CounterRow("Lost values (gap detected)", c.lostLines)
                    CounterRow("Missing values (lost and not recovered)", c.missingValues)
                    CounterRow("Reconnects", c.reconnects)
                    CounterRow("Device restarts", c.deviceRestarts)
                }
            }
        }
    }
}

@Composable
private fun Stat(name: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(name, style = MaterialTheme.typography.labelMedium)
        Text(value, style = MaterialTheme.typography.headlineSmall)
    }
}

@Composable
private fun CounterRow(name: String, value: Long) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(name)
        Text(value.toString(), fontWeight = FontWeight.SemiBold)
    }
}

private fun fmt(v: Double) = String.format(Locale.ROOT, "%.1f", v)

package com.abbaskhan.devicemonitor.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Shown instead of the overview when the session storage cannot be opened at startup. */
@Composable
fun StartupErrorScreen(reason: String, onClose: () -> Unit) {
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Device Monitor", style = MaterialTheme.typography.headlineSmall)
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Storage problem, the app cannot record sessions: $reason", Modifier.padding(10.dp))
            }
            Text("Check the folder .device-monitor in your home directory, then start the app again.")
            OutlinedButton(onClick = onClose) { Text("Close") }
        }
    }
}

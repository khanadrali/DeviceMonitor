package com.abbaskhan.devicemonitor

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.abbaskhan.devicemonitor.device.SystemClock
import com.abbaskhan.devicemonitor.net.TcpDeviceConnector
import com.abbaskhan.devicemonitor.net.TcpDeviceDiscovery
import com.abbaskhan.devicemonitor.session.SessionController
import com.abbaskhan.devicemonitor.storage.DeviceMonitorDatabase
import com.abbaskhan.devicemonitor.storage.SqliteSessionStore
import com.abbaskhan.devicemonitor.ui.DeviceDetailScreen
import com.abbaskhan.devicemonitor.ui.OverviewScreen
import com.abbaskhan.devicemonitor.ui.StartupErrorScreen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path

/** Where the sessions are kept: survives app restarts (FR-16). */
private fun databaseFile(): Path {
    val dir = Path.of(System.getProperty("user.home"), ".device-monitor")
    Files.createDirectories(dir)
    return dir.resolve("sessions.db")
}

fun main() {
    // Without storage nothing can be recorded, so the app shows the reason instead of the overview.
    val db = try {
        DeviceMonitorDatabase.open(databaseFile())
    } catch (e: Exception) {
        showStartupError(e.message ?: e::class.java.simpleName)
        return
    }
    // SupervisorJob: one failing coroutine must not cancel the others.
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val controller = SessionController(
        discovery = TcpDeviceDiscovery("localhost", 7_000),
        deviceConnector = { TcpDeviceConnector("localhost", it.port) },
        store = SqliteSessionStore(db),
        clock = SystemClock,
        scope = scope,
    )
    controller.initialize()

    application {
        val windowState = rememberWindowState(width = 1100.dp, height = 760.dp)
        Window(
            onCloseRequest = {
                // Stop a running session and write everything before the process ends.
                runBlocking { controller.shutdown() }
                scope.cancel()
                db.close()
                exitApplication()
            },
            title = "Device Monitor",
            state = windowState,
        ) {
            App(controller)
        }
    }
}

/** Opens a window that only shows why the storage could not be opened. Returns when the user closes it. */
private fun showStartupError(reason: String) = application {
    Window(
        onCloseRequest = ::exitApplication,
        title = "Device Monitor",
        state = rememberWindowState(width = 700.dp, height = 300.dp),
    ) {
        MaterialTheme { StartupErrorScreen(reason, onClose = ::exitApplication) }
    }
}

@Composable
private fun App(controller: SessionController) {
    val state by controller.state.collectAsState()
    var selected by remember { mutableStateOf<String?>(null) }
    MaterialTheme {
        val id = selected
        if (id == null) {
            OverviewScreen(
                state = state,
                onStart = controller::start,
                onStop = controller::stop,
                onRetry = controller::refreshDiscovery,
                onOpenDevice = { selected = it },
            )
        } else {
            // Looked up in every snapshot, so the detail screen keeps updating while open (FR-06).
            DeviceDetailScreen(state.devices.firstOrNull { it.id == id }, onBack = { selected = null })
        }
    }
}
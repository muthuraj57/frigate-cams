package com.muthuraj.cams.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Switch
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.muthuraj.cams.data.ThemeMode
import com.muthuraj.cams.di.AppGraph
import com.muthuraj.cams.net.Route

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(graph: AppGraph, onBack: () -> Unit, onOpenServer: () -> Unit) {
    val vm = viewModel { SettingsViewModel(graph) }
    val state by vm.state.collectAsState()
    val theme by vm.theme.collectAsState()
    val route by graph.frigate.urls.route.collectAsState()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Section("Account")
            val profile = state.profile
            when {
                profile != null -> {
                    Text(profile.username, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "Role: ${profile.role}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                state.profileError != null -> Text(state.profileError!!, color = MaterialTheme.colorScheme.error)
                else -> Text("Loading…", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            OutlinedButton(onClick = vm::logout, enabled = !state.loggingOut) { Text("Sign out") }

            HorizontalDivider()
            Section("Theme")
            Column(Modifier.selectableGroup()) {
                ThemeMode.entries.forEach { mode ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .selectable(selected = theme == mode, onClick = { vm.setTheme(mode) }, role = Role.RadioButton)
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = theme == mode, onClick = null)
                        Text(
                            when (mode) {
                                ThemeMode.SYSTEM -> "System default"
                                ThemeMode.LIGHT -> "Light"
                                ThemeMode.DARK -> "Dark"
                            },
                            Modifier.padding(start = 12.dp),
                        )
                    }
                }
            }

            HorizontalDivider()
            Section("Playback")
            val muted by graph.appSettings.muted.collectAsState()
            Row(
                Modifier.fillMaxWidth()
                    .toggleable(value = !muted, onValueChange = { graph.appSettings.setMuted(!it) }, role = Role.Switch)
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Sound")
                    Text(
                        "Live, recordings and events on every camera (also the speaker button on a camera)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = !muted, onCheckedChange = null)
            }

            HorizontalDivider()
            Section("Server")
            Text(
                when (route) {
                    Route.LAN -> "Connected via the home network"
                    Route.REMOTE -> "Connected via the remote URL"
                    null -> "Not connected yet"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val endpoints by graph.appSettings.endpoints.collectAsState()
            Text(
                listOfNotNull(endpoints.remoteHost, endpoints.lanHost?.let { "$it (home network)" }).joinToString(", ")
                    .ifEmpty { "No server set" },
                style = MaterialTheme.typography.bodyMedium,
            )
            OutlinedButton(onClick = onOpenServer, modifier = Modifier.testTag("serverSettings")) { Text("Server settings") }

            HorizontalDivider()
            LogsSection()
        }
    }
}

/** Share / clear the app's rolling log (no passwords, tokens or header values in it). */
@Composable
private fun LogsSection() {
    val scope = rememberCoroutineScope()
    val share = com.muthuraj.cams.log.rememberShareLog()
    var note by remember { mutableStateOf<String?>(null) }
    Section("Logs")
    Text(
        "The app's own log (player errors, connections, server status codes) for troubleshooting. " +
            "Passwords, tokens and header values are never written to it.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = {
            scope.launch {
                val path = com.muthuraj.cams.log.AppLog.exportForShare()
                if (path == null) note = "No log yet" else runCatching { share(path) }.onFailure { note = "Can't share: ${it.message}" }
            }
        }) { Text("Share logs") }
        TextButton(onClick = {
            scope.launch {
                com.muthuraj.cams.log.AppLog.clear()
                note = "Logs cleared"
            }
        }) { Text("Clear logs") }
    }
    note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
}

@Composable
private fun Section(title: String) {
    Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
}

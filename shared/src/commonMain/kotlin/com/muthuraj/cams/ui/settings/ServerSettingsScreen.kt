package com.muthuraj.cams.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.muthuraj.cams.di.AppGraph

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServerSettingsScreen(graph: AppGraph, onBack: () -> Unit) {
    val vm = viewModel { ServerSettingsViewModel(graph) }
    val state by vm.state.collectAsState()

    LaunchedEffect(state.saved) { if (state.saved) onBack() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Server settings") },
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
                .padding(16.dp)
                .widthIn(max = 560.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Hint(
                "Where the app reaches your Frigate server (the base URL that serves Frigate's /api and the " +
                    "live HLS streams, see the README). The home network URL is tried first with a short " +
                    "timeout; the remote URL is the fallback.",
            )
            OutlinedTextField(
                value = state.remoteUrl,
                onValueChange = vm::onRemoteUrlChange,
                label = { Text("Remote URL") },
                placeholder = { Text("https://frigate.example.com") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth().testTag("remoteUrl"),
            )
            OutlinedTextField(
                value = state.lanUrl,
                onValueChange = vm::onLanUrlChange,
                label = { Text("Home network URL (optional)") },
                placeholder = { Text("http://192.0.2.10:8972") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth().testTag("lanUrl"),
            )

            Text("Extra request header (optional)", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            Hint(
                "Sent with every request to the remote URL only (never on the home network), e.g. for a " +
                    "Cloudflare WAF rule that lets the app through. Stored encrypted on this device.",
            )
            OutlinedTextField(
                value = state.headerName,
                onValueChange = vm::onHeaderNameChange,
                label = { Text("Header name") },
                placeholder = { Text("X-My-Access-Key") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth().testTag("headerName"),
            )
            OutlinedTextField(
                value = state.headerValue,
                onValueChange = vm::onHeaderValueChange,
                label = { Text("Header value") },
                singleLine = true,
                visualTransformation = if (state.showHeaderValue) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    TextButton(onClick = vm::toggleHeaderValue) { Text(if (state.showHeaderValue) "Hide" else "Show") }
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth().testTag("headerValue"),
            )
            state.headerProblem?.let { Warning(it) }
            if (state.remoteOverHttp) {
                Warning("The remote URL uses plain http: the password, the session and the header would be sent unencrypted. Use https.")
            }
            if (state.headerWithoutRemote) Warning("The header is sent to the remote URL only: without one it is never used.")
            if (state.lanCleartextBlocked) {
                Warning(
                    "This build allows plain http only to its built-in home network host" +
                        (state.cleartextHost?.takeIf { it.isNotEmpty() }?.let { " ($it)" } ?: "") +
                        ": use https for this home network URL, or the generic (public) build.",
                )
            }
            if (state.signedIn) Hint("Changing the server address signs you out.")
            state.error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = vm::save, modifier = Modifier.testTag("saveServer")) { Text("Save") }
                if (state.hasBuiltInServer) {
                    TextButton(onClick = vm::resetToDefaults, enabled = state.overridden || state.dirty) {
                        Text("Reset to defaults")
                    }
                }
            }
            Hint(
                "Cameras are read from the server (your Frigate user's cameras). Each camera's live " +
                    "stream is the go2rtc stream with the camera's name.",
            )
        }
    }
}

@Composable
private fun Warning(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
}

@Composable
private fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

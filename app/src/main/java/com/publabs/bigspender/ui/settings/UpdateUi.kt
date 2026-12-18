package com.publabs.bigspender.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.publabs.bigspender.BuildConfig
import com.publabs.bigspender.ui.appContainer
import kotlinx.coroutines.launch

/** Settings: the GitHub token, a manual check, and the download-and-install button. */
@Composable
fun UpdateSettings() {
    val updater = LocalContext.current.appContainer.updater
    val state by updater.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var token by rememberSaveable { mutableStateOf("") }
    var editing by rememberSaveable { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "GitHub builds the app after every change. With a read-only access token saved here, the app can find, " +
                "download and open the newest build; Android then asks you to confirm the install. The token syncs to the other phone.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!state.hasToken || editing) {
            OutlinedTextField(
                value = token,
                onValueChange = { token = it },
                label = { Text("GitHub access token") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = token.isNotBlank(),
                    onClick = {
                        val value = token
                        token = ""
                        editing = false
                        scope.launch { updater.saveToken(value) }
                    },
                ) { Text("Save token") }
                if (editing) TextButton(onClick = { editing = false; token = "" }) { Text("Cancel") }
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { updater.check() }, enabled = !state.checking && state.downloadPercent == null) {
                    Text(if (state.checking) "Checking" else "Check for updates")
                }
                TextButton(onClick = { editing = true }) { Text("Replace token") }
            }
        }
        val latest = state.latest
        if (state.updateAvailable && latest != null) {
            Text("Build #${latest.build} is available.", style = MaterialTheme.typography.titleSmall)
            if (latest.notes.isNotEmpty()) Text(latest.notes, style = MaterialTheme.typography.bodySmall)
            val percent = state.downloadPercent
            if (percent == null) {
                Button(onClick = updater::downloadAndInstall) { Text("Download and install") }
            } else {
                LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth())
                Text("Downloading: $percent%", style = MaterialTheme.typography.bodySmall)
            }
        }
        state.message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary) }
        Text(
            "This build: " + if (BuildConfig.BUILD_NUMBER > 0) "#${BuildConfig.BUILD_NUMBER}" else "made on the desk PC (any GitHub build counts as newer)",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Checks once when the app opens and offers a newer build. Builds made on the desk PC are not nagged. */
@Composable
fun UpdatePrompt() {
    val updater = LocalContext.current.appContainer.updater
    val state by updater.state.collectAsStateWithLifecycle()
    var dismissed by remember { mutableStateOf(false) }
    LaunchedEffect(state.hasToken) { if (state.hasToken && BuildConfig.BUILD_NUMBER > 0) updater.check(quiet = true) }

    val latest = state.latest
    if (BuildConfig.BUILD_NUMBER <= 0 || dismissed || latest == null || !state.updateAvailable) return
    val percent = state.downloadPercent
    AlertDialog(
        onDismissRequest = { dismissed = true },
        title = { Text("Update available") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Build #${latest.build} is ready (this is #${BuildConfig.BUILD_NUMBER}).")
                if (latest.notes.isNotEmpty()) Text(latest.notes, style = MaterialTheme.typography.bodySmall)
                if (percent != null) {
                    LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth())
                    Text("Downloading: $percent%", style = MaterialTheme.typography.bodySmall)
                }
                state.message?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = { Button(onClick = updater::downloadAndInstall, enabled = percent == null) { Text("Download and install") } },
        dismissButton = { OutlinedButton(onClick = { dismissed = true }) { Text("Later") } },
    )
}

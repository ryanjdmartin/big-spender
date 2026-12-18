package com.publabs.bigspender.ui.importing

import com.publabs.bigspender.domain.notification.ParsedNotification
import com.publabs.bigspender.domain.notification.NotificationParsers
import com.publabs.bigspender.data.model.Direction
import kotlinx.coroutines.flow.first
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.publabs.bigspender.AppContainer
import com.publabs.bigspender.data.entity.Account
import com.publabs.bigspender.data.entity.CapturedNotification
import com.publabs.bigspender.ingest.notification.NotificationAccess
import com.publabs.bigspender.ui.containerViewModel
import com.publabs.bigspender.ui.formatCents
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Plain-text form of captured alerts, for pasting into a message to whoever tunes the parsers. */
object AlertExport {
    fun format(alerts: List<CapturedNotification>, zone: ZoneId = ZoneId.systemDefault()): String =
        alerts.joinToString("\n\n") { one(it, zone) }

    /** Every alert with how the app read it, so a wrong reading can be spotted by someone not holding the phone. */
    fun formatWithReadings(alerts: List<Pair<CapturedNotification, ParsedNotification?>>, zone: ZoneId = ZoneId.systemDefault()): String =
        alerts.joinToString("\n\n") { (alert, parsed) -> one(alert, zone) + "\n" + reading(parsed) }

    fun reading(parsed: ParsedNotification?): String =
        if (parsed == null) {
            "read as: nothing"
        } else {
            "read as: ${if (parsed.direction == Direction.INCOME) "money in" else "money out"} ${formatCents(parsed.amountCents)}, " +
                "merchant \"${parsed.merchant ?: "(none found)"}\", card ending ${parsed.last4 ?: "(none found)"}, by ${parsed.matchedBy}"
        }

    fun one(alert: CapturedNotification, zone: ZoneId = ZoneId.systemDefault()): String = buildString {
        val time = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(Instant.ofEpochMilli(alert.postedAt).atZone(zone).withNano(0))
        append("--- ").append(alert.packageName).append(" | ").append(time)
        append(if (alert.parsedOk) " | parsed" else " | NOT PARSED").append('\n')
        append("title: ").append(alert.title).append('\n')
        append("text: ").append(alert.text)
    }
}

data class BankAlertsState(
    val accessGranted: Boolean = false,
    val alerts: List<CapturedNotification> = emptyList(),
    /** Accounts with a bank app configured: the only apps whose notifications are read. */
    val watched: List<Account> = emptyList(),
    val busy: Boolean = false,
    val message: String? = null,
    /** Text waiting to be handed to the share sheet. */
    val shareText: String? = null,
) {
    val unparsed: Int get() = alerts.count { !it.parsedOk }
}

class BankAlertsViewModel(private val container: AppContainer) : ViewModel() {
    private data class Local(
        val granted: Boolean = false,
        val busy: Boolean = false,
        val message: String? = null,
        val shareText: String? = null,
    )

    private val local = MutableStateFlow(Local())

    val state: StateFlow<BankAlertsState> = combine(
        container.notifications.observeRecent(),
        container.accounts.observeAll(),
        local,
    ) { alerts, accounts, l ->
        BankAlertsState(
            accessGranted = l.granted,
            alerts = alerts,
            watched = accounts.filter { !it.notificationPackage.isNullOrBlank() },
            busy = l.busy,
            message = l.message,
            shareText = l.shareText,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), BankAlertsState())

    fun accessChecked(granted: Boolean) = local.update { it.copy(granted = granted) }

    fun reparse(alert: CapturedNotification) = launchAction {
        val transaction = container.notificationIngestor.reparse(alert.id)
        if (transaction != null) {
            "Understood now: ${transaction.merchant.ifBlank { transaction.rawDescription }}, ${formatCents(transaction.amountCents)}."
        } else {
            "Still not understood. Send the raw text to the developer."
        }
    }

    fun reparseAll() = launchAction {
        val unparsed = container.notifications.getUnparsed()
        val fixed = unparsed.count { container.notificationIngestor.reparse(it.id) != null }
        "$fixed of ${plural(unparsed.size, "alert")} understood now."
    }

    fun shareUnparsed() {
        viewModelScope.launch {
            val unparsed = container.notifications.getUnparsed()
            if (unparsed.isEmpty()) {
                local.update { it.copy(message = "There are no unparsed alerts.") }
            } else {
                local.update { it.copy(shareText = AlertExport.format(unparsed)) }
            }
        }
    }

    /** All captured alerts with how each is read now: for checking a bank nobody has written patterns for. */
    fun shareAll() {
        viewModelScope.launch {
            val alerts = container.notifications.observeRecent().first()
            if (alerts.isEmpty()) {
                local.update { it.copy(message = "Nothing has been captured yet.") }
                return@launch
            }
            val read = alerts.map { alert ->
                val institution = container.accounts.findByNotificationPackage(alert.packageName).firstOrNull()?.institution
                alert to NotificationParsers.parse(institution, alert.title, alert.text)
            }
            local.update { it.copy(shareText = AlertExport.formatWithReadings(read)) }
        }
    }

    fun shareHandled() = local.update { it.copy(shareText = null) }
    fun messageShown() = local.update { it.copy(message = null) }
    fun say(message: String) = local.update { it.copy(message = message) }

    private fun launchAction(block: suspend () -> String) {
        if (local.value.busy) return
        local.update { it.copy(busy = true) }
        viewModelScope.launch {
            try {
                val message = block()
                local.update { it.copy(message = message) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                local.update { it.copy(message = e.message ?: "That did not work.") }
            } finally {
                local.update { it.copy(busy = false) }
            }
        }
    }
}

@Composable
fun BankAlertsScreen(onBack: () -> Unit) {
    val vm = containerViewModel { BankAlertsViewModel(it) }
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    MessageEffect(state.message, snackbar, vm::messageShown)

    // There is no callback for this permission: re-check whenever the screen comes back.
    LifecycleResumeEffect(Unit) {
        val granted = NotificationAccess.isGranted(context)
        if (granted) NotificationAccess.requestRebind(context)
        vm.accessChecked(granted)
        onPauseOrDispose { }
    }

    LaunchedEffect(state.shareText) {
        val text = state.shareText ?: return@LaunchedEffect
        vm.shareHandled()
        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "Big Spender: unparsed bank alerts")
            .putExtra(Intent.EXTRA_TEXT, text)
        runCatching { context.startActivity(Intent.createChooser(send, "Share bank alerts")) }
            .onFailure { vm.say("No app can share text on this phone.") }
    }

    FeatureScaffold(title = "Bank alerts", onBack = onBack, snackbar = snackbar) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(bottom = 24.dp)) {
            item(key = "status") {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = if (state.accessGranted) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                    ),
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            if (state.accessGranted) "Alert capture is on" else "Alert capture is off",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            "When your bank app posts a purchase alert, Big Spender records it straight away as a pending " +
                                "transaction, and the statement row completes it later. Only notifications from the bank apps " +
                                "set on your accounts are read; everything else is ignored unseen and nothing leaves the phone. " +
                                "The alert text is kept for 90 days so the parsers can be improved.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            if (state.watched.isEmpty()) {
                                "No bank app is set on any account yet, so nothing would be captured. Set one under More > Accounts."
                            } else {
                                "Watching: " + state.watched.joinToString { "${it.name} (${it.notificationPackage})" }
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Button(onClick = {
                            runCatching { context.startActivity(NotificationAccess.settingsIntent()) }
                                .onFailure { vm.say("Open Settings > Notifications > Notification access and enable Big Spender.") }
                        }) {
                            Text(if (state.accessGranted) "Notification access settings" else "Turn on in system settings")
                        }
                    }
                }
            }
            item(key = "header") {
                Column {
                    SectionHeader("Captured alerts")
                    if (state.unparsed > 0) {
                        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = vm::shareUnparsed) { Text("Share all unparsed as text") }
                            TextButton(onClick = vm::reparseAll, enabled = !state.busy) { Text("Reparse all") }
                        }
                    }
                    if (state.alerts.isNotEmpty()) {
                        TextButton(onClick = vm::shareAll, modifier = Modifier.padding(horizontal = 8.dp)) {
                            Text("Share all alerts, with how each was read")
                        }
                    }
                    if (state.alerts.isEmpty()) {
                        Text(
                            "Nothing captured yet.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp),
                        )
                    }
                }
            }
            items(state.alerts, key = { it.id }) { alert ->
                AlertCard(
                    alert = alert,
                    busy = state.busy,
                    onCopy = {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        clipboard?.setPrimaryClip(ClipData.newPlainText("Bank alert", AlertExport.one(alert)))
                        vm.say("Raw text copied.")
                    },
                    onReparse = { vm.reparse(alert) },
                )
            }
        }
    }
}

@Composable
private fun AlertCard(alert: CapturedNotification, busy: Boolean, onCopy: () -> Unit, onReparse: () -> Unit) {
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row {
                Text(
                    if (alert.parsedOk) "Parsed" else "Not parsed",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (alert.parsedOk) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    DateText.dateTime(alert.postedAt),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(alert.packageName, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            SelectionContainer {
                Column {
                    if (alert.title.isNotBlank()) {
                        Text(alert.title, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
                    }
                    Text(alert.text, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onCopy) { Text("Copy raw text") }
                if (!alert.parsedOk) TextButton(onClick = onReparse, enabled = !busy) { Text("Reparse") }
            }
        }
    }
}

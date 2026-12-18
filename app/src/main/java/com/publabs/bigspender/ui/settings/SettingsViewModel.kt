package com.publabs.bigspender.ui.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.publabs.bigspender.AppContainer
import com.publabs.bigspender.ai.AiUsageSnapshot
import com.publabs.bigspender.data.entity.HouseholdSettings
import com.publabs.bigspender.data.model.TransactionFilter
import com.publabs.bigspender.domain.reconcile.ReconciliationConfig
import com.publabs.bigspender.domain.reconcile.ReconciliationService
import com.publabs.bigspender.sync.HouseholdState
import com.publabs.bigspender.sync.InviteCodes
import com.publabs.bigspender.sync.SyncState
import com.publabs.bigspender.sync.User
import com.publabs.bigspender.ui.importing.plural
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The long-running actions of the Settings screen; each disables its own button while it runs. */
enum class SettingsOp { SIGN_IN, HOUSEHOLD, SYNC, SAVE_KEY, SAVE_MODELS, TEST, KEYWORDS, CATEGORIZE, EXCLUSIONS, EXPORT }

data class SettingsUiState(
    val loading: Boolean = true,
    /** False when the build has no Firebase configuration: sync is unavailable, everything else works. */
    val syncConfigured: Boolean = false,
    val user: User? = null,
    val household: HouseholdState = HouseholdState.Unavailable,
    val householdProblem: String? = null,
    val sync: SyncState = SyncState.Disabled,
    val settings: HouseholdSettings = HouseholdSettings(),
    val usage: AiUsageSnapshot = AiUsageSnapshot(),
    val keywords: List<String> = emptyList(),
    /** False while the built-in keyword list is in use. */
    val keywordsCustom: Boolean = false,
    val running: Set<SettingsOp> = emptySet(),
    val message: String? = null,
    /** Result line of the last "Test connection" and whether it succeeded. */
    val connection: Pair<Boolean, String>? = null,
    /** A CSV file ready for the share sheet. */
    val exportFile: File? = null,
) {
    /** Last four characters of the saved key, for "a key is saved (…abcd)". Never the key itself. */
    val keyHint: String? = settings.claudeApiKey?.takeIf { it.isNotBlank() }?.takeLast(4)
}

class SettingsViewModel(private val container: AppContainer) : ViewModel() {
    private data class Local(
        val running: Set<SettingsOp> = emptySet(),
        val message: String? = null,
        val connection: Pair<Boolean, String>? = null,
        val exportFile: File? = null,
    )

    private val local = MutableStateFlow(Local())

    private class SyncInfo(val user: User?, val household: HouseholdState, val sync: SyncState, val problem: String?)

    private val account = combine(container.auth.currentUser, container.household.state, container.syncEngine.state, container.household.problem, ::SyncInfo)

    private class Stored(val settings: HouseholdSettings, val keywords: List<String>, val custom: Boolean)

    private val stored = container.settings.observe().map { settings ->
        val custom = ReconciliationService.reimbursementKeywordsFrom(settings.extras)
        Stored(settings, custom ?: ReconciliationConfig.DEFAULT_REIMBURSEMENT_KEYWORDS, custom != null)
    }

    val state: StateFlow<SettingsUiState> = combine(account, stored, container.ai.usage.snapshot, local) { a, s, usage, l ->
        SettingsUiState(
            loading = false,
            syncConfigured = container.auth.isConfigured,
            user = a.user,
            household = a.household,
            householdProblem = a.problem,
            sync = a.sync,
            settings = s.settings,
            usage = usage,
            keywords = s.keywords,
            keywordsCustom = s.custom,
            running = l.running,
            message = l.message,
            connection = l.connection,
            exportFile = l.exportFile,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsUiState())

    // ---- sync ------------------------------------------------------------------------------------

    /** [activityContext] must be the Activity: Google's account chooser needs one. It is not kept. */
    fun signIn(activityContext: Context) = launchOp(SettingsOp.SIGN_IN) {
        container.auth.signIn(activityContext).fold(
            onSuccess = { "Signed in as ${it.displayName ?: it.email ?: "your Google account"}." },
            onFailure = { it.message ?: "Sign-in did not complete." },
        )
    }

    fun signOut() = launchOp(SettingsOp.SIGN_IN) {
        container.auth.signOut()
        "Signed out. Your data stays on this phone."
    }

    fun createHousehold() = launchOp(SettingsOp.HOUSEHOLD) {
        container.household.create().fold(
            onSuccess = { "Household created. Share the invite code with your partner." },
            onFailure = { it.message ?: "The household could not be created." },
        )
    }

    fun joinHousehold(code: String) = launchOp(SettingsOp.HOUSEHOLD) {
        if (InviteCodes.normalize(code) == null) {
            "That is not a valid invite code. It has ${InviteCodes.LENGTH} letters and digits."
        } else {
            container.household.join(code).fold(
                onSuccess = { "Joined. Syncing starts now." },
                onFailure = { it.message ?: "Could not join with that code." },
            )
        }
    }

    fun leaveHousehold() = launchOp(SettingsOp.HOUSEHOLD) {
        container.household.leave().fold(
            onSuccess = { "You left the household. Your data stays on this phone." },
            onFailure = { it.message ?: "Could not leave the household." },
        )
    }

    fun newInviteCode() = launchOp(SettingsOp.HOUSEHOLD) {
        container.household.newInviteCode().fold(
            onSuccess = { "New invite code: ${InviteCodes.format(it)}. The old one no longer works." },
            onFailure = { it.message ?: "Could not make a new code." },
        )
    }

    fun syncNow() = launchOp(SettingsOp.SYNC) {
        container.syncEngine.syncNow()
        when (val s = container.syncEngine.state.value) {
            is SyncState.Error -> "Sync failed: ${s.message}"
            SyncState.Disabled -> "Sync is off."
            else -> "Synced."
        }
    }

    // ---- Claude ----------------------------------------------------------------------------------

    /** Saves (or with a blank value removes) the API key. The key is never logged or echoed. */
    fun saveApiKey(key: String) = launchOp(SettingsOp.SAVE_KEY) {
        container.settings.setClaudeApiKey(key)
        local.update { it.copy(connection = null) }
        if (key.isBlank()) "API key removed." else "API key saved."
    }

    fun saveModels(fast: String, smart: String) = launchOp(SettingsOp.SAVE_MODELS) {
        val newFast = fast.trim().ifEmpty { HouseholdSettings.DEFAULT_MODEL_FAST }
        val newSmart = smart.trim().ifEmpty { HouseholdSettings.DEFAULT_MODEL_SMART }
        container.settings.save { it.copy(claudeModelFast = newFast, claudeModelSmart = newSmart) }
        local.update { it.copy(connection = null) }
        "Model names saved."
    }

    fun testConnection() = launchOp(SettingsOp.TEST) {
        val result = container.ai.testConnection()
        val line = result.fold(onSuccess = { it }, onFailure = { it.message?.takeIf(String::isNotBlank) ?: "The connection test failed." })
        local.update { it.copy(connection = result.isSuccess to line) }
        null
    }

    fun resetUsage() {
        container.ai.usage.reset()
        local.update { it.copy(message = "Usage counters reset.") }
    }

    // ---- reconciliation --------------------------------------------------------------------------

    /** [keywords] null restores the built-in list. */
    fun setKeywords(keywords: List<String>?) = launchOp(SettingsOp.KEYWORDS) {
        container.reconciliationService.setReimbursementKeywords(keywords)
        if (keywords == null) "Default keywords restored." else null
    }

    // ---- data ------------------------------------------------------------------------------------

    fun recategorize() = launchOp(SettingsOp.CATEGORIZE) {
        val r = container.categorization.categorizeAll()
        if (r.examined == 0) {
            "Every transaction already has a category."
        } else {
            buildString {
                append("Looked at ${plural(r.examined, "uncategorised transaction")}: ")
                append("${r.byIndex} from learned merchants, ${r.byRule} from rules, ${r.byAi} from Claude; ")
                append("${r.stillUncategorized} still uncategorised.")
                if (r.lowConfidence.isNotEmpty()) append(" Claude was unsure about ${plural(r.lowConfidence.size, "merchant")}.")
                r.aiError?.let { append(" Claude could not be asked: $it") }
            }
        }
    }

    fun reapplyExclusions() = launchOp(SettingsOp.EXCLUSIONS) {
        val r = container.exclusions.reapplyAll()
        if (r.excluded == 0 && r.reincluded == 0) {
            "Nothing changed: every transaction already follows the exclusion rules."
        } else {
            "${plural(r.excluded, "transaction")} excluded, ${r.reincluded} re-included."
        }
    }

    /** Writes the CSV into the cache directory [exportDir]; the screen then opens the share sheet. */
    fun exportCsv(exportDir: File) = launchOp(SettingsOp.EXPORT) {
        val transactions = container.transactions.query(TransactionFilter(limit = Int.MAX_VALUE))
        if (transactions.isEmpty()) return@launchOp "There are no transactions to export yet."
        val accounts = container.accounts.getAll(includeArchived = true).associate { it.id to it.name }
        val categories = container.categories.getTree(includeArchived = true).flatMap { node ->
            node.subcategories.map { it.id to CsvCategory(node.category.name, it.name) }
        }.toMap()
        val splits = container.transactionSplits.getForTransactions(transactions.map { it.id })
        val csv = CsvExport.build(transactions, accounts, categories, splits)
        val file = withContext(Dispatchers.IO) {
            exportDir.mkdirs()
            // Old exports are dropped: each one is a full copy of the household's transactions.
            exportDir.listFiles()?.forEach { it.delete() }
            File(exportDir, "big-spender-${LocalDate.now()}.csv").also { it.writeText(csv, Charsets.UTF_8) }
        }
        local.update { it.copy(exportFile = file) }
        null
    }

    fun exportHandled() = local.update { it.copy(exportFile = null) }
    fun messageShown() = local.update { it.copy(message = null) }
    fun say(message: String) = local.update { it.copy(message = message) }

    /** Runs [block] once at a time per [op]; its result (if any) is shown as a message. Failures become messages. */
    private fun launchOp(op: SettingsOp, block: suspend () -> String?) {
        if (op in local.value.running) return
        local.update { it.copy(running = it.running + op) }
        viewModelScope.launch {
            try {
                val message = block()
                if (message != null) local.update { it.copy(message = message) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                local.update { it.copy(message = e.message?.takeIf(String::isNotBlank) ?: "That did not work.") }
            } finally {
                local.update { it.copy(running = it.running - op) }
            }
        }
    }
}

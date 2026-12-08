package com.publabs.bigspender.ingest

import com.publabs.bigspender.data.repo.SettingsRepository
import com.publabs.bigspender.domain.csv.CsvMapping
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** The column layout that worked for one account's export, so the next file needs no questions. */
@Serializable
data class RememberedCsvMapping(
    /** `CsvAnalysis.signature` of the file: its header names, or its shape when it has no header. */
    val signature: String,
    val accountId: String,
    val mapping: CsvMapping,
    val savedAt: Long = 0,
)

/**
 * Layouts of committed CSV imports, one per account and file signature. They live in
 * `HouseholdSettings.extras` (key [EXTRAS_KEY]), so they sync: a layout confirmed on one phone
 * is known on the other.
 */
class CsvMappingStore(
    private val settings: SettingsRepository,
    private val now: () -> Long = System::currentTimeMillis,
) {
    suspend fun all(): List<RememberedCsvMapping> = read(settings.get().extras)

    suspend fun remember(entries: List<RememberedCsvMapping>) {
        if (entries.isEmpty()) return
        settings.save { current ->
            val known = read(current.extras)
            // A layout that is already remembered as it is, is left alone (no write, nothing to sync).
            val fresh = entries.distinctBy { it.signature to it.accountId }
                .filterNot { new -> known.any { it.signature == new.signature && it.accountId == new.accountId && it.mapping == new.mapping } }
                .map { it.copy(savedAt = now()) }
            if (fresh.isEmpty()) return@save current
            val kept = known.filterNot { old -> fresh.any { it.signature == old.signature && it.accountId == old.accountId } }
            val merged = (kept + fresh).sortedByDescending { it.savedAt }.take(MAX_ENTRIES)
            val extras = runCatching { JSON.parseToJsonElement(current.extras) as JsonObject }.getOrDefault(JsonObject(emptyMap()))
            current.copy(extras = JsonObject(extras + (EXTRAS_KEY to JSON.encodeToJsonElement(LIST, merged))).toString())
        }
    }

    private fun read(extras: String): List<RememberedCsvMapping> = runCatching {
        val element = (JSON.parseToJsonElement(extras) as JsonObject)[EXTRAS_KEY] ?: return emptyList()
        JSON.decodeFromJsonElement(LIST, element)
    }.getOrDefault(emptyList())

    companion object {
        const val EXTRAS_KEY = "csvMappings"
        private const val MAX_ENTRIES = 40
        private val LIST = ListSerializer(RememberedCsvMapping.serializer())
        private val JSON = Json { ignoreUnknownKeys = true }
    }
}

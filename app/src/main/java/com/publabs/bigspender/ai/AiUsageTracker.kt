package com.publabs.bigspender.ai

import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Token counts of one API response (`usage` in the Messages API). */
internal data class TokenUsage(
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val cacheReadTokens: Long = 0,
    val cacheWriteTokens: Long = 0,
)

/** Where the usage counters survive a restart: one small JSON string. */
internal interface UsageStore {
    fun load(): String?
    fun save(json: String)

    class InMemory(private var value: String? = null) : UsageStore {
        override fun load(): String? = value
        override fun save(json: String) {
            value = json
        }
    }

    class Prefs(private val prefs: () -> SharedPreferences) : UsageStore {
        override fun load(): String? = prefs().getString(KEY, null)
        override fun save(json: String) = prefs().edit().putString(KEY, json).apply()

        private companion object {
            const val KEY = "usage_v1"
        }
    }
}

/**
 * Per-feature token counters, kept in memory and written through to [store] after every request.
 * Per phone (not synced): each phone shows what it has used itself.
 */
internal class AiUsageTracker(
    private val store: UsageStore,
    private val now: () -> Long = System::currentTimeMillis,
) : AiUsage {
    private val current = MutableStateFlow(AiUsageSnapshot())
    private var loaded = false

    /** Loaded lazily so that building the services does no disk I/O. */
    override val snapshot: StateFlow<AiUsageSnapshot>
        get() {
            ensureLoaded()
            return current
        }

    @Synchronized
    fun record(feature: AiFeature, usage: TokenUsage) {
        ensureLoaded()
        val before = current.value
        val old = before.byFeature[feature] ?: AiFeatureUsage()
        val updated = AiFeatureUsage(
            requests = old.requests + 1,
            inputTokens = old.inputTokens + usage.inputTokens,
            outputTokens = old.outputTokens + usage.outputTokens,
            cacheReadTokens = old.cacheReadTokens + usage.cacheReadTokens,
            cacheWriteTokens = old.cacheWriteTokens + usage.cacheWriteTokens,
        )
        val next = AiUsageSnapshot(before.byFeature + (feature to updated), before.sinceMs ?: now())
        current.value = next
        runCatching { store.save(encode(next)) }
    }

    @Synchronized
    override fun reset() {
        loaded = true
        current.value = AiUsageSnapshot()
        runCatching { store.save(encode(current.value)) }
    }

    @Synchronized
    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        current.value = runCatching { store.load()?.let(::decode) }.getOrNull() ?: AiUsageSnapshot()
    }

    private fun encode(snapshot: AiUsageSnapshot): String = buildJsonObject {
        snapshot.sinceMs?.let { put("since", it) }
        put(
            "features",
            buildJsonObject {
                snapshot.byFeature.forEach { (feature, u) ->
                    put(
                        feature.name,
                        buildJsonObject {
                            put("requests", u.requests)
                            put("input", u.inputTokens)
                            put("output", u.outputTokens)
                            put("cacheRead", u.cacheReadTokens)
                            put("cacheWrite", u.cacheWriteTokens)
                        },
                    )
                }
            },
        )
    }.toString()

    private fun decode(text: String): AiUsageSnapshot {
        val root = Json.parseToJsonElement(text) as JsonObject
        val features = root.obj("features").orEmpty().mapNotNull { (name, value) ->
            val feature = AiFeature.entries.firstOrNull { it.name == name } ?: return@mapNotNull null
            val o = value as? JsonObject ?: return@mapNotNull null
            feature to AiFeatureUsage(
                requests = o.long("requests") ?: 0,
                inputTokens = o.long("input") ?: 0,
                outputTokens = o.long("output") ?: 0,
                cacheReadTokens = o.long("cacheRead") ?: 0,
                cacheWriteTokens = o.long("cacheWrite") ?: 0,
            )
        }.toMap()
        return AiUsageSnapshot(features, root.long("since"))
    }
}

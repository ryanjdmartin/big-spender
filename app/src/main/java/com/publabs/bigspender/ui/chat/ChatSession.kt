package com.publabs.bigspender.ui.chat

import com.publabs.bigspender.AppContainer
import com.publabs.bigspender.ai.ChartPoint
import com.publabs.bigspender.ai.ChartSeries
import com.publabs.bigspender.ai.ChartSpec
import com.publabs.bigspender.ai.ChartType
import com.publabs.bigspender.ai.ChatAnswer
import com.publabs.bigspender.ai.ChatTurn
import com.publabs.bigspender.ai.ActionKind
import com.publabs.bigspender.ai.ActionStatus
import com.publabs.bigspender.ai.ProposedAction
import com.publabs.bigspender.data.entity.CategoryRule
import kotlinx.serialization.builtins.ListSerializer
import com.publabs.bigspender.data.model.ChatRole
import com.publabs.bigspender.ui.importing.PerContainer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/**
 * How an assistant answer is stored in `ChatMessage.content`: the text, then (when the answer has
 * a chart) a separator line and the chart as JSON, then (when it proposed changes) another
 * separator and the proposals with their status. The table has one text column and is local to
 * the phone, so this keeps charts across restarts without a schema change.
 */
object ChatContentCodec {
    /** ASCII "record separator": never appears in model text. */
    private const val MARK = "\n\u001Echart:"

    private const val ACTIONS_MARK = "\n\u001Eactions:"
    private val json = Json { ignoreUnknownKeys = true }

    fun encode(answer: ChatAnswer): String {
        val body = encodeChart(answer)
        if (answer.actions.isEmpty()) return body
        return body + ACTIONS_MARK + json.encodeToString(ListSerializer(ProposedAction.serializer()), answer.actions)
    }

    private fun encodeChart(answer: ChatAnswer): String {
        val chart = answer.chart ?: return answer.text
        val json = buildJsonObject {
            put("type", chart.type.name)
            put("title", chart.title)
            put(
                "series",
                buildJsonArray {
                    chart.series.forEach { series ->
                        add(
                            buildJsonObject {
                                put("name", series.name)
                                put(
                                    "points",
                                    buildJsonArray {
                                        series.points.forEach { p ->
                                            add(buildJsonObject {
                                                put("label", p.label)
                                                put("value", p.valueCents)
                                            })
                                        }
                                    },
                                )
                            },
                        )
                    }
                },
            )
        }
        return answer.text + MARK + json.toString()
    }

    /** Never throws: a chart or proposals that cannot be read are dropped and the text kept. */
    fun decode(content: String): ChatAnswer {
        val at = content.indexOf(ACTIONS_MARK)
        if (at < 0) return decodeChart(content)
        val actions = runCatching {
            json.decodeFromString(ListSerializer(ProposedAction.serializer()), content.substring(at + ACTIONS_MARK.length))
        }.getOrDefault(emptyList())
        return decodeChart(content.substring(0, at)).copy(actions = actions)
    }

    /** The answer as the model should see it in later questions: its text, then what became of its proposals. */
    fun historyText(answer: ChatAnswer): String {
        if (answer.actions.isEmpty()) return answer.text
        val notes = answer.actions.joinToString("\n") { a ->
            val state = when (a.status) {
                ActionStatus.PENDING -> "not decided yet"
                ActionStatus.DONE -> "confirmed and applied"
                ActionStatus.DISMISSED -> "dismissed by the user"
                ActionStatus.FAILED -> "confirmed but failed: ${a.outcome.orEmpty()}"
            }
            "[Proposed: ${a.title} - $state]"
        }
        return answer.text + "\n\n" + notes
    }

    private fun decodeChart(content: String): ChatAnswer {
        val at = content.indexOf(MARK)
        if (at < 0) return ChatAnswer(content)
        val text = content.substring(0, at)
        val chart = runCatching { chartFrom(Json.parseToJsonElement(content.substring(at + MARK.length)).jsonObject) }.getOrNull()
        return ChatAnswer(text, chart)
    }

    private fun chartFrom(json: JsonObject): ChartSpec = ChartSpec(
        type = ChartType.valueOf(json.getValue("type").jsonPrimitive.content),
        title = json.getValue("title").jsonPrimitive.content,
        series = json.getValue("series").jsonArray.map { s ->
            ChartSeries(
                name = s.jsonObject.getValue("name").jsonPrimitive.content,
                points = s.jsonObject.getValue("points").jsonArray.map { p ->
                    ChartPoint(p.jsonObject.getValue("label").jsonPrimitive.content, p.jsonObject.getValue("value").jsonPrimitive.long)
                },
            )
        },
    )
}

/** Carries out a proposal the user confirmed, through the same services the screens use. */
object AssistantActions {
    /** @return a short line saying what was done. Throws when it cannot be done. */
    suspend fun apply(container: AppContainer, action: ProposedAction): String = when (action.kind) {
        ActionKind.CATEGORIZE -> {
            val subcategoryId = requireNotNull(action.subcategoryId) { "The proposal has no category." }
            var done = 0
            var others = 0
            action.transactionIds.forEach { id ->
                val result = container.categorization.setManualCategory(
                    id, subcategoryId, applyToSameMerchant = action.teach, teach = action.teach,
                )
                if (result != null) {
                    done++
                    others += result.alsoCategorized.size
                }
            }
            check(done > 0) { "Those transactions no longer exist." }
            "Filed $done" + if (others > 0) ", and $others more from the same merchants." else "."
        }
        ActionKind.EXCLUDE, ActionKind.INCLUDE -> {
            val exclude = action.kind == ActionKind.EXCLUDE
            val done = action.transactionIds.count { container.exclusions.setManuallyExcluded(it, exclude) != null }
            check(done > 0) { "Those transactions no longer exist." }
            if (exclude) "Left $done out of totals." else "$done back in totals."
        }
        ActionKind.LINK -> {
            val type = requireNotNull(action.linkType) { "The proposal has no link type." }
            container.reconciliationService.linkManually(type, action.transactionIds, reason = "Suggested by the assistant")
            "Linked. It can be undone under Transfers & payments."
        }
        ActionKind.ADD_RULE -> {
            val pattern = requireNotNull(action.pattern?.takeIf { it.isNotBlank() }) { "The proposal has no rule text." }
            val subcategoryId = requireNotNull(action.subcategoryId) { "The proposal has no category." }
            container.categoryRules.upsert(
                CategoryRule(pattern = pattern, subcategoryId = subcategoryId, note = "Added by the assistant"),
            )
            val filed = container.categorization.categorizeAll(useAi = false).byRule
            "Rule added" + if (filed > 0) "; it filed $filed transactions." else "."
        }
    }
}

/**
 * The conversation in flight. Lives per process (not per screen) so an answer that takes a while
 * still arrives, and is stored, when the user has left the chat screen.
 */
class ChatSession(private val container: AppContainer) {
    private val _sending = MutableStateFlow(false)
    val sending: StateFlow<Boolean> = _sending.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)

    /** Why the last question got no answer; cleared by the next attempt. */
    val error: StateFlow<String?> = _error.asStateFlow()

    /** Stores [question] and asks it. */
    fun send(question: String) {
        val text = question.trim()
        if (text.isNotEmpty()) launch(newQuestion = text)
    }

    /** Asks the last stored question again (it has no answer yet). */
    fun retry() = launch(newQuestion = null)

    fun clearError() {
        _error.value = null
    }

    private val decisions = Mutex()
    private val _deciding = MutableStateFlow<Set<String>>(emptySet())

    /** "messageId/actionId" of proposals being applied right now. */
    val deciding: StateFlow<Set<String>> = _deciding.asStateFlow()

    /** The user's answer to a proposal: apply it ([confirm]) or dismiss it. Either way it is recorded on the message. */
    fun decide(messageId: String, actionId: String, confirm: Boolean) {
        val key = "$messageId/$actionId"
        if (key in _deciding.value) return
        _deciding.update { it + key }
        container.appScope.launch {
            // One decision at a time: each rewrites the whole stored answer.
            try { decisions.withLock {
                val message = container.chat.getRecent(DECIDABLE_MESSAGES).firstOrNull { it.id == messageId } ?: return@withLock
                val answer = ChatContentCodec.decode(message.content)
                val action = answer.actions.firstOrNull { it.id == actionId && it.status == ActionStatus.PENDING } ?: return@withLock
                val decided = if (!confirm) {
                    action.copy(status = ActionStatus.DISMISSED)
                } else {
                    try {
                        action.copy(status = ActionStatus.DONE, outcome = AssistantActions.apply(container, action))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        action.copy(status = ActionStatus.FAILED, outcome = e.message?.takeIf { it.isNotBlank() } ?: "It could not be applied.")
                    }
                }
                val updated = answer.copy(actions = answer.actions.map { if (it.id == actionId) decided else it })
                container.chat.replaceContent(message, ChatContentCodec.encode(updated))
            } } finally {
                _deciding.update { it - key }
            }
        }
    }

    private fun launch(newQuestion: String?) {
        if (!_sending.compareAndSet(expect = false, update = true)) return
        _error.value = null
        container.appScope.launch {
            try {
                var earlier = container.chat.getRecent(HISTORY_MESSAGES)
                val question = if (newQuestion != null) {
                    container.chat.append(ChatRole.USER, newQuestion)
                    newQuestion
                } else {
                    val last = earlier.lastOrNull()?.takeIf { it.role == ChatRole.USER } ?: return@launch
                    earlier = earlier.dropLast(1)
                    last.content
                }
                val history = earlier.map { m ->
                    if (m.role == ChatRole.USER) ChatTurn(true, m.content)
                    else ChatTurn(false, ChatContentCodec.historyText(ChatContentCodec.decode(m.content)))
                }
                val answer = container.ai.spendingChat.ask(question, history)
                container.chat.append(ChatRole.ASSISTANT, ChatContentCodec.encode(answer))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // AiNotConfiguredException and AiException carry messages written for the user.
                _error.value = e.message?.takeIf { it.isNotBlank() } ?: "Something went wrong asking Claude."
            } finally {
                _sending.value = false
            }
        }
    }

    companion object {
        private const val HISTORY_MESSAGES = 40
        private const val DECIDABLE_MESSAGES = 500
        private val instances = PerContainer(::ChatSession)
        fun of(container: AppContainer): ChatSession = instances.of(container)
    }
}

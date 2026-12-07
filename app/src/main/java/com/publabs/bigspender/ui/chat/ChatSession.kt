package com.publabs.bigspender.ui.chat

import com.publabs.bigspender.AppContainer
import com.publabs.bigspender.ai.ChartPoint
import com.publabs.bigspender.ai.ChartSeries
import com.publabs.bigspender.ai.ChartSpec
import com.publabs.bigspender.ai.ChartType
import com.publabs.bigspender.ai.ChatAnswer
import com.publabs.bigspender.ai.ChatTurn
import com.publabs.bigspender.data.model.ChatRole
import com.publabs.bigspender.ui.importing.PerContainer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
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
 * a chart) a separator line and the chart as JSON. The table has one text column and is local to
 * the phone, so this keeps charts across restarts without a schema change.
 */
object ChatContentCodec {
    /** ASCII "record separator": never appears in model text. */
    private const val MARK = "\n\u001Echart:"

    fun encode(answer: ChatAnswer): String {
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

    /** Never throws: a chart that cannot be read is dropped and the text kept. */
    fun decode(content: String): ChatAnswer {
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
                    if (m.role == ChatRole.USER) ChatTurn(true, m.content) else ChatTurn(false, ChatContentCodec.decode(m.content).text)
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
        private val instances = PerContainer(::ChatSession)
        fun of(container: AppContainer): ChatSession = instances.of(container)
    }
}

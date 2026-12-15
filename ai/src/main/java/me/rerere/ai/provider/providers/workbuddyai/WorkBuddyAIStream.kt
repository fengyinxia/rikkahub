package me.rerere.ai.provider.providers.workbuddyai

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.providers.openai.parseChatCompletionsContent
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.WorkBuddyReasoningMetadata
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.json
import me.rerere.common.http.jsonArrayOrNull
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.jsonPrimitiveOrNull
import me.rerere.common.http.stringOrNull

private val FILTER_PHRASES = listOf("Sorry, I can't respond to this question.")

private fun filterPhraseStillMatches(text: String): Boolean {
    val normalized = text.replace('\u2019', '\'').trim()
    return FILTER_PHRASES.any { it.startsWith(normalized) }
}

/**
 * 解析 WorkBuddy AI 的 chat completions SSE 数据。
 *
 * 在标准 OpenAI 流式格式之上处理 WorkBuddy 的特殊行为：
 * - 忽略每个 delta 上空的 `tool_calls: []`
 * - 合并 delta 里的 `extra_fields`（推理签名），挂在 Reasoning 元数据上以便下一轮回传
 * - `content_filter` 拒答时把过滤话术那一段文本扣下，不把拒答话术当成回答发出
 */
internal class WorkBuddyAIStreamDecoder(
    private val model: String,
    private val toolNames: Map<String, String> = emptyMap(),
) {
    private var responseId: String? = null
    private var responseModel: String? = null
    private var finishReason: String? = null
    private var finished = false
    private var completedFlag = false

    private var sequence = 0
    private var textId: String? = null
    private var reasoningId: String? = null
    private val openToolIds = linkedSetOf<String>()
    private val toolIdsByIndex = mutableMapOf<Int, String>()
    private var extraFields: JsonObject? = null

    private var filterOpen = true
    private val filterHeld = StringBuilder()
    private val filterSaid = StringBuilder()

    val completed: Boolean get() = completedFlag || finished

    fun accept(data: String): List<StreamChunk> {
        if (finished) return emptyList()
        val trimmed = data.trim()
        if (trimmed.isEmpty()) return emptyList()
        if (trimmed == "[DONE]") {
            completedFlag = true
            return finish()
        }
        val payload = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull()
            ?: return emptyList()
        payload["error"]?.let { error ->
            if (error !is JsonNull) throw parseWorkBuddyStreamError(error)
        }
        val code = payload.stringOrNull("code")?.toIntOrNull() ?: 0
        if (code != 0 && payload["choices"] == null) {
            throw me.rerere.ai.util.HttpException(workBuddyErrorMessage(200, payload.toString()))
        }

        responseId = payload.stringOrNull("id")?.takeIf { it.isNotBlank() } ?: responseId
        responseModel = payload.stringOrNull("model")?.takeIf { it.isNotBlank() } ?: responseModel

        val chunks = mutableListOf<StreamChunk>()
        val choice = (payload["choices"] as? JsonArray)?.firstOrNull()?.jsonObjectOrNull
        if (choice != null) {
            val delta = choice["delta"]?.jsonObjectOrNull ?: choice["message"]?.jsonObjectOrNull
            if (delta != null) {
                (delta["extra_fields"] as? JsonObject)?.let { incoming ->
                    extraFields = mergeWorkBuddyExtraFields(extraFields, incoming)
                }
                val metadata = extraFields?.let { WorkBuddyReasoningMetadata(it).toMetadata() }
                val parsedContent = parseChatCompletionsContent(delta["content"])
                val reasoning = delta.stringOrNull("reasoning_content")?.takeIf { it.isNotEmpty() }
                    ?: delta.stringOrNull("reasoning")?.takeIf { it.isNotEmpty() }
                    ?: parsedContent.reasoning?.takeIf { it.isNotEmpty() }
                if (!reasoning.isNullOrEmpty()) {
                    chunks += closeText()
                    chunks += closeTools()
                    val id = reasoningId ?: nextId("reasoning").also {
                        reasoningId = it
                        chunks += StreamChunk.ReasoningStart(it, metadata)
                    }
                    chunks += StreamChunk.ReasoningDelta(id, reasoning, metadata)
                }

                val content = parsedContent.text
                if (content.isNotEmpty()) {
                    val visible = filterText(content)
                    if (visible.isNotEmpty()) {
                        chunks += closeReasoning()
                        chunks += closeTools()
                        val id = textId ?: nextId("text").also {
                            textId = it
                            chunks += StreamChunk.TextStart(it, metadata)
                        }
                        chunks += StreamChunk.TextDelta(id, visible, metadata)
                    }
                }

                val toolCalls = delta["tool_calls"]?.jsonArrayOrNull
                if (toolCalls != null && toolCalls.isNotEmpty()) {
                    chunks += closeText()
                    chunks += closeReasoning()
                    toolCalls.forEachIndexed { fallbackIndex, element ->
                        val toolCall = element.jsonObjectOrNull ?: return@forEachIndexed
                        val index = toolCall["index"]?.jsonPrimitiveOrNull?.intOrNull ?: fallbackIndex
                        val explicitId = toolCall.stringOrNull("id")?.takeIf { it.isNotBlank() }
                        val toolId = explicitId?.also { toolIdsByIndex[index] = it }
                            ?: toolIdsByIndex.getOrPut(index) { "${responseId ?: "response"}:tool-$index" }
                        val function = toolCall["function"]?.jsonObjectOrNull
                        val rawName = function?.stringOrNull("name").orEmpty()
                        val safeName = rawName.takeIf { it.isNotBlank() }?.let { toolNames[it] ?: it } ?: ""
                        val arguments = function?.stringOrNull("arguments").orEmpty()
                        if (openToolIds.add(toolId)) {
                            chunks += StreamChunk.ToolCallStart(toolId, safeName, metadata)
                            if (arguments.isNotEmpty()) {
                                chunks += StreamChunk.ToolCallDelta(toolId, "", arguments, metadata)
                            }
                        } else if (safeName.isNotEmpty() || arguments.isNotEmpty()) {
                            chunks += StreamChunk.ToolCallDelta(toolId, safeName, arguments, metadata)
                        }
                    }
                }
            }

            choice.stringOrNull("finish_reason")?.takeIf { it.isNotBlank() }?.let { reason ->
                finishReason = reason
                if (reason == "content_filter") {
                    // 只有整段回复就是过滤话术时才扣掉，已经正常说话的不动
                    filterHeld.clear()
                    filterSaid.clear()
                    filterOpen = false
                } else {
                    flushHeldText(metadata = extraFields?.let { WorkBuddyReasoningMetadata(it).toMetadata() }, chunks = chunks)
                }
            }
        }

        (payload["usage"] as? JsonObject)?.let { usage ->
            chunks += StreamChunk.Usage(parseWorkBuddyUsage(usage))
        }
        return chunks
    }

    fun onClosed(): List<StreamChunk> = if (finished) emptyList() else finish()

    private fun filterText(piece: String): String {
        if (piece.isEmpty()) return ""
        if (!filterOpen) return piece
        val candidate = filterSaid.toString() + piece
        if (filterPhraseStillMatches(candidate)) {
            filterSaid.append(piece)
            filterHeld.append(piece)
            return ""
        }
        filterOpen = false
        val out = filterHeld.toString() + piece
        filterHeld.clear()
        filterSaid.clear()
        return out
    }

    private fun flushHeldText(metadata: JsonObject?, chunks: MutableList<StreamChunk>) {
        if (!filterOpen) return
        filterOpen = false
        if (filterHeld.isEmpty()) {
            filterSaid.clear()
            return
        }
        val visible = filterHeld.toString()
        filterHeld.clear()
        filterSaid.clear()
        if (visible.isNotEmpty()) {
            chunks += closeReasoning()
            chunks += closeTools()
            val id = textId ?: nextId("text").also {
                textId = it
                chunks += StreamChunk.TextStart(it, metadata)
            }
            chunks += StreamChunk.TextDelta(id, visible, metadata)
        }
    }

    private fun finish(): List<StreamChunk> {
        if (finished) return emptyList()
        finished = true
        val chunks = mutableListOf<StreamChunk>()
        val metadata = extraFields?.let { WorkBuddyReasoningMetadata(it).toMetadata() }
        if (finishReason != "content_filter") {
            flushHeldText(metadata, chunks)
        } else {
            filterHeld.clear()
            filterSaid.clear()
            filterOpen = false
        }
        chunks += closeText()
        chunks += closeReasoning()
        chunks += closeTools()
        chunks += StreamChunk.Finish(
            finishReason = finishReason,
            responseId = responseId,
            model = responseModel ?: model,
        )
        return chunks
    }

    private fun nextId(kind: String): String = "${responseId?.let { "$it:" }.orEmpty()}$kind-${++sequence}"

    private fun closeText(): List<StreamChunk> = textId?.let {
        textId = null
        listOf(StreamChunk.TextEnd(it))
    }.orEmpty()

    private fun closeReasoning(): List<StreamChunk> = reasoningId?.let {
        reasoningId = null
        listOf(StreamChunk.ReasoningEnd(it))
    }.orEmpty()

    private fun closeTools(): List<StreamChunk> {
        if (openToolIds.isEmpty()) return emptyList()
        val ids = openToolIds.toList()
        openToolIds.clear()
        return ids.map { StreamChunk.ToolCallEnd(it) }
    }

    private fun parseWorkBuddyUsage(usage: JsonObject): TokenUsage = TokenUsage(
        promptTokens = usage["prompt_tokens"]?.jsonPrimitiveOrNull?.intOrNull ?: 0,
        completionTokens = usage["completion_tokens"]?.jsonPrimitiveOrNull?.intOrNull ?: 0,
        totalTokens = usage["total_tokens"]?.jsonPrimitiveOrNull?.intOrNull ?: 0,
        cachedTokens = usage["prompt_tokens_details"]?.jsonObjectOrNull
            ?.get("cached_tokens")?.jsonPrimitiveOrNull?.intOrNull
            ?: usage["cached_tokens"]?.jsonPrimitiveOrNull?.intOrNull
            ?: usage["prompt_cache_hit_tokens"]?.jsonPrimitiveOrNull?.intOrNull
            ?: 0,
    )
}

internal fun mergeWorkBuddyExtraFields(previous: JsonObject?, incoming: JsonObject): JsonObject {
    val merged = mutableMapOf<String, JsonElement>()
    previous?.forEach { (key, value) -> merged[key] = value }
    incoming.forEach { (key, next) ->
        val current = merged[key]
        merged[key] = if (current is JsonObject && next is JsonObject) {
            JsonObject(current + next)
        } else {
            next
        }
    }
    return JsonObject(merged)
}

package me.rerere.ai.provider.providers.commandcode

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.AccountCredentialProvider
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderQuota
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.UsageWindow
import me.rerere.ai.provider.providers.PartGroup
import me.rerere.ai.provider.providers.configureAccountAuth
import me.rerere.ai.provider.providers.groupPartsByToolBoundary
import me.rerere.ai.provider.providers.withAccountAuthenticator
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.encodeBase64
import me.rerere.ai.util.fetchBody
import me.rerere.ai.util.json
import me.rerere.ai.util.logRequestBody
import me.rerere.ai.util.logResponseContent
import me.rerere.ai.util.mergeCustomBody
import me.rerere.ai.util.parseErrorDetail
import me.rerere.common.http.await
import me.rerere.common.http.jsonPrimitiveOrNull
import me.rerere.common.http.stringOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.time.Instant
import kotlin.uuid.Uuid

private const val TAG = "CommandCodeProvider"

// 参照 Command Code CLI 1.96.1（npm command-code）的 createModelClient、consumeStream、buildCommandAuthHeaders
internal const val COMMAND_CODE_API_BASE_URL = "https://api.commandcode.ai"
private const val COMMAND_CODE_CLI_VERSION = "1.96.1"

// CLI 的默认 max_tokens
private const val DEFAULT_MAX_TOKENS = 64_000

// 套餐只给 CLI 用，没有 Provider API 权限，对话只能走 CLI 自己的生成接口
private const val GENERATE_PATH = "/v1/generate"
private const val WHOAMI_PATH = "/v1/whoami"
private const val CREDITS_PATH = "/v1/billing/credits"

// 模型目录是公开的，带上 view=client 拿到 CLI 用的字段（推理档位、输入模态）
private const val MODELS_URL = "$COMMAND_CODE_API_BASE_URL/provider/v1/models?view=client"

private const val FIVE_HOUR_MINUTES = 5 * 60
private const val WEEK_MINUTES = 7 * 24 * 60

/**
 * Command Code 订阅（commandcode.ai 账号登录）。
 *
 * 登录拿到的是一把不过期的 API Key，作为 Bearer token 使用。Go 等套餐没有 Provider API 的权限，
 * 这里和 CLI 一样走 `POST /v1/generate`：请求体是 AI SDK 的消息格式，响应是逐行 JSON 的流式事件，
 * 详见 [buildGenerateBody] 和 [CommandCodeStreamDecoder]。
 */
class CommandCodeProvider(
    client: OkHttpClient,
    private val credentials: AccountCredentialProvider,
) : Provider<ProviderSetting.CommandCode> {
    private val client = client.withAccountAuthenticator(credentials)

    override suspend fun listModels(providerSetting: ProviderSetting.CommandCode): List<Model> {
        val request = Request.Builder().url(MODELS_URL).get().build()
        return parseCommandCodeModels(client.fetchBody(request))
    }

    override suspend fun getQuota(providerSetting: ProviderSetting.CommandCode): ProviderQuota {
        // 组织账号的额度按组织算，和 CLI 一样先查 whoami 拿组织 ID
        val whoami = getJson(providerSetting, WHOAMI_PATH)
        val orgId = (whoami["org"] as? JsonObject)?.stringOrNull("id")
        val creditsPath = if (orgId == null) CREDITS_PATH else "$CREDITS_PATH?orgId=$orgId"
        return parseCommandCodeUsage(getJson(providerSetting, creditsPath))
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.CommandCode,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> = flow {
        val body = buildGenerateBody(messages, params)
        logRequestBody(TAG, "streamText") { body.toString() }
        val request = Request.Builder()
            .url("$COMMAND_CODE_API_BASE_URL$GENERATE_PATH")
            .apply { configureAuth(providerSetting, params.customHeaders, params.sessionId) }
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()

        client.newCall(request).await().use { response ->
            if (!response.isSuccessful) {
                val errorBody = response.body.string()
                throw runCatching { json.parseToJsonElement(errorBody).parseErrorDetail() }
                    .getOrElse { HttpException("Command Code ${response.code}: $errorBody") }
            }
            val decoder = CommandCodeStreamDecoder(model = params.model.modelId)
            val source = response.body.source()
            while (true) {
                val line = source.readUtf8Line() ?: break
                logResponseContent(TAG) { "event: $line" }
                decoder.accept(line).forEach { emit(it) }
                if (decoder.finished) break
            }
            decoder.onClosed().forEach { emit(it) }
        }
    }.flowOn(Dispatchers.IO)

    override suspend fun generateText(
        providerSetting: ProviderSetting.CommandCode,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult {
        // 接口只有流式，用流式结果拼出完整消息
        val handler = StreamChunkHandler(params.model)
        var result = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = emptyList(), modelId = params.model.id))
        var finish: StreamChunk.Finish? = null
        streamText(providerSetting, messages, params).collect { chunk ->
            if (chunk is StreamChunk.Finish) finish = chunk
            result = handler.handle(result, chunk)
        }
        val message = result.last()
        return TextGenerationResult(
            id = finish?.responseId.orEmpty(),
            model = finish?.model ?: params.model.modelId,
            message = message,
            finishReason = finish?.finishReason,
            usage = message.usage,
        )
    }

    private suspend fun getJson(setting: ProviderSetting.CommandCode, path: String): JsonObject {
        val request = Request.Builder()
            .url("$COMMAND_CODE_API_BASE_URL$path")
            .apply { configureAuth(setting) }
            .get()
            .build()
        return json.parseToJsonElement(client.fetchBody(request)).jsonObject
    }

    /** 和 CLI 的 buildCommandAuthHeaders 一致，生成接口按这些头识别客户端 */
    private suspend fun Request.Builder.configureAuth(
        setting: ProviderSetting.CommandCode,
        customHeaders: List<CustomHeader> = emptyList(),
        sessionId: String? = null,
    ) = configureAccountAuth(credentials, setting, customHeaders) {
        header("User-Agent", "cli")
        header("x-command-code-version", COMMAND_CODE_CLI_VERSION)
        header("x-cli-environment", "production")
        header("x-project-slug", "rikkahub")
        // 关掉服务端从对话里学习编码风格（Taste）
        header("x-taste-learning", "false")
        header("x-session-id", sessionId ?: Uuid.random().toString())
    }
}

/**
 * 组装 `/v1/generate` 的请求体，与 CLI 的 createModelClient 一致。
 *
 * `config` 是 CLI 描述工作区的字段，服务端要求齐全；这里没有工作区，按非 git 目录填空值。
 */
internal fun buildGenerateBody(messages: List<UIMessage>, params: TextGenerationParams): JsonObject {
    val system = messages.filter { it.role == MessageRole.SYSTEM }
        .flatMap { it.parts }
        .filterIsInstance<UIMessagePart.Text>()
        .joinToString("\n\n") { it.text }
    val useTools = params.model.abilities.contains(ModelAbility.TOOL) && params.tools.isNotEmpty()
    return buildJsonObject {
        putJsonObject("config") {
            put("workingDir", "/")
            put("date", LocalDate.now(ZoneOffset.UTC).toString())
            put("environment", "android")
            putJsonArray("structure") {}
            put("isGitRepo", false)
            put("currentBranch", "")
            put("mainBranch", "")
            put("gitStatus", "")
            putJsonArray("recentCommits") {}
        }
        put("memory", JsonNull)
        put("taste", JsonNull)
        put("skills", JsonNull)
        put("permissionMode", "standard")
        putJsonObject("params") {
            put("model", params.model.modelId)
            put("messages", buildWireMessages(messages.filter { it.role != MessageRole.SYSTEM && it.isValidToUpload() }))
            putJsonArray("tools") {
                if (useTools) {
                    params.tools.forEach { tool ->
                        add(buildJsonObject {
                            put("name", tool.name)
                            put("description", tool.description)
                            put("input_schema", json.encodeToJsonElement(tool.parameters()))
                        })
                    }
                }
            }
            put("system", system)
            put("max_tokens", params.maxTokens ?: DEFAULT_MAX_TOKENS)
            put("stream", true)
            params.temperature?.let { put("temperature", it) }
            commandCodeEffort(params.reasoningLevel, params.model)?.let { put("reasoning_effort", it) }
        }
    }.let { body ->
        // 自定义请求体作用在 params 上，和其它提供商的请求体层级一致
        val paramsObject = (body["params"] as JsonObject).mergeCustomBody(params.customBody)
        JsonObject(body + ("params" to paramsObject))
    }
}

/**
 * 推理档位：自动时不发，交给服务端默认；关闭时只有目录里列了 `off` 的模型能发 `off`，
 * 其余模型没法关，不发。
 */
private fun commandCodeEffort(level: ReasoningLevel, model: Model): String? {
    if (!model.abilities.contains(ModelAbility.REASONING)) return null
    return when (level) {
        ReasoningLevel.AUTO -> null
        ReasoningLevel.OFF -> if (model.modelId in MODELS_WITH_OFF_EFFORT) "off" else null
        else -> level.effort
    }
}

// 目录里 reasoningEfforts 含 off 的模型（DeepSeek V4 系列、MiMo V2.6 Pro）
private val MODELS_WITH_OFF_EFFORT = setOf(
    "deepseek/deepseek-v4-pro",
    "deepseek/deepseek-v4-flash",
    "deepseek/deepseek-v4-flash-vision-exp",
    "deepseek/deepseek-v4.1-flash",
    "deepseek/deepseek-v4.1-flash-fast",
    "deepseek/deepseek-v4.1-flash-ultrafast",
    "xiaomi/mimo-v2.6-pro",
    "xiaomi/mimo-v2.6-pro-ultraspeed",
)

/**
 * UIMessage → AI SDK 的消息格式（CLI 的 toWireMessages）：
 *
 * - 助手消息里的文本、推理、工具调用依次是 `text`、`reasoning`、`tool-call`
 * - 工具结果单独成一条 `tool` 消息，紧跟在发起调用的助手消息后面
 * - 用户消息只有 `text` 和 `image`，图片是 data URL
 */
private fun buildWireMessages(messages: List<UIMessage>): JsonArray = buildJsonArray {
    messages.forEach { message ->
        if (message.role == MessageRole.ASSISTANT) {
            val content = mutableListOf<JsonObject>()
            groupPartsByToolBoundary(message.parts).forEach { group ->
                when (group) {
                    is PartGroup.Content -> content += group.parts.mapNotNull { it.toAssistantWirePart() }
                    is PartGroup.Tools -> {
                        group.tools.forEach { tool ->
                            content += buildJsonObject {
                                put("type", "tool-call")
                                put("toolCallId", tool.toolCallId)
                                put("toolName", tool.toolName)
                                put("input", tool.inputAsJson())
                            }
                        }
                        add(assistantWireMessage(content))
                        content.clear()
                        add(buildJsonObject {
                            put("role", "tool")
                            putJsonArray("content") {
                                group.tools.forEach { tool ->
                                    add(buildJsonObject {
                                        put("type", "tool-result")
                                        put("toolCallId", tool.toolCallId)
                                        put("toolName", tool.toolName)
                                        putJsonObject("output") {
                                            put("type", "text")
                                            put(
                                                "value",
                                                tool.output.filterIsInstance<UIMessagePart.Text>()
                                                    .joinToString("\n") { it.text }
                                            )
                                        }
                                    })
                                }
                            }
                        })
                    }
                }
            }
            if (content.isNotEmpty()) add(assistantWireMessage(content))
        } else {
            val content = message.parts.mapNotNull { it.toUserWirePart() }
            if (content.isNotEmpty()) {
                add(buildJsonObject {
                    put("role", "user")
                    put("content", JsonArray(content))
                })
            }
        }
    }
}

private fun assistantWireMessage(content: List<JsonObject>) = buildJsonObject {
    put("role", "assistant")
    put("content", JsonArray(content.toList()))
}

private fun UIMessagePart.toAssistantWirePart(): JsonObject? = when (this) {
    is UIMessagePart.Text -> text.takeIf { it.isNotEmpty() }?.let { textPart(it) }
    is UIMessagePart.Reasoning -> reasoning.takeIf { it.isNotEmpty() }?.let {
        buildJsonObject {
            put("type", "reasoning")
            put("text", it)
        }
    }

    else -> null
}

private fun UIMessagePart.toUserWirePart(): JsonObject? = when (this) {
    is UIMessagePart.Text -> text.takeIf { it.isNotEmpty() }?.let { textPart(it) }
    is UIMessagePart.Image -> encodeBase64(withPrefix = true).fold(
        onSuccess = { encoded ->
            buildJsonObject {
                put("type", "image")
                put("image", encoded.base64)
                put("mimeType", encoded.mimeType)
            }
        },
        onFailure = {
            Log.w(TAG, "encode image failed: $url", it)
            null
        },
    )

    else -> null
}

private fun textPart(text: String) = buildJsonObject {
    put("type", "text")
    put("text", text)
}

/**
 * 解析 `/v1/generate` 的逐行 JSON 事件，与 CLI 的 consumeStream 一致：
 *
 * - `text-delta` / `reasoning-delta` 是增量文本，`reasoning-start` / `reasoning-end` 划出推理段
 * - `tool-call` 一次给出完整的调用；`providerExecuted` 的是服务端执行的工具，客户端不处理
 * - `finish` 带用量和结束原因；`error` 是中途出错，`message` 可能是 `"429 {json}"`
 */
internal class CommandCodeStreamDecoder(private val model: String) {
    private val responseId = Uuid.random().toString()
    private var textId: String? = null
    private var reasoningId: String? = null

    var finished = false
        private set

    fun accept(line: String): List<StreamChunk> {
        if (line.isBlank()) return emptyList()
        val event = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return emptyList()
        return when (event.stringOrNull("type")) {
            "text-delta" -> {
                val text = event.stringOrNull("text").orEmpty()
                if (text.isEmpty()) return emptyList()
                closeReasoning() + listOf(StreamChunk.TextDelta(id = textId ?: newTextId(), text = text))
            }

            "reasoning-start" -> closeText() + closeReasoning() + listOf(StreamChunk.ReasoningStart(newReasoningId()))
            "reasoning-delta" -> {
                val text = event.stringOrNull("text").orEmpty()
                if (text.isEmpty()) return emptyList()
                closeText() + listOf(StreamChunk.ReasoningDelta(id = reasoningId ?: newReasoningId(), text = text))
            }

            "reasoning-end" -> closeReasoning()
            "tool-call" -> {
                if (event["providerExecuted"]?.jsonPrimitiveOrNull?.booleanOrNull == true) return emptyList()
                val id = event.stringOrNull("toolCallId") ?: Uuid.random().toString()
                val input = when (val raw = event["input"] ?: event["args"]) {
                    null, JsonNull -> "{}"
                    is JsonPrimitive -> raw.contentOrNull ?: "{}"
                    else -> raw.toString()
                }
                closeText() + closeReasoning() + listOf(
                    StreamChunk.ToolCallStart(id = id, toolName = event.stringOrNull("toolName").orEmpty()),
                    StreamChunk.ToolCallDelta(id = id, inputDelta = input),
                    StreamChunk.ToolCallEnd(id),
                )
            }

            "finish" -> {
                finished = true
                buildList {
                    addAll(closeText())
                    addAll(closeReasoning())
                    (event["totalUsage"] as? JsonObject)?.let { add(StreamChunk.Usage(parseUsage(it))) }
                    add(
                        StreamChunk.Finish(
                            finishReason = event.stringOrNull("rawFinishReason") ?: event.stringOrNull("finishReason"),
                            responseId = responseId,
                            model = model,
                        )
                    )
                }
            }

            "abort" -> {
                finished = true
                closeText() + closeReasoning() + listOf(StreamChunk.Finish(finishReason = "abort", model = model))
            }

            "error" -> throw parseStreamError(event["error"])
            else -> emptyList()
        }
    }

    /** 流在 `finish` 之前就断了：回复被截断，按错误处理，免得把半截回复当成完整的 */
    fun onClosed(): List<StreamChunk> {
        if (!finished) throw HttpException("Command Code: stream ended before the response finished")
        return emptyList()
    }

    private fun newTextId() = Uuid.random().toString().also { textId = it }
    private fun newReasoningId() = Uuid.random().toString().also { reasoningId = it }

    private fun closeText(): List<StreamChunk> = textId?.let {
        textId = null
        listOf(StreamChunk.TextEnd(it))
    }.orEmpty()

    private fun closeReasoning(): List<StreamChunk> = reasoningId?.let {
        reasoningId = null
        listOf(StreamChunk.ReasoningEnd(it))
    }.orEmpty()

    private fun parseUsage(usage: JsonObject): TokenUsage {
        val input = usage.int("inputTokens")
        val output = usage.int("outputTokens")
        return TokenUsage(
            promptTokens = input,
            completionTokens = output,
            cachedTokens = (usage["inputTokenDetails"] as? JsonObject)?.int("cacheReadTokens") ?: 0,
            totalTokens = input + output,
        )
    }

    private fun parseStreamError(error: JsonElement?): HttpException {
        val message = when (error) {
            is JsonPrimitive -> error.contentOrNull
            is JsonObject -> error.stringOrNull("message")
            else -> null
        } ?: "Command Code stream error"
        // 形如 "429 {\"error\":{...}}"，取出里面的说明
        val embedded = message.indexOf('{').takeIf { it >= 0 }?.let { start ->
            runCatching { json.parseToJsonElement(message.substring(start)).parseErrorDetail().message }.getOrNull()
        }
        return HttpException(embedded ?: message)
    }
}

/**
 * 解析模型目录，去掉隐藏的模型。
 *
 * 目录里列了推理档位的模型算推理模型；输入模态带 image 的支持图片输入。
 */
internal fun parseCommandCodeModels(body: String): List<Model> {
    val data = json.parseToJsonElement(body).jsonObject["data"] as? JsonArray ?: return emptyList()
    return data.filterIsInstance<JsonObject>().mapNotNull { row ->
        val id = row.stringOrNull("id") ?: return@mapNotNull null
        if (row["hidden"]?.jsonPrimitiveOrNull?.booleanOrNull == true) return@mapNotNull null
        val modalities = (row["inputModalities"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitiveOrNull?.contentOrNull }
        val efforts = (row["reasoningEfforts"] as? JsonArray).orEmpty()
        Model(
            modelId = id,
            displayName = (row["display"] as? JsonObject)?.stringOrNull("label") ?: row.stringOrNull("name") ?: id,
            inputModalities = if ("image" in modalities) listOf(Modality.TEXT, Modality.IMAGE) else listOf(Modality.TEXT),
            abilities = if (efforts.isEmpty()) {
                listOf(ModelAbility.TOOL)
            } else {
                listOf(ModelAbility.TOOL, ModelAbility.REASONING)
            },
            contextLength = row["context_length"]?.jsonPrimitiveOrNull?.intOrNull ?: Model().contextLength,
        )
    }
}

/**
 * 解析 `GET /v1/billing/credits` 的 `windowLimits`：套餐的 5 小时和每周用量（按金额计）。
 * 没有窗口限制的套餐返回空列表。
 */
internal fun parseCommandCodeUsage(body: JsonObject): ProviderQuota.UsageLimits {
    val limits = body["windowLimits"] as? JsonObject
    if (limits?.get("limited")?.jsonPrimitiveOrNull?.booleanOrNull != true) {
        return ProviderQuota.UsageLimits(windows = emptyList(), limitReached = false)
    }
    val windows = listOf("fiveHour" to FIVE_HOUR_MINUTES, "weekly" to WEEK_MINUTES).mapNotNull { (key, minutes) ->
        val window = limits[key] as? JsonObject ?: return@mapNotNull null
        val used = window.double("used") ?: return@mapNotNull null
        val cap = window.double("cap")?.takeIf { it > 0 } ?: return@mapNotNull null
        UsageWindow(
            usedPercent = (used / cap * 100).coerceIn(0.0, 100.0),
            windowMinutes = minutes,
            resetsAt = window["resetAt"]?.toInstant(),
        )
    }
    return ProviderQuota.UsageLimits(windows = windows, limitReached = windows.any { it.usedPercent >= 100 })
}

private fun JsonObject.int(key: String): Int = get(key)?.jsonPrimitiveOrNull?.intOrNull ?: 0

// 金额可能以字符串给出
private fun JsonObject.double(key: String): Double? =
    get(key)?.jsonPrimitiveOrNull?.let { it.doubleOrNull ?: it.contentOrNull?.toDoubleOrNull() }

// resetAt 可能是毫秒时间戳，也可能是 ISO 时间字符串
private fun JsonElement.toInstant(): Instant? {
    val primitive = jsonPrimitiveOrNull ?: return null
    primitive.contentOrNull?.toLongOrNull()?.let { return Instant.fromEpochMilliseconds(it) }
    return primitive.contentOrNull?.let { runCatching { Instant.parse(it) }.getOrNull() }
}

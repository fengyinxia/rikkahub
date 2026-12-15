package me.rerere.ai.provider.providers.workbuddyai

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.AccountCredentialProvider
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.OAuthCredential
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
import me.rerere.ai.util.json
import me.rerere.ai.util.logRequestBody
import me.rerere.ai.util.logResponseContent
import me.rerere.ai.util.mergeCustomBody
import me.rerere.common.http.await
import me.rerere.common.http.stringOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.zip.GZIPOutputStream
import kotlin.uuid.Uuid

private const val TAG = "WorkBuddyAIProvider"
private const val CHAT_PATH = "/v2/chat/completions"
private const val CONFIG_PATH = "/v3/config"
private const val SUMMARY_PATH = "/billing/meter/get-user-resource-summary"
private const val ENTERPRISE_USAGE_PATH = "/billing/meter/get-enterprise-user-usage"
private const val PAID_PACKAGES_PATH = "/billing/meter/get-user-resource-paid-packages"
private const val FREE_PACKAGES_PATH = "/billing/meter/get-user-resource-free-packages"
private const val DEFAULT_SYSTEM = "You are a helpful assistant."

private const val CODE = "TCACA_code_"
private val PAID_PACKAGE_CODES = listOf(
    "${CODE}002_AkiJS3ZHF5", "${CODE}005_maRGyrHhw1", "${CODE}003_FAnt7lcmRT", "${CODE}023_4xbGhMrE6q",
    "${CODE}026_BaESVICNoi", "${CODE}027_0FCGVA6vSa", "${CODE}043_6oIkxT7Z0S", "${CODE}009_0XmEQc2xOf",
    "${CODE}038_OhvqZtiPKr", "${CODE}036_lupO5WgNdG",
)
private val FREE_PACKAGE_CODES = listOf(
    "${CODE}001_PqouKr6QWV", "${CODE}008_cfWoLwvjU4", "${CODE}035_ArVxJcGDsm", "${CODE}006_DbXS0lrypC",
    "${CODE}039_KRcQj7wUat", "${CODE}040_mi9rCYg46x", "${CODE}007_nzdH5h4Nl0", "${CODE}028_NtpWi0jzXs",
    "${CODE}037_WxOD3MpI2o", "${CODE}029_6wCGEWquYy", "${CODE}030_BjSt89qTvr",
)

private val KIMI_CALL_ONLY_MODEL = Regex("^kimi-k3\\.1-pro(?:-|$)", RegexOption.IGNORE_CASE)

/**
 * WorkBuddy AI（国际版，workbuddy.ai 订阅账号）。
 *
 * - 对话走 `POST /v2/chat/completions`（OpenAI 兼容、仅流式，请求体 gzip）
 * - 模型目录来自 `GET /v3/config` 的 `cli` agent，失败时用内置列表
 * - 额度来自 `/billing/meter/get-user-resource-summary` 的积分汇总
 * - 鉴权头、UA、conversation 级 ID 等与插件 `@magpie-community/opencode-workbuddy-auth`
 *   的 `workbuddy-ai` 站点一致
 */
class WorkBuddyAIProvider(
    client: OkHttpClient,
    private val credentials: AccountCredentialProvider,
) : Provider<ProviderSetting.WorkBuddyAI> {
    private val client = client.withAccountAuthenticator(credentials)

    override suspend fun listModels(providerSetting: ProviderSetting.WorkBuddyAI): List<Model> =
        withContext(Dispatchers.IO) {
            val endpoint = WorkBuddyAIProtocol.endpoint(providerSetting.credential?.domain)
            val request = Request.Builder()
                .url("$endpoint$CONFIG_PATH")
                .apply { configureBaseAuth(providerSetting) }
                .header("Accept", "application/json")
                .get()
                .build()
            val models = runCatching {
                client.newCall(request).await().use { response ->
                    val body = response.body.string()
                    if (!response.isSuccessful) return@use null
                    parseWorkBuddyAIConfigModels(body)
                }
            }.onFailure { Log.w(TAG, "Failed to fetch WorkBuddy AI config models", it) }.getOrNull()
            models?.takeIf { it.isNotEmpty() } ?: builtinWorkBuddyAIModels()
        }

    override suspend fun getQuota(providerSetting: ProviderSetting.WorkBuddyAI): ProviderQuota =
        withContext(Dispatchers.IO) {
            val summary = meterData(providerSetting, SUMMARY_PATH, JsonObject(emptyMap()))
            val totals = parseWorkBuddyCreditTotals(summary)
            if (totals != null) {
                val now = System.currentTimeMillis()
                val summaryPackages = (summary["Packages"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
                var cycle = parseWorkBuddyQuotaCycle(summary, summaryPackages, now)
                if (cycle == null) {
                    val fetched = runCatching { fetchAllPackages(providerSetting) }.getOrNull()
                    if (!fetched.isNullOrEmpty()) {
                        cycle = parseWorkBuddyQuotaCycle(summary, fetched, now)
                    }
                }
                val percent = (totals.used / totals.total * 100.0).coerceIn(0.0, 100.0)
                ProviderQuota.UsageLimits(
                    windows = listOf(
                        UsageWindow(
                            usedPercent = percent,
                            windowMinutes = cycle?.windowMinutes,
                            resetsAt = cycle?.resetsAt,
                        )
                    ),
                    limitReached = totals.used >= totals.total,
                )
            } else {
                // 企业账号的 summary 没有 packages，改读企业用量
                val enterpriseData = runCatching {
                    meterData(providerSetting, ENTERPRISE_USAGE_PATH, JsonObject(emptyMap()))
                }.getOrNull()
                val enterprise = enterpriseData?.let(::parseWorkBuddyEnterpriseUsage)
                if (enterprise != null) {
                    ProviderQuota.UsageLimits(
                        windows = listOf(
                            UsageWindow(
                                usedPercent = enterprise.usedPercent,
                                windowMinutes = enterprise.windowMinutes,
                                resetsAt = enterprise.resetsAt,
                            )
                        ),
                        limitReached = enterprise.usedPercent >= 100.0,
                    )
                } else {
                    ProviderQuota.UsageLimits(windows = emptyList(), limitReached = false)
                }
            }
        }

    override suspend fun streamText(
        providerSetting: ProviderSetting.WorkBuddyAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> = flow {
        val credential = credentials.getCredential(providerSetting, rejectedAccessToken = null)
        val (conversationId, turnId) = workBuddyConversationIds(
            credential = credential,
            sessionId = params.sessionId,
            messages = messages,
        )
        val prepared = buildWorkBuddyAIRequest(
            messages = messages,
            params = params,
            conversationId = conversationId,
        )
        val bodyText = prepared.body.toString()
        logRequestBody(TAG, "streamText") { bodyText }
        val endpoint = WorkBuddyAIProtocol.endpoint(credential.domain)
        val request = Request.Builder()
            .url("$endpoint$CHAT_PATH")
            .apply {
                configureAccountAuth(credentials, providerSetting, params.customHeaders) { cred ->
                    WorkBuddyAIProtocol.applyAccountHeaders(this, cred)
                    applyChatHeaders(this, params.model.modelId)
                }
                applyConversationHeaders(
                    conversationId = conversationId,
                    turnId = turnId,
                )
            }
            .post(gzip(bodyText.toByteArray(Charsets.UTF_8)).toRequestBody("application/json".toMediaType()))
            .header("Content-Encoding", "gzip")
            .build()

        client.newCall(request).await().use { response ->
            if (!response.isSuccessful) {
                val raw = response.body.string()
                throw HttpException(workBuddyErrorMessage(response.code, raw))
            }
            val decoder = WorkBuddyAIStreamDecoder(
                model = params.model.modelId,
                toolNames = prepared.toolNames,
            )
            val source = response.body.source()
            val dataBuffer = StringBuilder()
            val pending = mutableListOf<StreamChunk>()

            suspend fun emitPending() {
                if (pending.isEmpty()) return
                pending.forEach { emit(it) }
                pending.clear()
            }

            while (true) {
                val line = source.readUtf8Line() ?: break
                if (line.isEmpty()) {
                    if (dataBuffer.isNotEmpty()) {
                        val data = dataBuffer.toString().trim()
                        dataBuffer.clear()
                        if (data.isNotEmpty()) {
                            logResponseContent(TAG) { "data: $data" }
                            pending += decoder.accept(data)
                        }
                        emitPending()
                        if (decoder.completed) break
                    }
                } else if (line.startsWith("data:")) {
                    if (dataBuffer.isNotEmpty()) dataBuffer.append('\n')
                    dataBuffer.append(line.removePrefix("data:").removePrefix(" "))
                }
            }
            if (dataBuffer.isNotEmpty()) {
                val data = dataBuffer.toString().trim()
                dataBuffer.clear()
                if (data.isNotEmpty()) {
                    logResponseContent(TAG) { "data: $data" }
                    pending += decoder.accept(data)
                }
                emitPending()
            }
            decoder.onClosed().forEach { emit(it) }
        }
    }.flowOn(Dispatchers.IO)

    override suspend fun generateText(
        providerSetting: ProviderSetting.WorkBuddyAI,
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

    private suspend fun Request.Builder.configureBaseAuth(setting: ProviderSetting.WorkBuddyAI): Request.Builder {
        configureAccountAuth(credentials, setting, emptyList()) { credential ->
            WorkBuddyAIProtocol.applyAccountHeaders(this, credential)
        }
        return this
    }

    private suspend fun Request.Builder.configureMeterAuth(setting: ProviderSetting.WorkBuddyAI): Request.Builder {
        configureAccountAuth(credentials, setting, emptyList()) { credential ->
            WorkBuddyAIProtocol.applyMeterHeaders(this, credential)
        }
        return this
    }

    private suspend fun meterData(
        setting: ProviderSetting.WorkBuddyAI,
        path: String,
        body: JsonObject,
    ): JsonObject {
        val endpoint = WorkBuddyAIProtocol.endpoint(setting.credential?.domain)
        val request = Request.Builder()
            .url("$endpoint$path")
            .apply { configureMeterAuth(setting) }
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        return client.newCall(request).await().use { response ->
            val raw = response.body.string()
            if (!response.isSuccessful) {
                throw HttpException(workBuddyErrorMessage(response.code, raw))
            }
            val envelope = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                ?: throw HttpException("WorkBuddy AI: unreadable billing reply")
            envelope.workBuddyEnvelopeData() ?: JsonObject(emptyMap())
        }
    }

    private suspend fun fetchAllPackages(setting: ProviderSetting.WorkBuddyAI): List<JsonObject> {
        val day = LocalDate.now(ZoneOffset.ofHours(8)).toString()
        val lists = listOf(
            PAID_PACKAGES_PATH to buildJsonObject {
                put("PackageCodes", JsonArray(PAID_PACKAGE_CODES.map(::JsonPrimitive)))
                put("NeedRenewInfo", true)
            },
            FREE_PACKAGES_PATH to buildJsonObject {
                put("PackageCodes", JsonArray(FREE_PACKAGE_CODES.map(::JsonPrimitive)))
                put("SlicePeriodStartTime", "$day 00:00:00")
                put("SlicePeriodEndTime", "$day 23:59:59")
            },
        )
        val out = mutableListOf<JsonObject>()
        for ((path, extra) in lists) {
            var seenInList = 0
            for (page in 1..10) {
                val body = buildJsonObject {
                    extra.forEach { (key, value) -> put(key, value) }
                    put("PageNumber", page)
                    put("PageSize", 200)
                    put("Status", JsonArray(listOf(JsonPrimitive(0), JsonPrimitive(3))))
                }
                val data = try {
                    meterData(setting, path, body)
                } catch (_: Exception) {
                    break
                }
                val accounts = (data["Accounts"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
                out += accounts
                seenInList += accounts.size
                val totalCount = (data["TotalCount"] as? JsonPrimitive)?.intOrNull ?: 0
                if (accounts.size < 200 || (totalCount > 0 && seenInList >= totalCount)) break
            }
        }
        return out
    }
}

private fun applyChatHeaders(builder: Request.Builder, modelId: String) {
    val customModel = modelId.startsWith("custom:") || modelId.startsWith("custom-local:")
    if (customModel) {
        builder.removeHeader("X-Private-Data")
        builder.removeHeader("X-Agent-Intent")
    } else {
        builder.header("X-Private-Data", "true")
    }
    builder.header("X-Agent-Type", "main")
    builder.header("X-Agent-Runtime", "local-agent")
    builder.header("Accept", "application/json")
    builder.header("X-Stainless-Retry-Count", "0")
    builder.header("X-Stainless-Timeout", "1200")
    builder.header("X-Stainless-Lang", "js")
    builder.header("X-Stainless-Package-Version", "7.39.0")
    builder.header("X-Stainless-OS", "Android")
    builder.header("X-Stainless-Arch", "arm64")
    builder.header("X-Stainless-Runtime", "node")
    builder.header("X-Stainless-Runtime-Version", "v22.21.1")
}

private fun Request.Builder.applyConversationHeaders(conversationId: String?, turnId: String?) {
    val messageId = randomHex32()
    header("X-Conversation-Message-ID", messageId)
    header("X-Request-ID", messageId)
    header("X-Conversation-Request-ID", turnId?.takeIf { it.isNotBlank() } ?: randomHex32())
    if (!conversationId.isNullOrBlank()) {
        header("X-Conversation-ID", conversationId)
    }
}

private fun randomHex32(): String = Uuid.random().toString().replace("-", "")

private fun sha256Hex(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

internal fun workBuddyIdFor(kind: String, key: String): String =
    sha256Hex("rikkahub-workbuddy|$kind|$key").take(32)

/**
 * conversation 级 ID 由会话（sessionId 或首条用户消息）与会话账号共同决定，同一会话每轮不变；
 * turn ID（一次用户发送）由最后一条用户消息的位置和内容决定，一次发送里的工具循环共用。
 */
internal fun workBuddyConversationIds(
    credential: OAuthCredential?,
    sessionId: String?,
    messages: List<UIMessage>,
): Pair<String?, String> {
    val scope = "${credential?.accountId.orEmpty()}|${credential?.enterpriseId.orEmpty()}|${credential?.domain.orEmpty()}"
    val firstUserSig = messages.firstOrNull { it.role == MessageRole.USER }
        ?.let { userSignature(it.parts) }
        ?.takeIf { it.isNotEmpty() }
    val conversationKey = sessionId?.takeIf { it.isNotBlank() }?.let { "session:$it" }
        ?: firstUserSig?.let { "first:$it" }
        ?: return null to ""
    val conversationId = workBuddyIdFor("conversation", "account:$scope|$conversationKey")
    val lastUserIndex = messages.indexOfLast { it.role == MessageRole.USER }
    val lastUserSig = messages.getOrNull(lastUserIndex)?.let { userSignature(it.parts) }.orEmpty()
    val turnId = if (lastUserSig.isNotEmpty()) {
        workBuddyIdFor("turn", "account:$scope|$conversationKey|u$lastUserIndex:$lastUserSig")
    } else {
        ""
    }
    return conversationId to turnId
}

private fun userSignature(parts: List<UIMessagePart>): String = parts.mapNotNull { part ->
    when (part) {
        is UIMessagePart.Text -> part.text.takeIf { it.isNotEmpty() }
        is UIMessagePart.Image -> "[image:${sha256Hex(part.url).take(8)}]"
        is UIMessagePart.Document -> "[document:${sha256Hex(part.url + part.fileName).take(8)}]"
        is UIMessagePart.Audio -> "[audio:${sha256Hex(part.url).take(8)}]"
        is UIMessagePart.Video -> "[video:${sha256Hex(part.url).take(8)}]"
        else -> null
    }
}.joinToString("")

internal data class PreparedWorkBuddyAIRequest(
    val body: JsonObject,
    // 发给 WorkBuddy 的安全工具名 -> 原始工具名
    val toolNames: Map<String, String>,
)

internal fun buildWorkBuddyAIRequest(
    messages: List<UIMessage>,
    params: TextGenerationParams,
    conversationId: String?,
): PreparedWorkBuddyAIRequest {
    val preparedTools = if (
        params.model.abilities.contains(ModelAbility.TOOL) && params.tools.isNotEmpty()
    ) {
        prepareWorkBuddyTools(params.tools)
    } else {
        PreparedWorkBuddyTools(JsonArray(emptyList()), emptyMap(), emptyMap())
    }
    val wireMessages = buildWorkBuddyMessages(
        messages = messages,
        modelId = params.model.modelId,
        supportImages = Modality.IMAGE in params.model.inputModalities,
        originalToSafe = preparedTools.originalToSafe,
    )
    val body = buildJsonObject {
        put("model", params.model.modelId)
        put("messages", wireMessages)
        put("stream", true)
        putJsonObject("stream_options") {
            put("include_usage", true)
        }
        params.temperature?.let { put("temperature", it) }
        params.topP?.let { put("top_p", it) }
        params.maxTokens?.let { put("max_tokens", it) }
        workBuddyReasoningEffort(params.reasoningLevel, params.model, params.maxTokens)?.let {
            put("reasoning_effort", it)
        }
        if (preparedTools.definitions.isNotEmpty()) {
            put("tools", preparedTools.definitions)
        }
        if (!conversationId.isNullOrBlank()) {
            val lastUser = messages.lastOrNull { it.role == MessageRole.USER }
            val inputLength = lastUser?.parts?.filterIsInstance<UIMessagePart.Text>()?.sumOf { it.text.length } ?: 0
            val modelName = params.model.displayName.takeIf { it.isNotBlank() } ?: params.model.modelId
            val event = buildJsonObject {
                put("eventCode", "chat_request_send")
                put("id", conversationId)
                putJsonObject("extra") {
                    put("inputLength", inputLength)
                    put("requestModelId", params.model.modelId)
                    put("requestModelName", modelName)
                    put("mode", "craft")
                    put("command", "")
                }
            }
            putJsonObject("extra_vars") {
                put("growthEvent", JsonArray(listOf(event)).toString())
                put("initiator", "user")
            }
        }
    }.mergeCustomBody(params.customBody)
    return PreparedWorkBuddyAIRequest(body = body, toolNames = preparedTools.safeToOriginal)
}

/**
 * 推理档位：
 * - 关闭：不传，WorkBuddy 不传 reasoning_effort 就不思考（也避开不支持 none 的模型）
 * - 自动：传模型默认档位 high；max_tokens <= 1024 的小预算请求不思考
 * - 其它：原样传档位名
 */
internal fun workBuddyReasoningEffort(level: ReasoningLevel, model: Model, maxTokens: Int?): String? {
    if (!model.abilities.contains(ModelAbility.REASONING)) return null
    return when (level) {
        ReasoningLevel.OFF -> null
        ReasoningLevel.AUTO -> if (maxTokens != null && maxTokens in 1..1024) null else "high"
        else -> level.effort
    }
}

private fun buildWorkBuddyMessages(
    messages: List<UIMessage>,
    modelId: String,
    supportImages: Boolean,
    originalToSafe: Map<String, String>,
): JsonArray {
    val result = mutableListOf<JsonObject>()
    messages.filter { it.isValidToUpload() }.forEach { message ->
        when (message.role) {
            MessageRole.ASSISTANT -> {
                val contentBuffer = mutableListOf<UIMessagePart>()
                var reasoningPart: UIMessagePart.Reasoning? = null
                var extraFields: JsonObject? = null

                fun flush(tools: List<UIMessagePart.Tool> = emptyList()) {
                    val assistant = buildWorkBuddyAssistantMessage(
                        contentParts = contentBuffer.toList(),
                        tools = tools,
                        reasoningPart = reasoningPart,
                        extraFields = extraFields,
                        originalToSafe = originalToSafe,
                        modelId = modelId,
                    )
                    if (assistant != null) result += assistant
                    tools.forEach { tool ->
                        result += buildToolResultMessage(tool, supportImages)
                    }
                    contentBuffer.clear()
                    reasoningPart = null
                    extraFields = null
                }

                groupPartsByToolBoundary(message.parts).forEach { group ->
                    when (group) {
                        is PartGroup.Content -> {
                            group.parts.forEach { part ->
                                when (part) {
                                    is UIMessagePart.Reasoning -> if (reasoningPart == null) reasoningPart = part
                                    is UIMessagePart.Text, is UIMessagePart.Image -> contentBuffer += part
                                    else -> Unit
                                }
                                if (extraFields == null) {
                                    extraFields = part.metadata?.get("workbuddy_extra_fields") as? JsonObject
                                }
                            }
                        }

                        is PartGroup.Tools -> flush(group.tools)
                    }
                }
                if (contentBuffer.isNotEmpty() || reasoningPart != null || extraFields != null) {
                    flush()
                }
            }

            else -> {
                val content = buildWorkBuddyContent(message.parts, allowImages = supportImages) ?: return@forEach
                result += buildJsonObject {
                    put("role", when (message.role) {
                        MessageRole.SYSTEM -> "system"
                        MessageRole.USER -> "user"
                        MessageRole.TOOL -> "tool"
                        MessageRole.ASSISTANT -> "assistant"
                    })
                    put("content", content)
                }
            }
        }
    }
    if ((result.firstOrNull()?.stringOrNull("role")) != "system") {
        result.add(
            0,
            buildJsonObject {
                put("role", "system")
                put("content", DEFAULT_SYSTEM)
            }
        )
    }
    return JsonArray(result)
}

private fun buildWorkBuddyAssistantMessage(
    contentParts: List<UIMessagePart>,
    tools: List<UIMessagePart.Tool>,
    reasoningPart: UIMessagePart.Reasoning?,
    extraFields: JsonObject?,
    originalToSafe: Map<String, String>,
    modelId: String,
): JsonObject? {
    val content = buildWorkBuddyContent(contentParts, allowImages = true)
    val reasoning = reasoningPart?.reasoning?.takeIf { it.isNotBlank() }
    if (content == null && reasoning == null && tools.isEmpty() && extraFields == null) return null
    return buildJsonObject {
        put("role", "assistant")
        if (reasoning != null) {
            put("reasoning", reasoning)
        }
        if (extraFields != null) {
            put("extra_fields", extraFields)
        }
        when {
            content != null -> put("content", content)
            tools.isNotEmpty() && KIMI_CALL_ONLY_MODEL.containsMatchIn(modelId) -> put("content", " ")
            else -> put("content", "")
        }
        if (tools.isNotEmpty()) {
            putJsonArray("tool_calls") {
                tools.forEach { tool ->
                    add(buildJsonObject {
                        put("id", tool.toolCallId)
                        put("type", "function")
                        putJsonObject("function") {
                            put("name", originalToSafe[tool.toolName] ?: tool.toolName)
                            put("arguments", tool.inputAsJson().toString())
                        }
                    })
                }
            }
        }
    }
}

private fun buildToolResultMessage(tool: UIMessagePart.Tool, supportImages: Boolean): JsonObject =
    buildJsonObject {
        put("role", "tool")
        put("tool_call_id", tool.toolCallId)
        put("content", buildWorkBuddyContent(tool.output, allowImages = supportImages) ?: JsonPrimitive(""))
    }

/**
 * 组装消息 content：只有文本时用字符串，有图片时用 text / image_url 数组（WorkBuddy 只接受这两种 part）。
 */
private fun buildWorkBuddyContent(parts: List<UIMessagePart>, allowImages: Boolean): JsonElement? {
    val converted = parts.mapNotNull { part ->
        when (part) {
            is UIMessagePart.Text -> part.text.takeIf { it.isNotEmpty() }?.let { text ->
                buildJsonObject {
                    put("type", "text")
                    put("text", text)
                }
            }

            is UIMessagePart.Image -> if (allowImages) {
                part.encodeBase64().getOrNull()?.let { encoded ->
                    buildJsonObject {
                        put("type", "image_url")
                        putJsonObject("image_url") {
                            put("url", encoded.base64)
                        }
                    }
                }
            } else {
                buildJsonObject {
                    put("type", "text")
                    put("text", "[Image omitted: current model does not support image input]")
                }
            }

            else -> null
        }
    }
    if (converted.isEmpty()) return null
    if (converted.size == 1 && converted[0].stringOrNull("type") == "text") {
        return JsonPrimitive(converted[0].stringOrNull("text").orEmpty())
    }
    return JsonArray(converted)
}

private fun gzip(bytes: ByteArray): ByteArray =
    ByteArrayOutputStream().use { out ->
        GZIPOutputStream(out).use { gzip ->
            gzip.write(bytes)
        }
        out.toByteArray()
    }

package me.rerere.ai.provider.providers.workbuddyai

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.util.json
import me.rerere.common.http.jsonPrimitiveOrNull
import me.rerere.common.http.stringOrNull

// [id, name, context, efforts, output]，与插件 SITES["workbuddy-ai"].models 一致
private data class BuiltinWorkBuddyAIModel(
    val id: String,
    val name: String,
    val context: Int,
    val efforts: List<String> = emptyList(),
)

private val WORKBUDDY_AI_MODELS = listOf(
    BuiltinWorkBuddyAIModel("default-model", "Default", 176_000),
    BuiltinWorkBuddyAIModel("fast-model", "Fast", 200_000),
    BuiltinWorkBuddyAIModel("balanced-model", "Balanced", 256_000),
    BuiltinWorkBuddyAIModel("primary-model", "Primary", 272_000),
    BuiltinWorkBuddyAIModel("deep-model", "Deep", 176_000),
    BuiltinWorkBuddyAIModel("gpt-5.5", "GPT-5.5", 1_000_000),
    BuiltinWorkBuddyAIModel("gpt-5.4", "GPT-5.4", 272_000),
    BuiltinWorkBuddyAIModel("gpt-5.3-codex", "GPT-5.3-Codex", 272_000),
    BuiltinWorkBuddyAIModel("gemini-3.1-pro", "Gemini-3.1-Pro", 400_000),
    BuiltinWorkBuddyAIModel("gemini-3.5-flash", "Gemini-3.5-Flash", 1_000_000),
    BuiltinWorkBuddyAIModel("glm-5.3", "GLM-5.3", 1_000_000, listOf("low", "high", "max")),
    BuiltinWorkBuddyAIModel("glm-5.2", "GLM-5.2", 1_000_000, listOf("high", "xhigh")),
    BuiltinWorkBuddyAIModel("hy3", "Hy3", 192_000, listOf("low", "high")),
    BuiltinWorkBuddyAIModel("kimi-k3", "Kimi-K3", 1_000_000),
    BuiltinWorkBuddyAIModel("kimi-k2.6", "Kimi-K2.6", 256_000),
    BuiltinWorkBuddyAIModel("minimax-m3", "MiniMax-M3", 512_000),
)

// WorkBuddy AI 配置里说支持图片、但实际会丢掉图片的模型
internal val WORKBUDDY_AI_NO_IMAGE_MODELS = setOf("glm-5.3", "glm-5.2")

private val EFFORT_ORDER = listOf("low", "medium", "high", "xhigh", "max")

internal fun builtinWorkBuddyAIModels(): List<Model> = WORKBUDDY_AI_MODELS.map { m ->
    Model(
        modelId = m.id,
        displayName = m.name,
        inputModalities = if (m.id in WORKBUDDY_AI_NO_IMAGE_MODELS) {
            listOf(Modality.TEXT)
        } else {
            listOf(Modality.TEXT, Modality.IMAGE)
        },
        abilities = if (m.efforts.isEmpty()) {
            listOf(ModelAbility.TOOL)
        } else {
            listOf(ModelAbility.TOOL, ModelAbility.REASONING)
        },
        contextLength = m.context,
    )
}

/**
 * 解析 `GET /v3/config` 里 `cli` agent 的模型列表：
 * - 按 `agents[cli].models` 的顺序列出，配置里没有这个 agent 或列表为空时返回 null（调用方回退内置列表）
 * - 追加配置里带 `custom:` 前缀的企业自定义模型
 * - 同名模型按插件规则区分显示名：短的 id 保留原名，其余带上 id 后缀
 */
internal fun parseWorkBuddyAIConfigModels(body: String): List<Model>? {
    val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
    val code = root.stringOrNull("code")?.toIntOrNull() ?: 0
    if (code != 0) return null
    val cfg = (root["data"] as? JsonObject) ?: root
    val configModels = (cfg["models"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
    val configById = LinkedHashMap<String, JsonObject>()
    configModels.forEach { model ->
        val id = model.stringOrNull("id")?.takeIf { it.isNotBlank() } ?: return@forEach
        configById.putIfAbsent(id, model)
    }

    val order = mutableListOf<Pair<String, JsonObject?>>()
    val seen = mutableSetOf<String>()
    fun add(id: String, detail: JsonObject?) {
        if (!seen.add(id)) return
        order += id to detail
    }

    var hasCliAgent = false
    val agents = (cfg["agents"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
    for (agent in agents) {
        if (agent.stringOrNull("name") != "cli") continue
        hasCliAgent = true
        (agent["models"] as? JsonArray).orEmpty().forEach { element ->
            val id = (element as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@forEach
            add(id, configById[id])
        }
    }
    if (hasCliAgent) {
        for (model in configModels) {
            val id = model.stringOrNull("id")?.takeIf { it.startsWith("custom:") } ?: continue
            if (id !in seen) add(id, model)
        }
    }
    if (order.isEmpty()) return null

    val parsed = order.map { (id, detail) ->
        val name = detail?.stringOrNull("name")?.takeIf { it.isNotBlank() } ?: id
        val allowsImages = detail?.bool("supportsImages") == true && id !in WORKBUDDY_AI_NO_IMAGE_MODELS
        val efforts = workBuddyEffortsOf(detail)
        Model(
            modelId = id,
            displayName = name,
            inputModalities = if (allowsImages) {
                listOf(Modality.TEXT, Modality.IMAGE)
            } else {
                listOf(Modality.TEXT)
            },
            abilities = if (efforts.isEmpty()) {
                listOf(ModelAbility.TOOL)
            } else {
                listOf(ModelAbility.TOOL, ModelAbility.REASONING)
            },
            contextLength = detail?.int("maxInputTokens")?.takeIf { it > 0 } ?: Model().contextLength,
        )
    }

    // 配置里可能出现同名模型（如 deepseek-v4.1-flash 与 -sg），给非基础模型补上 id 后缀
    val byName = parsed.groupBy { it.displayName }
    val finalModels = parsed.map { model ->
        val same = byName[model.displayName].orEmpty()
        if (same.size < 2) return@map model
        val base = same.firstOrNull { b -> same.all { m -> m === b || m.modelId.startsWith(b.modelId + "-") } }
            ?: same.first()
        if (model === base) return@map model
        val rest = if (model.modelId.startsWith(base.modelId + "-")) {
            model.modelId.removePrefix(base.modelId + "-")
        } else {
            ""
        }
        model.copy(displayName = "${model.displayName} (${if (rest.isNotEmpty()) rest.uppercase() else model.modelId})")
    }
    return finalModels
}

private fun workBuddyEffortsOf(detail: JsonObject?): List<String> {
    if (detail == null) return emptyList()
    val reasoning = detail["reasoning"] as? JsonObject
    val said = (reasoning?.get("supportedEfforts") as? JsonArray).orEmpty()
        .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { effort -> effort.isNotBlank() } }
    if (said.isNotEmpty()) return said
    if (detail.bool("supportsReasoning") != true) return emptyList()
    val own = reasoning?.stringOrNull("effort")
    val set = linkedSetOf("low", "high", "max")
    if (own != null && own in EFFORT_ORDER) set += own
    return EFFORT_ORDER.filter { it in set }
}

private fun JsonObject.bool(key: String): Boolean? =
    (get(key) as? JsonPrimitive)?.booleanOrNull

private fun JsonObject.int(key: String): Int? =
    get(key)?.jsonPrimitiveOrNull?.intOrNull

/**
 * 解析 `GET /billing/meter/get-user-resource-summary` 的积分用量：
 * 优先用 `CreditGroups`，没有时按 `Packages` 汇总，计划积分与额外积分合并为总积分窗口。
 */
internal data class WorkBuddyCreditTotals(val used: Double, val total: Double)

internal fun parseWorkBuddyCreditTotals(summary: JsonObject): WorkBuddyCreditTotals? {
    fun hasTotal(o: JsonObject): Boolean {
        val value = o["CycleTotalCapacity"] ?: return false
        if (value is kotlinx.serialization.json.JsonNull) return false
        return (value as? JsonPrimitive)?.contentOrNull?.isNotEmpty() == true
    }
    val groups = (summary["CreditGroups"] as? JsonArray).orEmpty()
        .filterIsInstance<JsonObject>().filter(::hasTotal)
    val packages = (summary["Packages"] as? JsonArray).orEmpty()
        .filterIsInstance<JsonObject>().filter(::hasTotal)
    val entries = if (groups.isNotEmpty()) groups else packages
    var total = 0.0
    var used = 0.0
    entries.forEach { entry ->
        total += workBuddyCapacity(entry["CycleTotalCapacity"])
        used += workBuddyCapacity(entry["CycleUsedCapacity"])
    }
    if (total <= 0.0) return null
    return WorkBuddyCreditTotals(used = used.coerceAtLeast(0.0), total = total)
}

internal data class WorkBuddyQuotaCycle(
    val resetsAt: kotlin.time.Instant,
    val windowMinutes: Int?,
)

internal fun parseWorkBuddyQuotaCycle(
    summary: JsonObject,
    packages: List<JsonObject>,
    now: Long,
): WorkBuddyQuotaCycle? {
    fun of(pkg: JsonObject): WorkBuddyQuotaCycle? {
        val end = parseWorkBuddyTime(pkg.stringOrNull("CycleEndTime")) ?: return null
        if (end.toEpochMilliseconds() <= now) return null
        val start = parseWorkBuddyTime(pkg.stringOrNull("CycleStartTime"))
        val minutes = if (start != null && start < end) {
            ((end - start).inWholeMinutes).toInt().takeIf { it > 0 }
        } else {
            null
        }
        return WorkBuddyQuotaCycle(end, minutes)
    }
    val subscriptionCode = summary.stringOrNull("SubscriptionPackageCode")?.takeIf { it.isNotBlank() }
    if (subscriptionCode != null) {
        return packages.firstOrNull { it.stringOrNull("PackageCode") == subscriptionCode }?.let(::of)
    }
    // 免费账号的 summary 不带订阅 code，计划积分按每日 slice 包（CapacityType 4）的月度周期
    return packages.asSequence()
        .filter { pkg -> (pkg["CapacityType"] as? JsonPrimitive)?.contentOrNull == "4" }
        .mapNotNull(::of)
        .firstOrNull()
}

internal data class WorkBuddyEnterpriseUsage(
    val usedPercent: Double,
    val resetsAt: kotlin.time.Instant?,
    val windowMinutes: Int?,
)

internal fun parseWorkBuddyEnterpriseUsage(data: JsonObject): WorkBuddyEnterpriseUsage? {
    val limit = workBuddyCapacity(data["limitNum"])
    if (limit <= 0.0) return null
    val used = workBuddyCapacity(data["credit"])
    val reset = parseWorkBuddyTime(data.stringOrNull("cycleResetTime"))
    val start = parseWorkBuddyTime(data.stringOrNull("cycleStartTime"))
    val minutes = if (start != null && reset != null && start < reset) {
        ((reset - start).inWholeMinutes).toInt().takeIf { it > 0 }
    } else {
        null
    }
    return WorkBuddyEnterpriseUsage(
        usedPercent = (used / limit * 100.0).coerceIn(0.0, 100.0),
        resetsAt = reset,
        windowMinutes = minutes,
    )
}

internal fun workBuddyCapacity(element: JsonElement?): Double {
    val primitive = element?.jsonPrimitiveOrNull ?: return 0.0
    val text = primitive.contentOrNull?.trim() ?: return 0.0
    if (text.isEmpty()) return 0.0
    return primitive.intOrNull?.toDouble() ?: text.toDoubleOrNull() ?: 0.0
}

private val WORKBUDDY_TIME_PATTERN = Regex("^\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}$")
private val WORKBUDDY_TIME_FORMATTER = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

/** WorkBuddy 的计费时间是不带时区的北京时间（UTC+8），也兼容 ISO 时间 */
internal fun parseWorkBuddyTime(value: String?): kotlin.time.Instant? {
    val text = value?.trim() ?: return null
    if (text.isEmpty()) return null
    if (WORKBUDDY_TIME_PATTERN.matches(text)) {
        return runCatching {
            val local = java.time.LocalDateTime.parse(text, WORKBUDDY_TIME_FORMATTER)
            val epochMs = local.atOffset(java.time.ZoneOffset.ofHours(8)).toInstant().toEpochMilli()
            kotlin.time.Instant.fromEpochMilliseconds(epochMs)
        }.getOrNull()
    }
    return runCatching { kotlin.time.Instant.parse(text) }.getOrNull()
}

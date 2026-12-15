package me.rerere.ai.provider.providers.workbuddyai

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
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.util.json
import me.rerere.common.http.stringOrNull

internal data class PreparedWorkBuddyTools(
    val definitions: JsonArray,
    // 原始工具名 -> 发给 WorkBuddy 的安全名（回传历史 tool_calls 时用）
    val originalToSafe: Map<String, String>,
    // 安全名 -> 原始工具名（解析流式工具调用时还原）
    val safeToOriginal: Map<String, String>,
)

private val TOOL_NAME_OK = Regex("^[A-Za-z0-9_-]+$")
private val TOOL_NAME_BAD = Regex("[^A-Za-z0-9_-]")

internal fun prepareWorkBuddyTools(tools: List<Tool>): PreparedWorkBuddyTools {
    if (tools.isEmpty()) {
        return PreparedWorkBuddyTools(JsonArray(emptyList()), emptyMap(), emptyMap())
    }
    val taken = mutableSetOf<String>()
    tools.forEach { tool ->
        if (TOOL_NAME_OK.matches(tool.name)) taken += tool.name
    }
    val originalToSafe = mutableMapOf<String, String>()
    val safeToOriginal = mutableMapOf<String, String>()

    val definitions = buildJsonArray {
        tools.forEach { tool ->
            val safeName = if (TOOL_NAME_OK.matches(tool.name)) {
                tool.name
            } else {
                val base = tool.name.replace(TOOL_NAME_BAD, "_").ifEmpty { "tool" }
                var candidate = base
                var index = 2
                while (candidate in taken) {
                    candidate = "${base}_${index++}"
                }
                taken += candidate
                originalToSafe[tool.name] = candidate
                safeToOriginal[candidate] = tool.name
                candidate
            }
            val rawParameters = runCatching {
                tool.parameters()?.let { json.encodeToJsonElement(InputSchema.serializer(), it) }
            }.getOrNull()
            val parameters = (rawParameters as? JsonObject)?.let(::normalizeWorkBuddySchema)
                ?: buildJsonObject {
                    put("type", "object")
                    putJsonObject("properties") {}
                }
            add(buildJsonObject {
                put("type", "function")
                putJsonObject("function") {
                    put("name", safeName)
                    put("description", tool.description)
                    put("parameters", parameters)
                }
            })
        }
    }
    return PreparedWorkBuddyTools(definitions, originalToSafe, safeToOriginal)
}

/**
 * WorkBuddy（尤其 DeepSeek / Kimi / GPT / Gemini / GLM）会对标准 JSON Schema 的若干写法报
 * 400 / 11133，这里按插件 fitTools 的规则规整：
 * - 去掉 `pattern` 里的 `\0`、元组 `items`
 * - enum 补齐 type，多类型 enum 拆成 anyOf，空 enum 去掉
 * - 布尔 schema 转成 `{}` / `{"not": {}}`，非法 `type` / `required` 清理
 * - 所有分支都是 object 的 `oneOf` 补上 `type: object`
 */
internal fun normalizeWorkBuddySchema(schema: JsonObject): JsonObject {
    var current: JsonElement = fitSchema(schema)
    current = fitShape(current)
    current = typeUnions(current, current)
    val map = (current as? JsonObject)?.toMutableMap() ?: mutableMapOf()
    map["type"] = JsonPrimitive("object")
    if (map["properties"] !is JsonObject) {
        map["properties"] = JsonObject(emptyMap())
    }
    val properties = map["properties"] as? JsonObject
    if (map["required"] is JsonArray && properties != null) {
        val filtered = (map["required"] as JsonArray).filter { element ->
            val name = (element as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            name != null && name in properties
        }
        if (filtered.isEmpty()) map.remove("required") else map["required"] = JsonArray(filtered)
    }
    return JsonObject(map)
}

private val SCHEMA_TYPES = setOf("string", "number", "integer", "boolean", "object", "array", "null")
private val SCHEMA_SUB_ONE = listOf(
    "items", "additionalItems", "unevaluatedItems", "contains", "not", "if", "then", "else",
    "propertyNames", "additionalProperties", "unevaluatedProperties",
)
private val SCHEMA_SUB_LIST = listOf("anyOf", "oneOf", "allOf", "prefixItems")
private val SCHEMA_SUB_MAP = listOf("properties", "patternProperties", "\$defs", "definitions", "dependentSchemas")
private val SCHEMA_BOOL_OK = setOf("additionalProperties", "unevaluatedProperties")
private val NUL_ESCAPE = Regex("""\\\\|\\0(?![0-9])""")

private fun fitSchema(element: JsonElement, depth: Int = 0): JsonElement {
    if (depth > 64) return element
    return when (element) {
        is JsonArray -> JsonArray(element.map { fitSchema(it, depth + 1) })
        is JsonObject -> {
            val map = element.toMutableMap()
            val pattern = (map["pattern"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            if (pattern != null) {
                if (pattern.contains("\\0")) {
                    val replaced = pattern.replace(NUL_ESCAPE) { match ->
                        if (match.value == "\\\\") match.value else "\\u0000"
                    }
                    if (replaced != pattern) map["pattern"] = JsonPrimitive(replaced)
                }
                if (pattern == "^[^\\uD800-\\uDFFF]*$") {
                    map.remove("pattern")
                }
            }
            val items = map["items"]
            if (items is JsonArray) {
                val list = items.filterIsInstance<JsonObject>()
                map["items"] = when (list.size) {
                    0 -> JsonObject(emptyMap())
                    1 -> list[0]
                    else -> buildJsonObject { put("anyOf", JsonArray(list)) }
                }
                map.remove("additionalItems")
            }
            map.mapValues { (_, value) -> fitSchema(value, depth + 1) }.forEach { (key, value) ->
                map[key] = value
            }
            JsonObject(map)
        }

        else -> element
    }
}

private fun subSchema(element: JsonElement, key: String): JsonElement {
    if (element !is JsonPrimitive || element.isString || key in SCHEMA_BOOL_OK) return element
    val bool = element.booleanOrNull ?: return element
    return if (bool) JsonObject(emptyMap()) else buildJsonObject { put("not", JsonObject(emptyMap())) }
}

private fun fitShape(element: JsonElement, depth: Int = 0): JsonElement {
    if (depth > 64) return element
    return when (element) {
        is JsonArray -> JsonArray(element.map { fitShape(it, depth + 1) })
        is JsonObject -> {
            val map = element.toMutableMap()

            map["type"]?.let { typeElement ->
                val rawTypes = when (typeElement) {
                    is JsonArray -> typeElement.mapNotNull { element ->
                        (element as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                    }

                    is JsonPrimitive -> if (typeElement.isString) listOfNotNull(typeElement.contentOrNull) else emptyList()
                    else -> emptyList()
                }
                val types = rawTypes.map { it.lowercase() }.filter { it in SCHEMA_TYPES }.distinct()
                when (types.size) {
                    0 -> map.remove("type")
                    1 -> map["type"] = JsonPrimitive(types[0])
                    else -> map["type"] = JsonArray(types.map(::JsonPrimitive))
                }
            }

            when (val required = map["required"]) {
                null -> Unit
                is JsonArray -> {
                    val strings = required.filter { it is JsonPrimitive && it.isString }
                    if (strings.size != required.size) {
                        if (strings.isEmpty()) map.remove("required") else map["required"] = JsonArray(strings)
                    }
                }

                else -> map.remove("required")
            }

            fitEnumInPlace(map)

            for (key in SCHEMA_SUB_ONE) {
                val value = map[key] ?: continue
                map[key] = fitShape(subSchema(value, key), depth + 1)
            }
            for (key in SCHEMA_SUB_LIST) {
                val array = map[key] as? JsonArray ?: continue
                map[key] = JsonArray(array.map { fitShape(subSchema(it, key), depth + 1) })
            }
            for (key in SCHEMA_SUB_MAP) {
                val obj = map[key] as? JsonObject ?: continue
                map[key] = JsonObject(obj.mapValues { (_, value) -> fitShape(subSchema(value, key), depth + 1) })
            }
            JsonObject(map)
        }

        else -> element
    }
}

private fun valueType(element: JsonElement): String = when (element) {
    JsonNull -> "null"
    is JsonArray -> "array"
    is JsonObject -> "object"
    is JsonPrimitive -> when {
        element.isString -> "string"
        element.booleanOrNull != null -> "boolean"
        element.longOrNull != null -> "integer"
        element.doubleOrNull != null -> "number"
        else -> "string"
    }
}

private fun fitEnumInPlace(map: MutableMap<String, JsonElement>) {
    if ("enum" !in map) return
    val enumElement = map["enum"]
    if (enumElement !is JsonArray || enumElement.isEmpty()) {
        map.remove("enum")
        return
    }
    val listedTypes = when (val type = map["type"]) {
        is JsonArray -> type.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull }
        is JsonPrimitive -> if (type.isString) listOfNotNull(type.contentOrNull) else emptyList()
        else -> emptyList()
    }
    if (listedTypes.filter { it != "null" }.distinct().size == 1) return

    val byType = linkedMapOf<String, MutableList<JsonElement>>()
    for (value in enumElement) {
        byType.getOrPut(valueType(value)) { mutableListOf() } += value
    }
    if ("integer" in byType && "number" in byType) {
        byType.getValue("number").addAll(byType.getValue("integer"))
        byType.remove("integer")
    }
    val hasNull = byType.remove("null") != null
    if (byType.size <= 1) {
        val typeName = byType.keys.firstOrNull()
        val wanted: JsonElement = when {
            typeName == null -> JsonPrimitive("null")
            hasNull -> JsonArray(listOf(JsonPrimitive(typeName), JsonPrimitive("null")))
            else -> JsonPrimitive(typeName)
        }
        if (wanted != map["type"]) map["type"] = wanted
        return
    }
    val split = buildJsonArray {
        byType.forEach { (typeName, values) ->
            add(buildJsonObject {
                put("type", typeName)
                put("enum", JsonArray(values))
            })
        }
        if (hasNull) {
            add(buildJsonObject { put("type", "null") })
        }
    }
    map.remove("enum")
    map.remove("type")
    if (map["anyOf"] is JsonArray) {
        val existingAll = (map["allOf"] as? JsonArray)?.toList().orEmpty()
        map["allOf"] = JsonArray(existingAll + buildJsonObject { put("anyOf", split) })
    } else {
        map["anyOf"] = split
    }
}

private fun typeUnions(element: JsonElement, root: JsonElement, depth: Int = 0): JsonElement {
    if (depth > 64) return element
    return when (element) {
        is JsonArray -> JsonArray(element.map { typeUnions(it, root, depth + 1) })
        is JsonObject -> {
            val map = element.toMutableMap()
            val oneOf = map["oneOf"] as? JsonArray
            if ("type" !in map && oneOf != null && oneOf.isNotEmpty() && oneOf.all { objectBranch(root, it) }) {
                map["type"] = JsonPrimitive("object")
            }
            for (key in SCHEMA_SUB_ONE) {
                map[key]?.let { map[key] = typeUnions(it, root, depth + 1) }
            }
            for (key in SCHEMA_SUB_LIST) {
                val array = map[key] as? JsonArray ?: continue
                map[key] = JsonArray(array.map { typeUnions(it, root, depth + 1) })
            }
            for (key in SCHEMA_SUB_MAP) {
                val obj = map[key] as? JsonObject ?: continue
                map[key] = JsonObject(obj.mapValues { (_, value) -> typeUnions(value, root, depth + 1) })
            }
            JsonObject(map)
        }

        else -> element
    }
}

private fun objectBranch(root: JsonElement, branch: JsonElement, seen: List<String> = emptyList()): Boolean {
    val obj = branch as? JsonObject ?: return false
    if ("type" in obj) return (obj["type"] as? JsonPrimitive)?.contentOrNull == "object"
    val ref = obj.stringOrNull("\$ref") ?: return false
    if (ref in seen || seen.size > 16) return false
    val target = localRef(root, ref) ?: return false
    if (target == branch) return false
    return objectBranch(root, target, seen + ref)
}

private fun localRef(root: JsonElement, ref: String): JsonElement? {
    if (!ref.startsWith("#/")) return null
    var current: JsonElement = root
    for (rawPart in ref.removePrefix("#/").split("/")) {
        val key = rawPart.replace("~1", "/").replace("~0", "~")
        val obj = current as? JsonObject ?: return null
        current = obj[key] ?: return null
    }
    return current
}

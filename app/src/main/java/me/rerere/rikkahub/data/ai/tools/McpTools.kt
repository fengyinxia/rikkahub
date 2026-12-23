package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.McpTool
import kotlin.uuid.Uuid

internal data class McpEntry(val serverId: Uuid, val serverName: String, val tool: McpTool) {
    val id = "$serverId/${tool.name}"
}

internal fun createMcpTools(
    entries: List<McpEntry>,
    call: suspend (McpEntry, JsonObject) -> List<UIMessagePart>,
): List<Tool> {
    if (entries.isEmpty()) return emptyList()
    val byId = entries.associateBy { it.id }
    fun resolve(input: JsonElement) = byId[((input as? JsonObject)?.get("id") as? JsonPrimitive)?.content]

    return listOf(
        Tool(
            name = "search_mcp_tools",
            description = "Find available MCP integrations by server, tool name or keywords. Use * to browse. " +
                "Returns tool IDs and input schemas for call_mcp_tool. Use offset to see more matches.",
            parameters = {
                InputSchema.Obj(buildJsonObject {
                    putJsonObject("query") { put("type", "string") }
                    putJsonObject("offset") { put("type", "integer") }
                }, required = listOf("query"))
            },
            execute = { input ->
                val query = (input.jsonObject["query"] as? JsonPrimitive)?.content.orEmpty().trim()
                val terms = query.lowercase().split(Regex("[\\s_-]+")).filter { it.isNotBlank() && it != "*" }
                val offset = (input.jsonObject["offset"] as? JsonPrimitive)?.content?.toIntOrNull()?.coerceAtLeast(0) ?: 0
                val matches = entries.mapNotNull { entry ->
                    val name = "${entry.serverName} ${entry.tool.name}".lowercase()
                    val score = terms.sumOf { term ->
                        when {
                            term in name -> 3L
                            entry.tool.description?.contains(term, ignoreCase = true) == true -> 1L
                            else -> 0L
                        }
                    }
                    if (terms.isEmpty() || score > 0) entry to score else null
                }.sortedByDescending { it.second }
                val result = buildJsonObject {
                    put("total", matches.size)
                    putJsonArray("tools") {
                        matches.drop(offset).take(5).forEach { (entry, _) ->
                            add(buildJsonObject {
                                put("id", entry.id)
                                put("server", entry.serverName)
                                put("name", entry.tool.name)
                                put("description", entry.tool.description.orEmpty())
                                put("inputSchema", Json.encodeToJsonElement<InputSchema?>(entry.tool.inputSchema))
                            })
                        }
                    }
                }
                listOf(UIMessagePart.Text(result.toString()))
            },
        ),
        Tool(
            name = "call_mcp_tool",
            description = "Call an MCP tool. Copy the exact id from search_mcp_tools and supply args matching its inputSchema.",
            parameters = {
                InputSchema.Obj(buildJsonObject {
                    putJsonObject("id") { put("type", "string") }
                    putJsonObject("args") { put("type", "object") }
                }, required = listOf("id", "args"))
            },
            needsApproval = { resolve(it)?.tool?.needsApproval == true },
            execute = { input ->
                val target = resolve(input)
                val args = (input as? JsonObject)?.get("args") as? JsonObject
                if (target == null || args == null) {
                    listOf(UIMessagePart.Text("Invalid MCP tool id or args. Use search_mcp_tools and pass an object as args."))
                } else {
                    call(target, args)
                }
            },
        ),
    )
}

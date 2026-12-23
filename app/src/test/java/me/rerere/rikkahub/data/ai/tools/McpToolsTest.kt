package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.McpTool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class McpToolsTest {
    @Test
    fun `discovery uses cached schemas and dispatch respects permission and server identity`() = runBlocking {
        val schema = InputSchema.Obj(buildJsonObject {}, emptyList())
        val tool = McpTool(name = "lookup", inputSchema = schema)
        val first = McpEntry(Uuid.random(), "first", tool)
        val second = McpEntry(Uuid.random(), "second", tool.copy(needsApproval = true))
        val calls = mutableListOf<McpEntry>()
        val (search, call) = createMcpTools(listOf(first, second)) { target, _ ->
            calls.add(target)
            emptyList()
        }
        val result = search.execute(buildJsonObject { put("query", "second") }).single() as UIMessagePart.Text
        val match = Json.parseToJsonElement(result.text).jsonObject.getValue("tools").jsonArray.single().jsonObject
        assertEquals(second.id, match.getValue("id").jsonPrimitive.content)
        assertEquals("object", match.getValue("inputSchema").jsonObject.getValue("type").jsonPrimitive.content)
        fun request(id: String) = buildJsonObject {
            put("id", id)
            put("args", buildJsonObject {})
        }
        assertFalse(call.needsApproval(request(first.id)))
        assertTrue(call.needsApproval(request(second.id)))
        call.execute(request("missing"))
        assertTrue(calls.isEmpty())
        call.execute(request(second.id))
        assertEquals(listOf(second), calls)
    }
}

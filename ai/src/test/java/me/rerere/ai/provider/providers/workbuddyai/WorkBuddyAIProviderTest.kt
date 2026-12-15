package me.rerere.ai.provider.providers.workbuddyai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.OAuthCredential
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.WorkBuddyReasoningMetadata
import me.rerere.ai.ui.toMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkBuddyAIProviderTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun model(
        id: String = "deepseek-v4.1-flash",
        reasoning: Boolean = true,
    ) = Model(
        modelId = id,
        displayName = "Deepseek-V4.1-Flash",
        abilities = if (reasoning) listOf(ModelAbility.TOOL, ModelAbility.REASONING) else listOf(ModelAbility.TOOL),
    )

    private fun sampleTool(name: String = "my.tool") = Tool(
        name = name,
        description = "lookup",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    putJsonObject("query") { put("type", "string") }
                },
                required = listOf("query"),
            )
        },
        execute = { emptyList() },
    )

    @Test
    fun `request body has default system, growth event and reasoning effort`() {
        val prepared = buildWorkBuddyAIRequest(
            messages = listOf(UIMessage.user("hello")),
            params = TextGenerationParams(
                model = model(),
                maxTokens = 8192,
                reasoningLevel = ReasoningLevel.AUTO,
            ),
            conversationId = "conv123",
        )
        val body = prepared.body
        assertEquals("deepseek-v4.1-flash", body["model"]?.jsonPrimitive?.contentOrNull)
        assertEquals(true, body["stream"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(true, body["stream_options"]?.jsonObject?.get("include_usage")?.jsonPrimitive?.booleanOrNull)
        assertEquals("high", body["reasoning_effort"]?.jsonPrimitive?.contentOrNull)
        val messages = body["messages"]!!.jsonArray
        assertEquals("system", messages[0].jsonObject["role"]?.jsonPrimitive?.contentOrNull)
        assertEquals("You are a helpful assistant.", messages[0].jsonObject["content"]?.jsonPrimitive?.contentOrNull)
        assertEquals("hello", messages[1].jsonObject["content"]?.jsonPrimitive?.contentOrNull)
        val extraVars = body["extra_vars"]!!.jsonObject
        assertEquals("user", extraVars["initiator"]?.jsonPrimitive?.contentOrNull)
        val growth = json.parseToJsonElement(extraVars["growthEvent"]!!.jsonPrimitive.content).jsonArray
        val event = growth[0].jsonObject
        assertEquals("chat_request_send", event["eventCode"]?.jsonPrimitive?.contentOrNull)
        assertEquals("conv123", event["id"]?.jsonPrimitive?.contentOrNull)
        assertEquals(5, event["extra"]!!.jsonObject["inputLength"]?.jsonPrimitive?.intOrNull)
    }

    @Test
    fun `reasoning effort follows level and small budget rule`() {
        val m = model()
        assertNull(workBuddyReasoningEffort(ReasoningLevel.OFF, m, 8192))
        assertNull(workBuddyReasoningEffort(ReasoningLevel.AUTO, m, 64))
        assertEquals("high", workBuddyReasoningEffort(ReasoningLevel.AUTO, m, 2048))
        assertEquals("low", workBuddyReasoningEffort(ReasoningLevel.LOW, m, null))
        assertEquals("max", workBuddyReasoningEffort(ReasoningLevel.MAX, m, null))
        assertNull(workBuddyReasoningEffort(ReasoningLevel.AUTO, model(reasoning = false), null))
    }

    @Test
    fun `assistant reasoning signature and tool calls are replayed`() {
        val metadata = WorkBuddyReasoningMetadata(
            extraFields = buildJsonObject {
                putJsonObject("reasoning_detail") {
                    put("content_signature", "sig")
                    put("text", "thinking")
                }
            }
        ).toMetadata()
        val messages = listOf(
            UIMessage.system("be brief"),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Reasoning(reasoning = "thinking", metadata = metadata),
                    UIMessagePart.Tool(
                        toolCallId = "call_1",
                        toolName = "my.tool",
                        input = """{"query":"weather"}""",
                        output = listOf(UIMessagePart.Text("Sunny")),
                    ),
                ),
            ),
            UIMessage.user("next"),
        )
        val prepared = buildWorkBuddyAIRequest(
            messages = messages,
            params = TextGenerationParams(
                model = model(),
                tools = listOf(sampleTool("my.tool")),
                reasoningLevel = ReasoningLevel.OFF,
            ),
            conversationId = null,
        )
        val wire = prepared.body["messages"]!!.jsonArray
        // system, assistant(tool_calls), tool result, user
        assertEquals(4, wire.size)
        val assistant = wire[1].jsonObject
        assertEquals("assistant", assistant["role"]?.jsonPrimitive?.contentOrNull)
        assertEquals("thinking", assistant["reasoning"]?.jsonPrimitive?.contentOrNull)
        assertEquals("sig", assistant["extra_fields"]!!.jsonObject["reasoning_detail"]!!.jsonObject["content_signature"]?.jsonPrimitive?.contentOrNull)
        val call = assistant["tool_calls"]!!.jsonArray[0].jsonObject
        assertEquals("my_tool", call["function"]!!.jsonObject["name"]?.jsonPrimitive?.contentOrNull)
        assertEquals("Sunny", wire[2].jsonObject["content"]?.jsonPrimitive?.contentOrNull)
        assertEquals("call_1", wire[2].jsonObject["tool_call_id"]?.jsonPrimitive?.contentOrNull)
        val toolDef = prepared.body["tools"]!!.jsonArray[0].jsonObject
        assertEquals("my_tool", toolDef["function"]!!.jsonObject["name"]?.jsonPrimitive?.contentOrNull)
        assertEquals("my.tool", prepared.toolNames["my_tool"])
        assertEquals("my_tool", prepared.body["tools"]!!.jsonArray[0].jsonObject["function"]!!.jsonObject["name"]?.jsonPrimitive?.contentOrNull)
        // OFF 档不传 reasoning_effort；没有会话 id 时不加 growth extra_vars
        assertNull(prepared.body["reasoning_effort"])
        assertNull(prepared.body["extra_vars"])
    }

    @Test
    fun `parse live config models with exclusions and custom models`() {
        val body = """
            {"code":0,"data":{
              "models":[
                {"id":"glm-5.3","name":"GLM-5.3","maxInputTokens":1000000,"supportsImages":true,"supportsReasoning":true,"reasoning":{"supportedEfforts":["low","high","max"]}},
                {"id":"glm-5.2","name":"GLM-5.2","maxInputTokens":1000000,"supportsImages":true},
                {"id":"custom:acme|x","name":"Acme X","maxInputTokens":32000,"supportsImages":false}
              ],
              "agents":[{"name":"cli","models":["glm-5.3","glm-5.2","custom:acme|x"]}]
            }}
        """.trimIndent()
        val models = parseWorkBuddyAIConfigModels(body)!!
        assertEquals(listOf("glm-5.3", "glm-5.2", "custom:acme|x"), models.map { it.modelId })
        val glm53 = models[0]
        assertEquals(listOf(me.rerere.ai.provider.Modality.TEXT), glm53.inputModalities)
        assertTrue(ModelAbility.REASONING in glm53.abilities)
        assertEquals(1_000_000, glm53.contextLength)
        val custom = models[2]
        assertEquals("Acme X", custom.displayName)
        assertEquals(32_000, custom.contextLength)
        assertFalse(ModelAbility.REASONING in custom.abilities)
        assertEquals(listOf(me.rerere.ai.provider.Modality.TEXT), custom.inputModalities)
    }

    @Test
    fun `parse live config models dedupes display names`() {
        val body = """
            {"code":0,"data":{
              "models":[
                {"id":"deepseek-v4.1-flash","name":"Deepseek-V4.1-Flash","maxInputTokens":1000000},
                {"id":"deepseek-v4.1-flash-sg","name":"Deepseek-V4.1-Flash","maxInputTokens":1000000}
              ],
              "agents":[{"name":"cli","models":["deepseek-v4.1-flash-sg","deepseek-v4.1-flash"]}]
            }}
        """.trimIndent()
        val models = parseWorkBuddyAIConfigModels(body)!!
        assertEquals(listOf("Deepseek-V4.1-Flash (SG)", "Deepseek-V4.1-Flash"), models.map { it.displayName })
    }

    @Test
    fun `builtin fallback models are available`() {
        val models = builtinWorkBuddyAIModels()
        assertTrue(models.any { it.modelId == "default-model" })
        assertEquals(listOf(me.rerere.ai.provider.Modality.TEXT), models.first { it.modelId == "glm-5.3" }.inputModalities)
        assertTrue(ModelAbility.REASONING in models.first { it.modelId == "glm-5.3" }.abilities)
        assertEquals(
            listOf(me.rerere.ai.provider.Modality.TEXT, me.rerere.ai.provider.Modality.IMAGE),
            models.first { it.modelId == "gpt-5.5" }.inputModalities,
        )
    }

    @Test
    fun `parse quota totals and cycle`() {
        val summary = json.parseToJsonElement(
            """
            {
              "CreditGroups":[
                {"Kind":"plan_base","CycleTotalCapacity":"100.00","CycleUsedCapacity":"25.00"},
                {"Kind":"plan_bonus","CycleTotalCapacity":50,"CycleUsedCapacity":"50"}
              ],
              "SubscriptionPackageCode":"TCACA_code_002_AkiJS3ZHF5"
            }
            """.trimIndent()
        ).jsonObject
        val totals = parseWorkBuddyCreditTotals(summary)!!
        assertEquals(75.0, totals.used, 0.001)
        assertEquals(150.0, totals.total, 0.001)
        val packages = json.parseToJsonElement(
            """
            [
              {"PackageCode":"TCACA_code_002_AkiJS3ZHF5","CycleStartTime":"2026-12-01 00:00:00","CycleEndTime":"2027-01-01 00:00:00"}
            ]
            """.trimIndent()
        ).jsonArray.map { it.jsonObject }
        val now = kotlin.time.Instant.parse("2026-12-15T00:00:00Z").toEpochMilliseconds()
        val cycle = parseWorkBuddyQuotaCycle(summary, packages, now)!!
        assertEquals("2026-12-31T16:00:00Z", cycle.resetsAt.toString())
        assertEquals(31 * 24 * 60, cycle.windowMinutes)
    }

    @Test
    fun `stream decoder handles reasoning signature, text and tools`() {
        val decoder = WorkBuddyAIStreamDecoder(
            model = "deepseek-v4.1-flash",
            toolNames = mapOf("my_tool" to "my.tool"),
        )
        val events = listOf(
            """{"id":"resp","model":"deepseek-v4.1-flash","choices":[{"index":0,"delta":{"reasoning_content":"Let me","extra_fields":{"reasoning_detail":{"content_signature":"sig","text":"Let me"}},"tool_calls":[]}}]}""",
            """{"id":"resp","choices":[{"index":0,"delta":{"content":"Hello","tool_calls":[]}}]}""",
            """{"id":"resp","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"my_tool","arguments":"{\"a\":"}}]}}]}""",
            """{"id":"resp","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"1}"}}]}}]}""",
            """{"id":"resp","choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}""",
        )
        val chunks = mutableListOf<StreamChunk>()
        events.forEach { chunks += decoder.accept(it) }
        chunks += decoder.accept("[DONE]")

        val reasoningDelta = chunks.filterIsInstance<StreamChunk.ReasoningDelta>().first()
        assertEquals("Let me", reasoningDelta.text)
        val metadata = reasoningDelta.metadata!!
        val extra = metadata["workbuddy_extra_fields"]!!.jsonObject
        assertEquals("sig", extra["reasoning_detail"]!!.jsonObject["content_signature"]?.jsonPrimitive?.contentOrNull)
        val text = chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
        assertEquals("Hello", text)
        val toolStart = chunks.filterIsInstance<StreamChunk.ToolCallStart>().single()
        assertEquals("call_1", toolStart.id)
        assertEquals("my.tool", toolStart.toolName)
        val toolInput = chunks.filterIsInstance<StreamChunk.ToolCallDelta>().joinToString("") { it.inputDelta }
        assertEquals("{\"a\":1}", toolInput)
        val usage = chunks.filterIsInstance<StreamChunk.Usage>().single()
        assertEquals(10, usage.usage.promptTokens)
        assertEquals(15, usage.usage.totalTokens)
        val finish = chunks.filterIsInstance<StreamChunk.Finish>().single()
        assertEquals("tool_calls", finish.finishReason)
        assertTrue(chunks.last() is StreamChunk.Finish)
    }

    @Test
    fun `stream decoder drops filter refusal text`() {
        val decoder = WorkBuddyAIStreamDecoder(model = "deepseek-v4.1-flash")
        val chunks = mutableListOf<StreamChunk>()
        chunks += decoder.accept("""{"id":"r","choices":[{"index":0,"delta":{"content":"Sorry, I can't respond to this question."}}]}""")
        chunks += decoder.accept("""{"id":"r","choices":[{"index":0,"delta":{},"finish_reason":"content_filter"}]}""")
        chunks += decoder.accept("[DONE]")
        assertTrue(chunks.filterIsInstance<StreamChunk.TextDelta>().isEmpty())
        val finish = chunks.filterIsInstance<StreamChunk.Finish>().single()
        assertEquals("content_filter", finish.finishReason)
    }

    @Test
    fun `conversation and turn ids are stable per conversation and account`() {
        val credential = OAuthCredential(accessToken = "a", accountId = "u1", domain = "www.workbuddy.ai")
        val first = workBuddyConversationIds(
            credential = credential,
            sessionId = "conv-1",
            messages = listOf(UIMessage.user("hi")),
        )
        val again = workBuddyConversationIds(
            credential = credential,
            sessionId = "conv-1",
            messages = listOf(UIMessage.user("hi")),
        )
        assertEquals(first, again)
        assertNotNull(first.first)
        assertTrue(Regex("[0-9a-f]{32}").matches(first.first!!))
        assertTrue(Regex("[0-9a-f]{32}").matches(first.second))

        val nextTurn = workBuddyConversationIds(
            credential = credential,
            sessionId = "conv-1",
            messages = listOf(UIMessage.user("hi"), UIMessage.assistant("hello"), UIMessage.user("next")),
        )
        assertEquals(first.first, nextTurn.first)
        assertNotEquals(first.second, nextTurn.second)

        val otherAccount = workBuddyConversationIds(
            credential = credential.copy(accountId = "u2"),
            sessionId = "conv-1",
            messages = listOf(UIMessage.user("hi")),
        )
        assertNotEquals(first.first, otherAccount.first)
    }

    @Test
    fun `tool schema normalization fixes enums booleans and patterns`() {
        val schema = json.parseToJsonElement(
            """
            {
              "type":"object",
              "properties":{
                "choice":{"enum":["a","b"]},
                "flag":true,
                "noFlag":false,
                "code":{"type":"String","pattern":"^[^\\uD800-\\uDFFF]*$"}
              },
              "required":"not-a-list"
            }
            """.trimIndent()
        ).jsonObject
        val normalized = normalizeWorkBuddySchema(schema)
        val props = normalized["properties"]!!.jsonObject
        assertEquals("string", props["choice"]!!.jsonObject["type"]?.jsonPrimitive?.contentOrNull)
        assertEquals(JsonObject(emptyMap()), props["flag"])
        assertEquals(setOf("not"), props["noFlag"]!!.jsonObject.keys)
        assertEquals("string", props["code"]!!.jsonObject["type"]?.jsonPrimitive?.contentOrNull)
        assertNull(props["code"]!!.jsonObject["pattern"])
        assertNull(normalized["required"])
    }
}

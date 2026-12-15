package me.rerere.ai.provider.providers.commandcode

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Test

class CommandCodeProviderTest {
    @Test
    fun `tool result follows its matching assistant tool call`() {
        val body = buildGenerateBody(
            messages = listOf(
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(
                        UIMessagePart.Tool(
                            toolCallId = "call_1",
                            toolName = "lookup",
                            input = """{"query":"weather"}""",
                            output = listOf(UIMessagePart.Text("Sunny")),
                        ),
                        UIMessagePart.Text("The current weather is sunny."),
                    ),
                ),
            ),
            params = TextGenerationParams(model = Model(modelId = "meta/muse-ember")),
        )

        val expected = Json.parseToJsonElement(
            """
            [
              {"role":"assistant","content":[
                {"type":"tool-call","toolCallId":"call_1","toolName":"lookup","input":{"query":"weather"}}
              ]},
              {"role":"tool","content":[
                {"type":"tool-result","toolCallId":"call_1","toolName":"lookup","output":{"type":"text","value":"Sunny"}}
              ]},
              {"role":"assistant","content":[{"type":"text","text":"The current weather is sunny."}]}
            ]
            """.trimIndent(),
        )
        assertEquals(expected, body.getValue("params").jsonObject["messages"])
    }
}

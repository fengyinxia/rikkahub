package me.rerere.ai.provider.providers.workbuddyai

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.AccountCredentialProvider
import me.rerere.ai.provider.OAuthCredential
import me.rerere.ai.provider.ProviderQuota
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.UsageWindow
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream

class WorkBuddyAIProviderHttpTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun sseResponse(request: Request, body: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .header("Content-Type", "text/event-stream")
            .body(body.toResponseBody("text/event-stream".toMediaType()))
            .build()

    @Test
    fun `streamText sends workbuddy headers gzip body and parses sse`() = runBlocking {
        var captured: Request? = null
        var capturedBody: String? = null
        val sse = buildString {
            append("""data: {"id":"resp","model":"glm-5.3","choices":[{"index":0,"delta":{"content":"Hi"}}]}""")
            append("\n\n")
            append("""data: {"id":"resp","choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":3,"completion_tokens":1,"total_tokens":4}}""")
            append("\n\n")
            append("data: [DONE]\n\n")
        }
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            captured = request
            val buffer = Buffer()
            request.body?.writeTo(buffer)
            val bytes = buffer.readByteArray()
            capturedBody = GZIPInputStream(ByteArrayInputStream(bytes)).readBytes().toString(Charsets.UTF_8)
            sseResponse(request, sse)
        }.build()
        val credential = OAuthCredential(
            accessToken = "access-token",
            refreshToken = "refresh",
            accountId = "uid-1",
            domain = "acme.sso.copilot.tencent.com",
            enterpriseId = "ent-9",
        )
        val provider = WorkBuddyAIProvider(client, AccountCredentialProvider { _, _ -> credential })
        val model = builtinWorkBuddyAIModels().first { it.modelId == "glm-5.3" }
        val setting = ProviderSetting.WorkBuddyAI(credential = credential)
        val chunks = provider.streamText(
            providerSetting = setting,
            messages = listOf(UIMessage.user("hello")),
            params = TextGenerationParams(
                model = model,
                sessionId = "conv-1",
                reasoningLevel = ReasoningLevel.AUTO,
            ),
        ).toList()

        assertEquals("Hi", chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
        val finish = chunks.filterIsInstance<StreamChunk.Finish>().single()
        assertEquals("stop", finish.finishReason)
        assertEquals(4, chunks.filterIsInstance<StreamChunk.Usage>().single().usage.totalTokens)

        val request = captured!!
        assertEquals("https://acme.sso.copilot.tencent.com/v2/chat/completions", request.url.toString())
        assertEquals("Bearer access-token", request.header("Authorization"))
        assertEquals("uid-1", request.header("X-User-Id"))
        assertEquals("acme.sso.copilot.tencent.com", request.header("X-Domain"))
        assertEquals("ent-9", request.header("X-Enterprise-Id"))
        assertEquals("ent-9", request.header("X-Tenant-Id"))
        assertEquals("WorkBuddy/5.12.4 workbuddy-ai/5.12.4 CLI/2.181.0", request.header("User-Agent"))
        assertEquals("WorkBuddy", request.header("X-IDE-Type"))
        assertEquals("SaaS", request.header("X-Product"))
        assertEquals("main", request.header("X-Agent-Type"))
        assertEquals("local-agent", request.header("X-Agent-Runtime"))
        assertEquals("true", request.header("X-Private-Data"))
        assertEquals("gzip", request.header("Content-Encoding"))
        assertNotNull(request.header("X-Conversation-ID"))
        assertNotNull(request.header("X-Conversation-Request-ID"))
        assertEquals(request.header("X-Request-ID"), request.header("X-Conversation-Message-ID"))

        val body = json.parseToJsonElement(capturedBody!!).jsonObject
        assertEquals("glm-5.3", body["model"]!!.jsonPrimitive.content)
        assertEquals("high", body["reasoning_effort"]!!.jsonPrimitive.content)
        assertEquals(true, body["stream"]!!.jsonPrimitive.content.toBoolean())
        val messages = body["messages"]!!.jsonArray
        assertEquals("system", messages[0].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals("hello", messages[1].jsonObject["content"]!!.jsonPrimitive.content)
        assertTrue(body.containsKey("extra_vars"))
    }

    @Test
    fun `listModels reads config and falls back when unreadable`() = runBlocking {
        val configBody = """
            {"code":0,"data":{
              "models":[{"id":"glm-5.3","name":"GLM-5.3","maxInputTokens":1000000,"supportsReasoning":true}],
              "agents":[{"name":"cli","models":["glm-5.3"]}]
            }}
        """.trimIndent()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(configBody.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val credential = OAuthCredential(accessToken = "tok", accountId = "uid")
        val provider = WorkBuddyAIProvider(client, AccountCredentialProvider { _, _ -> credential })
        val models = provider.listModels(ProviderSetting.WorkBuddyAI(credential = credential))
        assertEquals(listOf("glm-5.3"), models.map { it.modelId })
    }

    @Test
    fun `getQuota parses credit groups and cycle`() = runBlocking {
        val summary = """
            {"code":0,"data":{
              "CreditGroups":[
                {"Kind":"plan_base","CycleTotalCapacity":"100","CycleUsedCapacity":"25"},
                {"Kind":"plan_bonus","CycleTotalCapacity":50,"CycleUsedCapacity":50}
              ],
              "SubscriptionPackageCode":"TCACA_code_002_AkiJS3ZHF5",
              "Packages":[{"PackageCode":"TCACA_code_002_AkiJS3ZHF5","CycleStartTime":"2026-12-01 00:00:00","CycleEndTime":"2027-01-01 00:00:00"}]
            }}
        """.trimIndent()
        var captured: Request? = null
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            captured = chain.request()
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(summary.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val credential = OAuthCredential(accessToken = "tok", accountId = "uid", domain = "www.workbuddy.ai")
        val provider = WorkBuddyAIProvider(client, AccountCredentialProvider { _, _ -> credential })
        val quota = provider.getQuota(ProviderSetting.WorkBuddyAI(credential = credential)) as ProviderQuota.UsageLimits
        val window = quota.windows.single()
        assertEquals(50.0, window.usedPercent, 0.001)
        assertNotNull(window.resetsAt)
        assertFalse(quota.limitReached)
        assertEquals("/billing/meter/get-user-resource-summary", captured!!.url.encodedPath)
        assertEquals("Bearer tok", captured!!.header("Authorization"))
        assertEquals("uid", captured!!.header("X-User-Id"))
        assertEquals("www.workbuddy.ai", captured!!.header("X-Domain"))
        assertEquals("WorkBuddy/5.12.4", captured!!.header("User-Agent"))
        assertEquals("SaaS", captured!!.header("X-Product"))
    }
}

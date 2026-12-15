package me.rerere.rikkahub.data.ai.account

import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.OAuthCredential
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class WorkBuddyAuthTest {
    private fun clientReturningJson(
        handler: (okhttp3.Request) -> String,
        onRequest: (okhttp3.Request) -> Unit = {},
    ): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val request = chain.request()
            onRequest(request)
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(handler(request).toResponseBody("application/json".toMediaType()))
                .build()
        }
        .build()

    private fun jwt(iat: Long, exp: Long): String {
        val header = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"alg":"RS256"}""".toByteArray())
        val payload = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("""{"iat":$iat,"exp":$exp}""".toByteArray())
        return "$header.$payload.sig"
    }

    @Test
    fun `create sign-in opens state endpoint and appends desktop version`() = runBlocking {
        var seenUrl = ""
        var seenUa = ""
        var seenNoAuth = ""
        val client = clientReturningJson(
            handler = {
                """{"code":0,"data":{"state":"st_1","authUrl":"https://login.example/auth?x=1&version=0&loginSessionId=old"}}"""
            },
            onRequest = { request ->
                seenUrl = request.url.toString()
                seenUa = request.header("User-Agent").orEmpty()
                seenNoAuth = request.header("X-No-Authorization").orEmpty()
            },
        )
        val start = WorkBuddyAuth.createSignIn(client)
        assertEquals("st_1", start.state)
        assertTrue(seenUrl.startsWith("https://www.workbuddy.ai/v2/plugin/auth/state?platform=workbuddy-ai"))
        assertEquals("WorkBuddy/5.12.4", seenUa)
        assertEquals("true", seenNoAuth)
        val url = start.authUrl.toHttpUrl()
        assertEquals("login.example", url.host)
        assertEquals("5.12.4", url.queryParameter("version"))
        assertEquals("1", url.queryParameter("x"))
        assertEquals(32, url.queryParameter("loginSessionId")?.length)
        assertTrue(url.queryParameter("loginSessionId") != "old")
    }

    @Test
    fun `refresh rotates tokens and keeps account identity`() = runBlocking {
        var refreshHeader = ""
        var sourceHeader = ""
        var domainHeader = ""
        var enterpriseHeader = ""
        val client = clientReturningJson(
            handler = {
                """{"code":0,"data":{"accessToken":"new-access","refreshToken":"new-refresh","expiresIn":3600,"domain":"new.example"}}"""
            },
            onRequest = { request ->
                refreshHeader = request.header("X-Refresh-Token").orEmpty()
                sourceHeader = request.header("X-Auth-Refresh-Source").orEmpty()
                domainHeader = request.header("X-Domain").orEmpty()
                enterpriseHeader = request.header("X-Enterprise-Id").orEmpty()
            },
        )
        val previous = OAuthCredential(
            accessToken = "old-access",
            refreshToken = "old-refresh",
            expiresAt = 1L,
            accountId = "uid-1",
            email = "Alice",
            domain = "old.example",
            enterpriseId = "ent-1",
        )
        val before = System.currentTimeMillis()
        val next = WorkBuddyAuth.refresh(client, previous)
        assertEquals("new-access", next.accessToken)
        assertEquals("new-refresh", next.refreshToken)
        assertEquals("uid-1", next.accountId)
        assertEquals("Alice", next.email)
        assertEquals("ent-1", next.enterpriseId)
        assertEquals("new.example", next.domain)
        assertTrue(next.expiresAt in before + 3_600_000..System.currentTimeMillis() + 3_600_000)
        assertEquals("old-refresh", refreshHeader)
        assertEquals("plugin", sourceHeader)
        assertEquals("old.example", domainHeader)
        assertEquals("ent-1", enterpriseHeader)
    }

    @Test
    fun `long lived sign-in refreshes ahead after one day or near expiry`() {
        val now = 1_000_000_000_000L
        val day = 86_400_000L
        val issuedNew = jwt(now / 1000, now / 1000 + 28 * 24 * 3600)
        val fresh = OAuthCredential(accessToken = issuedNew, refreshToken = "r", expiresAt = now + 28 * day)
        assertFalse(WorkBuddyAuth.shouldRefreshAhead(fresh, now))

        val agedToken = jwt(now / 1000 - 2 * 24 * 3600, now / 1000 + 26 * 24 * 3600)
        val aged = fresh.copy(accessToken = agedToken)
        assertTrue(WorkBuddyAuth.shouldRefreshAhead(aged, now))

        val nearToken = jwt(now / 1000 - 20 * 24 * 3600, now / 1000 + 8 * 24 * 3600)
        val near = fresh.copy(accessToken = nearToken)
        assertTrue(WorkBuddyAuth.shouldRefreshAhead(near, now))

        val shortLived = OAuthCredential(
            accessToken = jwt(now / 1000, now / 1000 + 3600),
            refreshToken = "r",
            expiresAt = now + 3_600_000,
        )
        assertFalse(WorkBuddyAuth.shouldRefreshAhead(shortLived, now))
    }

    @Test
    fun `complete sign-in resolves enterprise account name`() = runBlocking {
        val now = System.currentTimeMillis() / 1000
        val access = jwt(now, now + 28 * 24 * 3600)
        var accountNameHeader = ""
        var domainHeaded = ""
        val client = clientReturningJson(
            handler = { request ->
                when {
                    request.url.encodedPath.endsWith("/v2/plugin/auth/state") ->
                        """{"code":0,"data":{"state":"st","authUrl":"https://login.example/auth"}}"""

                    request.url.encodedPath.endsWith("/v2/plugin/auth/token") ->
                        """{"code":0,"data":{"accessToken":"$access","refreshToken":"ref","expiresIn":2419200,"domain":"www.workbuddy.ai"}}"""

                    request.url.encodedPath.endsWith("/v2/plugin/login/account") -> {
                        domainHeaded = request.header("X-Domain").orEmpty()
                        """{"code":0,"data":{"uid":"u1","nickname":"Alice","type":"enterprise","enterpriseId":""}}"""
                    }

                    request.url.encodedPath.endsWith("/v2/plugin/accounts") -> {
                        accountNameHeader = request.header("Authorization").orEmpty()
                        """{"code":0,"data":{"accounts":[{"uid":"u1","enterpriseId":"ent-1","enterpriseName":"Acme","type":"enterprise","lastLogin":true},{"uid":"u1","enterpriseId":"ent-2","enterpriseName":"Other","type":"enterprise"}]}}"""
                    }

                    else -> error("unexpected request: ${request.url}")
                }
            },
        )
        val credential = WorkBuddyAuth.completeSignIn(client, "st")
        assertEquals(access, credential.accessToken)
        assertEquals("ref", credential.refreshToken)
        assertEquals("u1", credential.accountId)
        assertEquals("Alice · Acme", credential.email)
        assertEquals("ent-1", credential.enterpriseId)
        assertEquals("www.workbuddy.ai", credential.domain)
        assertTrue(credential.expiresAt > System.currentTimeMillis())
        assertEquals("Bearer $access", accountNameHeader)
        assertEquals("www.workbuddy.ai", domainHeaded)
    }

    @Test
    fun `expiresAt falls back to jwt exp and long lived check handles missing claims`() {
        // 通过 refresh 走一遍核心解析路径
        val now = System.currentTimeMillis()
        val token = jwt(now / 1000, now / 1000 + 28 * 24 * 3600)
        val client = clientReturningJson(
            handler = { """{"code":0,"data":{"accessToken":"$token","refreshToken":"r"}}""" },
        )
        val previous = OAuthCredential(accessToken = "old", refreshToken = "old", expiresAt = 0)
        val next = runBlocking { WorkBuddyAuth.refresh(client, previous) }
        assertNotNull(next.expiresAt)
        assertTrue(next.expiresAt > now + 27 * 24 * 3600_000L)
        assertEquals("r", next.refreshToken?:"")
    }
}

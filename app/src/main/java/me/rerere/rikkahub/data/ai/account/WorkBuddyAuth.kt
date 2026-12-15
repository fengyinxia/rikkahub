package me.rerere.rikkahub.data.ai.account

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.provider.OAuthCredential
import me.rerere.ai.provider.providers.workbuddyai.WorkBuddyAIProtocol
import me.rerere.common.http.stringOrNull
import me.rerere.rikkahub.utils.JsonInstant
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.URLEncoder
import java.security.SecureRandom
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val SIGN_IN_TOTAL_MS = 5 * 60 * 1000L
private const val SIGN_IN_POLL_MS = 1000L
private const val SIGN_IN_REQUEST_TIMEOUT_MS = 15_000L
private const val AHEAD_MS = 10 * 86400 * 1000L
private const val AGED_MS = 86400 * 1000L
private val TOKEN_RETRY_CODES = setOf(11217)
private val ACCOUNT_RETRY_CODES = setOf(12151)
private val JSON_MEDIA = "application/json".toMediaType()

/**
 * WorkBuddy AI（国际版）账号登录与续期，协议与 magpie 插件
 * `@magpie-community/opencode-workbuddy-auth` 0.2.73 的 `workbuddy-ai` 站点一致。
 *
 * 浏览器登录不是 loopback 回调：先在 `/v2/plugin/auth/state` 取 state 和登录页地址，
 * 打开登录页后每秒轮询 `/v2/plugin/auth/token`，拿到 token 后再查
 * `/v2/plugin/login/account` 与 `/v2/plugin/accounts` 确定账号名和企业。
 */
internal object WorkBuddyAuth {
    data class SignInStart(
        val state: String,
        val authUrl: String,
    )

    private data class TokenData(
        val accessToken: String,
        val refreshToken: String?,
        val expiresAt: Long,
        val domain: String?,
    )

    private data class Enterprise(
        val id: String,
        val name: String?,
    )

    private class WorkBuddyApiException(
        val code: Int?,
        val httpStatus: Int,
        message: String,
    ) : IOException(message)

    suspend fun createSignIn(client: OkHttpClient): SignInStart {
        val data = callData(
            client = client,
            method = "POST",
            path = "/v2/plugin/auth/state?platform=${WorkBuddyAIProtocol.PLATFORM}",
            headers = mapOf(
                "X-No-Authorization" to "true",
                "X-No-User-Id" to "true",
                "X-No-Enterprise-Id" to "true",
                "X-No-Department-Info" to "true",
            ),
            body = JsonObject(emptyMap()),
        ) ?: error("WorkBuddy AI gave no sign-in page")
        val state = data.stringOrNull("state")?.takeIf { it.isNotBlank() }
            ?: error("WorkBuddy AI gave no sign-in state")
        val authUrlRaw = data.stringOrNull("authUrl")?.takeIf { it.isNotBlank() }
            ?: error("WorkBuddy AI gave no sign-in page")
        val base = authUrlRaw.toHttpUrlOrNull() ?: error("Invalid WorkBuddy AI sign-in URL")
        require(base.scheme == "https") { "WorkBuddy AI sign-in page isn't https" }
        val url = base.newBuilder()
            .removeAllQueryParameters("version")
            .addQueryParameter("version", WorkBuddyAIProtocol.APP_VERSION)
            .removeAllQueryParameters("loginSessionId")
            .addQueryParameter("loginSessionId", randomHex(16))
            .build()
        return SignInStart(state = state, authUrl = url.toString())
    }

    suspend fun completeSignIn(client: OkHttpClient, state: String): OAuthCredential {
        val deadline = System.currentTimeMillis() + SIGN_IN_TOTAL_MS
        val token = pollToken(client, state, deadline)
        val domain = token.domain?.takeIf { it.isNotBlank() } ?: WorkBuddyAIProtocol.DEFAULT_DOMAIN
        val who = pollAccount(client, state, token.accessToken, domain, deadline)
        val enterprise = enterpriseOf(client, token, who, domain)
        val uid = who.stringOrNull("uid")?.trim().orEmpty()
        val person = who.stringOrNull("nickname")?.trim()?.takeIf { it.isNotEmpty() }
            ?: who.stringOrNull("phoneNumber")?.trim()?.takeIf { it.isNotEmpty() }
            ?: uid
        val accountName = if (enterprise != null) {
            val team = enterprise.name?.takeIf { it.isNotBlank() }
                ?: "enterprise ${enterprise.id.takeLast(6)}"
            if (person.isNotBlank()) "$person · $team" else team
        } else {
            person
        }
        return OAuthCredential(
            accessToken = token.accessToken,
            refreshToken = token.refreshToken,
            expiresAt = token.expiresAt,
            accountId = uid.takeIf { it.isNotEmpty() },
            email = accountName.takeIf { it.isNotBlank() },
            domain = domain,
            enterpriseId = enterprise?.id?.takeIf { it.isNotBlank() },
        )
    }

    suspend fun refresh(client: OkHttpClient, credential: OAuthCredential): OAuthCredential {
        val refreshToken = credential.refreshToken
            ?: error("WorkBuddy AI: session expired, please sign in again")
        val domain = credential.domain?.takeIf { it.isNotBlank() }?.trim()
            ?: WorkBuddyAIProtocol.DEFAULT_DOMAIN
        val headers = buildMap {
            put("X-Refresh-Token", refreshToken)
            put("X-Auth-Refresh-Source", "plugin")
            put("X-Domain", domain)
            credential.enterpriseId?.takeIf { it.isNotBlank() }?.let { id ->
                put("X-Enterprise-Id", id)
                put("X-Tenant-Id", id)
            }
        }
        val data = callData(
            client = client,
            method = "POST",
            path = "/v2/plugin/auth/token/refresh",
            headers = headers,
            body = JsonObject(emptyMap()),
            endpoint = WorkBuddyAIProtocol.endpoint(domain),
        ) ?: error("WorkBuddy AI gave no refreshed token")
        val now = System.currentTimeMillis()
        val accessToken = data.stringOrNull("accessToken")?.takeIf { it.isNotEmpty() }
            ?: error("WorkBuddy AI gave no refreshed token")
        val nextRefreshToken = data.stringOrNull("refreshToken")?.takeIf { it.isNotEmpty() }
            ?: credential.refreshToken
        val nextDomain = data.stringOrNull("domain")?.takeIf { it.isNotBlank() } ?: domain
        return credential.copy(
            accessToken = accessToken,
            refreshToken = nextRefreshToken,
            expiresAt = parseExpiresAt(data, accessToken, now),
            domain = nextDomain,
        )
    }

    /**
     * WorkBuddy 的长寿命 access token（约 28 天）在快到期前 10 天，或者已签发满 1 天时提前续期；
     * 每次续期都会换一个新的 30 天 refresh token，常用账号因此不会掉登录。
     */
    fun shouldRefreshAhead(credential: OAuthCredential, now: Long = System.currentTimeMillis()): Boolean {
        if (credential.refreshToken.isNullOrBlank()) return false
        val claims = decodeJwtPayload(credential.accessToken) ?: return false
        val iat = claims.claimLong("iat") ?: return false
        val exp = claims.claimLong("exp") ?: return false
        if (exp <= iat) return false
        val lifeMs = (exp - iat) * 1000L
        val expiresAt = credential.expiresAt.takeIf { it > 0 } ?: (exp * 1000L)
        val left = expiresAt - now
        val age = now - iat * 1000L
        return left > 0 && lifeMs >= AHEAD_MS * 2 && (left <= AHEAD_MS || age >= AGED_MS)
    }

    private suspend fun pollToken(
        client: OkHttpClient,
        state: String,
        deadline: Long,
    ): TokenData {
        val query = encode(state)
        var missed = 0
        while (true) {
            if (System.currentTimeMillis() >= deadline) {
                error("WorkBuddy AI didn't confirm the sign-in within 5 minutes; sign in again")
            }
            try {
                val data = callData(client, "GET", "/v2/plugin/auth/token?state=$query")
                missed = 0
                if (data != null && data.isNotEmpty()) {
                    return parseToken(data, System.currentTimeMillis())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: WorkBuddyApiException) {
                if (e.code in TOKEN_RETRY_CODES || e.httpStatus == 408 || e.httpStatus == 429) {
                    missed = 0
                } else {
                    throw e
                }
            } catch (e: IOException) {
                if (++missed >= 3) {
                    throw IOException("WorkBuddy AI didn't answer the sign-in check: ${e.message}", e)
                }
            }
            delay(SIGN_IN_POLL_MS)
        }
    }

    private suspend fun pollAccount(
        client: OkHttpClient,
        state: String,
        accessToken: String,
        domain: String,
        deadline: Long,
    ): JsonObject {
        val query = encode(state)
        val headers = mapOf(
            "Authorization" to "Bearer $accessToken",
            "X-Domain" to domain,
            "X-No-User-Id" to "true",
            "X-No-Enterprise-Id" to "true",
        )
        var missed = 0
        while (true) {
            if (System.currentTimeMillis() >= deadline) {
                error("WorkBuddy AI didn't confirm the sign-in account within 5 minutes; sign in again")
            }
            try {
                val data = callData(client, "GET", "/v2/plugin/login/account?state=$query", headers)
                missed = 0
                if (data != null && data.isNotEmpty()) return data
            } catch (e: CancellationException) {
                throw e
            } catch (e: WorkBuddyApiException) {
                if (e.code in ACCOUNT_RETRY_CODES || e.httpStatus == 408 || e.httpStatus == 429) {
                    missed = 0
                } else {
                    throw e
                }
            } catch (e: IOException) {
                if (++missed >= 3) {
                    throw IOException("WorkBuddy AI didn't answer the sign-in account check: ${e.message}", e)
                }
            }
            delay(SIGN_IN_POLL_MS)
        }
    }

    private suspend fun enterpriseOf(
        client: OkHttpClient,
        token: TokenData,
        who: JsonObject,
        domain: String,
    ): Enterprise? {
        val own = who.stringOrNull("enterpriseId")?.trim().orEmpty()
        val type = who.stringOrNull("type")?.trim()?.lowercase().orEmpty()
        val whoName = who.stringOrNull("enterpriseName")?.trim().orEmpty()
        if (own.isEmpty() && (type.isEmpty() || type == "personal")) return null
        if (own.isNotEmpty() && whoName.isNotEmpty()) return Enterprise(own, whoName)

        val list = try {
            callData(
                client = client,
                method = "GET",
                path = "/v2/plugin/accounts",
                headers = mapOf(
                    "Authorization" to "Bearer ${token.accessToken}",
                    "X-Domain" to domain,
                ),
                endpoint = WorkBuddyAIProtocol.endpoint(domain),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        val accounts = (list?.get("accounts") as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        val uid = who.stringOrNull("uid")
        val mine = accounts.filter {
            it.stringOrNull("uid") == uid && !it.stringOrNull("enterpriseId").isNullOrBlank()
        }
        if (own.isNotEmpty()) {
            val match = mine.firstOrNull { it.stringOrNull("enterpriseId")?.trim() == own }
            return Enterprise(
                id = own,
                name = match?.stringOrNull("enterpriseName")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: whoName.takeIf { it.isNotEmpty() },
            )
        }
        val same = mine.filter { it.stringOrNull("type")?.trim()?.lowercase() == type }
        val last = mine.filter { it.isTruthy("lastLogin") }
        val pick = when {
            same.size == 1 -> same[0]
            last.size == 1 -> last[0]
            mine.size == 1 -> mine[0]
            else -> null
        }
        val id = pick?.stringOrNull("enterpriseId")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return Enterprise(
            id = id,
            name = pick.stringOrNull("enterpriseName")?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

    private fun parseToken(data: JsonObject, now: Long): TokenData {
        val accessToken = data.stringOrNull("accessToken")?.takeIf { it.isNotEmpty() }
            ?: error("WorkBuddy AI sent back no token")
        return TokenData(
            accessToken = accessToken,
            refreshToken = data.stringOrNull("refreshToken")?.takeIf { it.isNotEmpty() },
            expiresAt = parseExpiresAt(data, accessToken, now),
            domain = data.stringOrNull("domain")?.takeIf { it.isNotBlank() },
        )
    }

    private fun parseExpiresAt(data: JsonObject, accessToken: String, now: Long): Long {
        data.stringOrNull("expiresAt")?.toLongOrNull()?.takeIf { it > 0 }?.let { return it }
        data.stringOrNull("expiresIn")?.toLongOrNull()?.takeIf { it > 0 }?.let { return now + it * 1000L }
        return decodeJwtPayload(accessToken)?.claimLong("exp")?.let { it * 1000L } ?: 0L
    }

    private suspend fun callData(
        client: OkHttpClient,
        method: String,
        path: String,
        headers: Map<String, String> = emptyMap(),
        body: JsonObject? = null,
        endpoint: String = WorkBuddyAIProtocol.ENDPOINT,
    ): JsonObject? {
        val builder = Request.Builder()
            .url(endpoint + path)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .header("User-Agent", WorkBuddyAIProtocol.APP_USER_AGENT)
        headers.forEach { (name, value) -> builder.header(name, value) }
        when (method) {
            "GET" -> builder.get()
            else -> builder.post((body ?: JsonObject(emptyMap())).toString().toRequestBody(JSON_MEDIA))
        }
        val call = client.newCall(builder.build())
        val response = withTimeoutOrNull(SIGN_IN_REQUEST_TIMEOUT_MS) { call.awaitCancellable() }
            ?: run {
                call.cancel()
                throw IOException("WorkBuddy AI request timed out")
            }
        response.use { res ->
            val raw = res.body.string()
            val env = runCatching { JsonInstant.parseToJsonElement(raw).jsonObject }.getOrNull()
            val code = env?.stringOrNull("code")?.toIntOrNull() ?: 0
            if (!res.isSuccessful || code != 0) {
                val message = env?.stringOrNull("msg")
                    ?: env?.stringOrNull("message")
                    ?: (env?.get("error") as? JsonObject)?.stringOrNull("message")
                    ?: raw.trim().take(200).ifEmpty { res.message }
                throw WorkBuddyApiException(
                    code = code.takeIf { it != 0 },
                    httpStatus = res.code,
                    message = "WorkBuddy AI: $message" + if (code != 0) " ($code)" else "",
                )
            }
            return env?.get("data") as? JsonObject
        }
    }

    private suspend fun Call.awaitCancellable(): Response = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { runCatching { cancel() } }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                if (continuation.isActive) {
                    continuation.resume(response) { _, _, _ -> runCatching { response.close() } }
                } else {
                    runCatching { response.close() }
                }
            }
        })
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun randomHex(bytes: Int): String {
        val data = ByteArray(bytes)
        SecureRandom().nextBytes(data)
        return data.joinToString("") { "%02x".format(it) }
    }

    private fun JsonObject.isTruthy(key: String): Boolean {
        val primitive = get(key) as? JsonPrimitive ?: return false
        if (primitive.booleanOrNull != null) return primitive.booleanOrNull == true
        val content = primitive.contentOrNull ?: return false
        if (content.isEmpty() || content == "false") return false
        return content.toDoubleOrNull()?.let { it != 0.0 } ?: true
    }
}

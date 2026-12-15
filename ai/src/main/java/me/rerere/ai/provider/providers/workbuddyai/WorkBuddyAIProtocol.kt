package me.rerere.ai.provider.providers.workbuddyai

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.provider.OAuthCredential
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.json
import me.rerere.common.http.stringOrNull
import okhttp3.Request

/**
 * WorkBuddy AI（国际版）的接口常量与请求头，与 magpie 插件
 * `@magpie-community/opencode-workbuddy-auth` 0.2.73 的 `workbuddy-ai` 站点一致。
 */
object WorkBuddyAIProtocol {
    const val ENDPOINT = "https://www.workbuddy.ai"
    const val DEFAULT_DOMAIN = "www.workbuddy.ai"

    // 2026-12-11 的 WorkBuddy AI 5.12.4 与其内置 CLI 2.181.0
    const val APP_VERSION = "5.12.4"
    const val CLI_VERSION = "2.181.0"
    const val APP_NAME = "workbuddy-ai"
    const val PLATFORM = "workbuddy-ai"
    const val USER_AGENT = "WorkBuddy/$APP_VERSION $APP_NAME/$APP_VERSION CLI/$CLI_VERSION"
    const val APP_USER_AGENT = "WorkBuddy/$APP_VERSION"

    private val CLOUD_HOSTED = listOf(
        Regex("^[a-z0-9-]+\\.sso\\.copilot\\.tencent\\.com$"),
        Regex("^[a-z0-9-]+\\.copilot\\.qq\\.com$"),
        Regex("^[a-z0-9-]+\\.sso\\.codebuddy\\.cn$"),
    )
    private val IOA = setOf("tencent.sso.copilot.tencent.com", "tencent.sso.codebuddy.cn")

    /** 云托管企业账号的请求走企业自己的域名，其它账号走国际版默认域名 */
    fun endpoint(domain: String?): String {
        val d = domain?.trim()?.lowercase().orEmpty()
        if (d.isEmpty() || d in IOA) return ENDPOINT
        return if (CLOUD_HOSTED.any { it.matches(d) }) "https://$d" else ENDPOINT
    }

    fun domain(credential: OAuthCredential): String =
        credential.domain?.takeIf { it.isNotBlank() }?.trim() ?: DEFAULT_DOMAIN

    /** 普通模型/配置请求的账号头（Authorization 由 configureAccountAuth 写入） */
    fun applyAccountHeaders(
        builder: Request.Builder,
        credential: OAuthCredential,
        userAgent: String = USER_AGENT,
    ) {
        builder.header("X-User-Id", credential.accountId.orEmpty())
        builder.header("X-Domain", domain(credential))
        builder.header("X-Product", "SaaS")
        builder.header("X-IDE-Type", "WorkBuddy")
        builder.header("User-Agent", userAgent)
        builder.header("X-Requested-With", "XMLHttpRequest")
        builder.header("X-Agent-Intent", "craft")
        builder.header("X-Agent-Purpose", "conversation")
        builder.header("X-IDE-Name", "WorkBuddy")
        builder.header("X-IDE-Version", APP_VERSION)
        credential.enterpriseId?.takeIf { it.isNotBlank() }?.let { id ->
            builder.header("X-Enterprise-Id", id)
            builder.header("X-Tenant-Id", id)
        }
    }

    /** 计费接口的头（meter）：没有 chat 的客户端归因字段，UA 只带 WorkBuddy/<版本> */
    fun applyMeterHeaders(builder: Request.Builder, credential: OAuthCredential) {
        builder.header("Authorization", "Bearer ${credential.accessToken}")
        builder.header("X-User-Id", credential.accountId.orEmpty())
        builder.header("X-Domain", domain(credential))
        builder.header("X-Product", "SaaS")
        builder.header("X-IDE-Type", "WorkBuddy")
        builder.header("User-Agent", APP_USER_AGENT)
        builder.header("Content-Type", "application/json")
        builder.header("Accept", "application/json")
        credential.enterpriseId?.takeIf { it.isNotBlank() }?.let { id ->
            builder.header("X-Enterprise-Id", id)
            builder.header("X-Tenant-Id", id)
        }
    }
}

private const val RESTRICTED_HINT =
    "WorkBuddy AI restricted this account for unusual activity; it stays out until WorkBuddy lifts that, which an appeal (Submit feedback in WorkBuddy) asks for"
private const val EXHAUSTED_HINT =
    "WorkBuddy AI requires an active credit package even for free models; check your account package balance"
private const val REFUSED_HINT =
    "WorkBuddy AI refused words in this client's prompt (most often its system prompt); try another assistant system prompt or another provider"

internal fun workBuddyErrorMessage(status: Int, raw: String): String {
    val element = runCatching { json.parseToJsonElement(raw) }.getOrNull()
    val root = element as? JsonObject
    val errorObj = root?.get("error") as? JsonObject
    val rootErrorPrimitive = (root?.get("error") as? JsonPrimitive)?.contentOrNull
    val msg = errorObj?.stringOrNull("message")
        ?: errorObj?.stringOrNull("msg")
        ?: root?.stringOrNull("msg")
        ?: root?.stringOrNull("message")
        ?: rootErrorPrimitive
        ?: raw.trim().take(300).ifEmpty { "HTTP $status" }
    val codeElement = errorObj?.get("internal_code")
        ?: errorObj?.get("code")
        ?: root?.get("code")
    val code = (codeElement as? JsonPrimitive)?.contentOrNull
    val full = (msg + (code?.takeIf { it.isNotBlank() }?.let { " (code $it)" } ?: "")).trim()
    val lower = (raw + " " + full).lowercase()
    val hint = when {
        code == "11140" || "account has been restricted due to unusual activity" in lower -> RESTRICTED_HINT
        code == "14018" || "credits exhausted" in lower -> EXHAUSTED_HINT
        code == "11128" || "unapproved channel" in lower || "illegal api invocation" in lower -> REFUSED_HINT
        status == 401 -> "WorkBuddy AI refused this account's sign-in; sign in again"
        else -> null
    }
    return buildString {
        append("WorkBuddy AI: ")
        append(full)
        if (hint != null) {
            append(". ")
            append(hint)
        }
    }
}

internal fun parseWorkBuddyStreamError(element: kotlinx.serialization.json.JsonElement): HttpException =
    HttpException(workBuddyErrorMessage(200, element.toString()))

internal fun JsonObject.workBuddyEnvelopeData(): JsonObject? {
    val code = stringOrNull("code")?.toIntOrNull() ?: 0
    if (code != 0) {
        val msg = stringOrNull("msg") ?: stringOrNull("message") ?: "error $code"
        throw HttpException("WorkBuddy AI: $msg ($code)")
    }
    return get("data") as? JsonObject
}

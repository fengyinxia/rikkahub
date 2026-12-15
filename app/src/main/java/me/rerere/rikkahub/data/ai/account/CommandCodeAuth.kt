package me.rerere.rikkahub.data.ai.account

import android.net.Uri
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.provider.OAuthCredential

/**
 * Command Code 账号登录的协议参数，与 Command Code CLI 1.96.1 的 `buildCommandAuthUrl` 一致。
 *
 * 不是标准 OAuth：浏览器里登录 Command Code Studio 并批准后，页面把一把新建的 API Key
 * 以表单 POST 到本机回调（字段 `apiKey`、`state`、`userId`、`userName`、`keyName`）。
 * 这把 Key 不过期，也没有 refresh token，被撤销后只能重新登录。
 */
internal object CommandCodeAuth {
    private const val STUDIO_URL = "https://commandcode.ai"
    const val API_BASE_URL = "https://api.commandcode.ai"
    const val CALLBACK_PATH = "/callback"
    const val CALLBACK_HOST = "127.0.0.1"
    const val API_KEY_PARAMETER = "apiKey"
    const val WHOAMI_ENDPOINT = "$API_BASE_URL/v1/whoami"
    const val SUBSCRIPTIONS_ENDPOINT = "$API_BASE_URL/v1/billing/subscriptions"

    // mode=redirect：登录页以表单 POST 交回 Key，而不是用 fetch 跨域发 JSON
    fun authorizationUrl(redirectUri: String, state: String): String =
        Uri.parse("$STUDIO_URL/studio/auth/cli").buildUpon()
            .appendQueryParameter("callback", redirectUri)
            .appendQueryParameter("state", state)
            .appendQueryParameter("mode", "redirect")
            .build()
            .toString()

    /**
     * 用 `GET /v1/whoami` 校验过的 Key 生成凭据；[subscription] 是 `GET /v1/billing/subscriptions` 的响应，
     * 查不到时为 null，只影响界面上的套餐名。
     */
    fun toCredential(apiKey: String, whoami: JsonObject, subscription: JsonObject?): OAuthCredential {
        val user = whoami["user"] as? JsonObject
        val planId = (subscription?.get("data") as? JsonObject)?.claimString("planId")
        return OAuthCredential(
            accessToken = apiKey,
            accountId = user?.claimString("id"),
            email = user?.claimString("email") ?: user?.claimString("userName"),
            plan = planId?.let(::planDisplayName),
        )
    }

    // 与 CLI 的套餐表一致，按前缀匹配，长的优先：individual-goat 不能被当成 individual-go
    private val PLAN_NAMES = listOf(
        "individual-provider" to "Provider",
        "individual-pro-v1" to "Pro",
        "individual-go-v1" to "Go",
        "individual-ultra" to "Ultra",
        "individual-goat" to "GOAT",
        "individual-max" to "Max",
        "individual-pro" to "Pro",
        "individual-go" to "Go",
        "teams-pro" to "Teams Pro",
    )

    fun planDisplayName(planId: String): String {
        val id = planId.trim().lowercase().replace('_', '-')
        return PLAN_NAMES.firstOrNull { (prefix, _) -> id.startsWith(prefix) }?.second ?: planId
    }
}

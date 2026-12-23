package me.rerere.search

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.search.SearchService.Companion.json
import me.rerere.search.SearchServiceOptions.KeenableOptions
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

object KeenableSearchService : SearchService<KeenableOptions> {
    override val name = "Keenable"

    @Composable
    override fun Description() {
        val uriHandler = LocalUriHandler.current
        TextButton(onClick = { uriHandler.openUri("https://app.keenable.ai/console") }) {
            Text(stringResource(R.string.click_to_get_api_key))
        }
    }

    override fun parameters(options: KeenableOptions) = input("query", SEARCH_QUERY_DESCRIPTION)

    override fun scrapingParameters(options: KeenableOptions) = input("url", "URL of the web page to read")

    private fun input(field: String, description: String) = InputSchema.Obj(
        properties = buildJsonObject {
            putJsonObject(field) {
                put("type", "string")
                put("description", description)
            }
        },
        required = listOf(field),
    )

    override suspend fun search(
        params: JsonObject,
        commonOptions: SearchCommonOptions,
        serviceOptions: KeenableOptions,
    ): Result<SearchResult> = request("search", serviceOptions, {
        put("query", params.requiredText("query"))
        put("max_results", commonOptions.resultSize.coerceIn(1, 50))
    }) { pages ->
        SearchResult(items = pages.map { page ->
            SearchResult.SearchResultItem(
                title = page.title ?: page.url,
                url = page.url,
                text = page.snippet?.takeIf { it.isNotBlank() } ?: page.description.orEmpty(),
                publishedDate = page.publishedAt,
            )
        })
    }

    override suspend fun scrape(
        params: JsonObject,
        commonOptions: SearchCommonOptions,
        serviceOptions: KeenableOptions,
    ): Result<ScrapedResult> = request("fetch", serviceOptions, {
        putJsonArray("urls") { add(params.requiredText("url")) }
    }) { pages ->
        val page = pages.singleOrNull() ?: error("Keenable returned no page")
        page.error?.let { error("Keenable: ${it.message ?: it.code ?: "Page fetch failed"}") }
        val result = ScrapedResultUrl(
            url = page.url,
            content = page.content ?: error("Keenable returned no content"),
            metadata = ScrapedResultMetadata(
                title = page.title,
                description = page.description,
                publishedDate = page.publishedAt,
            ),
        )
        ScrapedResult(urls = listOf(result))
    }

    private fun JsonObject.requiredText(field: String) =
        get(field)?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: error("$field is required")

    private suspend fun <T> request(
        operation: String,
        options: KeenableOptions,
        body: JsonObjectBuilder.() -> Unit,
        convert: (List<Page>) -> T,
    ): Result<T> = withContext(Dispatchers.IO) {
        try {
            val key = SearchService.keyRoulette.next(options.apiKey, options.id.toString()).trim()
            val path = if (key.isEmpty()) "$operation/public" else operation
            val request = Request.Builder()
                .url("https://api.keenable.ai/v1/$path")
                .header("X-Keenable-Title", "RikkaHub")
                .apply { if (key.isNotEmpty()) header("X-API-Key", key) }
                .post(buildJsonObject(body).toString().toRequestBody("application/json".toMediaType()))
                .build()
            SearchService.httpClient.newCall(request).await().use { response ->
                val text = response.body.string()
                if (!response.isSuccessful) {
                    val detail = runCatching { json.decodeFromString<ApiError>(text) }.getOrNull()
                    error("Keenable HTTP ${response.code}: ${detail?.message ?: detail?.code ?: response.message}")
                }
                Result.success(convert(json.decodeFromString<Results>(text).results))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    @Serializable
    private data class Results(val results: List<Page>)

    @Serializable
    private data class Page(
        val url: String,
        val title: String? = null,
        val snippet: String? = null,
        val description: String? = null,
        val content: String? = null,
        @SerialName("published_at") val publishedAt: String? = null,
        val error: ApiError? = null,
    )

    @Serializable
    private data class ApiError(val code: String? = null, val message: String? = null)
}

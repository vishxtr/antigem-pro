package ai.antigem.data.web

import android.net.Uri
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class SearchResult(
    val title: String,
    val url: String,
    val snippet: String
)

data class WebpageContent(
    val title: String,
    val url: String,
    val text: String,
    val charCount: Int
)

/**
 * Free native Web Search and Webpage Reader.
 * Requires zero API keys or tokens. Uses DuckDuckGo HTML search & Jsoup content extractor.
 */
object WebSearchManager {

    private const val TAG = "WebSearchManager"
    private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .followRedirects(true)
        .build()

    /**
     * Searches DuckDuckGo for top web results (HTML endpoint with automatic Lite fallback).
     */
    suspend fun search(query: String, maxResults: Int = 5): Result<List<SearchResult>> = withContext(Dispatchers.IO) {
        val safeMax = maxResults.coerceIn(1, 20)
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return@withContext Result.failure(IllegalArgumentException("Empty search query"))
        try {
            val encodedQuery = URLEncoder.encode(cleanQuery, "UTF-8")
            val url = "https://html.duckduckgo.com/html/?q=$encodedQuery"

            val request = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .build()

            val html = httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    val lite = searchLite(cleanQuery, safeMax)
                    if (lite.isSuccess && lite.getOrNull()?.isNotEmpty() == true) {
                        return@withContext lite
                    }
                    return@withContext Result.failure(Exception("Search HTTP request failed with code ${response.code}"))
                }
                response.body?.string() ?: return@withContext searchLite(cleanQuery, safeMax)
            }
            val doc = Jsoup.parse(html)

            val results = mutableListOf<SearchResult>()
            val resultElements = doc.select(".results .result")

            for (element in resultElements) {
                if (results.size >= safeMax) break

                val titleElem = element.selectFirst(".result__title a") ?: continue
                val snippetElem = element.selectFirst(".result__snippet")

                val title = titleElem.text().trim()
                val resultUrl = normalizeDdgUrl(titleElem.attr("href"))
                val snippet = snippetElem?.text()?.trim() ?: ""

                if (title.isNotBlank() && resultUrl.isNotBlank() && !resultUrl.startsWith("/")) {
                    results.add(SearchResult(title = title, url = resultUrl, snippet = snippet))
                }
            }

            if (results.isEmpty()) {
                val liteResults = searchLite(cleanQuery, safeMax)
                if (liteResults.isSuccess && liteResults.getOrNull()?.isNotEmpty() == true) {
                    return@withContext liteResults
                }
            }

            Result.success(results)
        } catch (e: Exception) {
            Log.w(TAG, "Primary search failed for query '$cleanQuery', trying lite fallback", e)
            val lite = searchLite(cleanQuery, safeMax)
            if (lite.isSuccess && lite.getOrNull()?.isNotEmpty() == true) {
                return@withContext lite
            }
            Result.failure(e)
        }
    }

    internal fun normalizeDdgUrl(rawHref: String): String {
        var resultUrl = rawHref.trim()
        if (resultUrl.contains("uddg=")) {
            runCatching {
                val after = resultUrl.substringAfter("uddg=").substringBefore('&')
                val decoded = URLDecoder.decode(after, "UTF-8")
                if (decoded.isNotBlank()) resultUrl = decoded
            }
        }
        if (resultUrl.startsWith("//")) resultUrl = "https:$resultUrl"
        return resultUrl
    }

    private fun searchLite(query: String, maxResults: Int): Result<List<SearchResult>> {
        return try {
            val encodedQuery = URLEncoder.encode(query, "UTF-8")
            val url = "https://lite.duckduckgo.com/lite/?q=$encodedQuery"

            val request = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .build()

            val html = httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return Result.failure(Exception("Lite search HTTP ${response.code}"))
                }
                response.body?.string() ?: return Result.failure(Exception("Empty lite response"))
            }
            val doc = Jsoup.parse(html)

            val results = mutableListOf<SearchResult>()
            val links = doc.select("a.result-link")
            val snippets = doc.select("td.result-snippet")

            for (i in links.indices) {
                if (results.size >= maxResults) break
                val title = links[i].text().trim()
                val href = normalizeDdgUrl(links[i].attr("href"))
                val snippet = if (i < snippets.size) snippets[i].text().trim() else ""

                if (title.isNotBlank() && href.isNotBlank() && !href.startsWith("/")) {
                    results.add(SearchResult(title, href, snippet))
                }
            }
            Result.success(results)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Reads and extracts clean readable markdown text from a target URL.
     */
    suspend fun readUrl(url: String, maxLength: Int = 6000): Result<WebpageContent> = withContext(Dispatchers.IO) {
        try {
            var targetUrl = url.trim()
            if (!targetUrl.startsWith("http://") && !targetUrl.startsWith("https://")) {
                targetUrl = "https://$targetUrl"
            }

            val request = Request.Builder()
                .url(targetUrl)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .build()

            val (contentType, bodyText) = httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(Exception("Failed to fetch URL, HTTP ${response.code}"))
                }
                val ct = response.header("Content-Type") ?: ""
                val txt = response.body?.string() ?: return@withContext Result.failure(Exception("Empty webpage body"))
                ct to txt
            }
            if (!contentType.contains("text/html") && !contentType.contains("application/xhtml") && !contentType.contains("text/plain")) {
                val rawBody = bodyText.take(maxLength)
                return@withContext Result.success(
                    WebpageContent(
                        title = targetUrl,
                        url = targetUrl,
                        text = rawBody,
                        charCount = rawBody.length
                    )
                )
            }

            val doc: Document = Jsoup.parse(bodyText, targetUrl)

            val pageTitle = doc.title().trim().ifEmpty { targetUrl }

            // Strip non-content and noise elements
            doc.select("script, style, noscript, nav, footer, header, iframe, svg, form, aside, .advertisement, .ads, .sidebar, .menu, .cookie-banner, .popup").remove()

            // Find main container or fallback to body
            val mainContentElem: Element = doc.selectFirst("article, main, [role=main], .content, #content, .post, .article") ?: doc.body()

            val textBuilder = StringBuilder()

            // Extract headings, paragraphs, and list items
            val contentNodes = mainContentElem.select("h1, h2, h3, h4, h5, h6, p, li, pre, blockquote, table")
            if (contentNodes.isNotEmpty()) {
                for (node in contentNodes) {
                    val text = node.text().trim()
                    if (text.isBlank()) continue

                    val tagName = node.tagName().lowercase()
                    when {
                        tagName.startsWith("h") -> {
                            val level = tagName.removePrefix("h").toIntOrNull() ?: 2
                            textBuilder.append("\n\n" + "#".repeat(level) + " " + text + "\n")
                        }
                        tagName == "li" -> {
                            textBuilder.append("\n- ").append(text)
                        }
                        tagName == "pre" -> {
                            textBuilder.append("\n```\n").append(text).append("\n```\n")
                        }
                        tagName == "blockquote" -> {
                            textBuilder.append("\n> ").append(text).append("\n")
                        }
                        else -> {
                            textBuilder.append("\n\n").append(text)
                        }
                    }

                    if (textBuilder.length >= maxLength) break
                }
            } else {
                textBuilder.append(mainContentElem.text().trim())
            }

            val cleanText = textBuilder.toString().trim()
            val truncatedText = if (cleanText.length > maxLength) {
                cleanText.take(maxLength) + "\n\n...(content truncated for length)"
            } else cleanText

            Result.success(
                WebpageContent(
                    title = pageTitle,
                    url = targetUrl,
                    text = truncatedText.ifEmpty { "(No readable text found on page)" },
                    charCount = truncatedText.length
                )
            )

        } catch (e: Exception) {
            Log.e(TAG, "Failed to read URL: $url", e)
            Result.failure(e)
        }
    }
}

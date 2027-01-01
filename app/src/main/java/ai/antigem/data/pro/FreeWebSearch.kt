package ai.antigem.data.pro

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.LinkedHashMap

/**
 * Ultra-fast, 100% free web search & reader engine (zero paid API keys or subscriptions).
 *
 * Strategy:
 * 1. Check local bounded TTL cache first (< 1 ms).
 * 2. Race free sources in parallel: DuckDuckGo Lite/HTML + Wikipedia OpenSearch (+ optional SearXNG URL).
 * 3. Deduplicate & return ranked compact results.
 * 4. For page reading: fetch raw HTML directly and distill via Rust `libantipro_core.so` (< 2 ms);
 *    fall back to free Jina Reader (`https://r.jina.ai/<url>`) only when the raw page is JS-empty.
 */
object FreeWebSearch {

    data class SearchResult(
        val title: String,
        val url: String,
        val snippet: String,
        val source: String
    )

    data class CachedValue<T>(val value: T, val expiresAtMs: Long)

    private const val SEARCH_TTL_MS = 15L * 60L * 1000L
    private const val PAGE_TTL_MS = 60L * 60L * 1000L
    private const val MAX_CACHE_ENTRIES = 64
    private const val CONNECT_TIMEOUT_MS = 3_500
    private const val READ_TIMEOUT_MS = 4_500
    private const val UA = "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36"

    private val lock = Any()
    private val searchCache = object : LinkedHashMap<String, CachedValue<List<SearchResult>>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedValue<List<SearchResult>>>?) =
            size > MAX_CACHE_ENTRIES
    }
    private val pageCache = object : LinkedHashMap<String, CachedValue<String>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedValue<String>>?) =
            size > MAX_CACHE_ENTRIES
    }

    @Volatile var searxngBaseUrl: String = ""

    /** Distills raw HTML to compact Markdown (Rust native fast path, pure-Kotlin fallback). */
    fun distillHtml(html: String, maxChars: Int = 8_000): String {
        val cap = maxChars.coerceIn(64, 50_000)
        return AntiproRustCore.distillHtmlOrNull(html, cap) ?: distillHtmlKotlin(html, cap)
    }

    /** Pure-Kotlin fallback HTML distiller (also exercised directly on JVM unit tests). */
    fun distillHtmlKotlin(html: String, maxChars: Int = 8_000): String {
        if (html.isEmpty() || maxChars <= 0) return ""
        val cleaned = html
            .replace(Regex("(?is)<!--.*?-->"), " ")
            .replace(Regex("(?is)<(script|style|noscript|svg|nav|footer|header)\\b[^>]*>.*?</\\1>"), " ")
            .replace(Regex("(?i)<br\\s*/?>"), "\n")
            .replace(Regex("(?i)</?(p|div|li|tr|h[1-6]|section|article|main|pre|blockquote)\\b[^>]*>"), "\n")
            .replace(Regex("<[^>]+>"), " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&nbsp;", " ")
            .replace(Regex("[ \\t]+"), " ")
            .replace(Regex("\\n{2,}"), "\n")
            .trim()
        return if (cleaned.length <= maxChars) cleaned else cleaned.take(maxChars).trimEnd()
    }

    /** Extracts `(title, url, snippet)` hits from DuckDuckGo HTML/Lite markup. */
    fun parseDuckDuckGoHtml(html: String, limit: Int = 8): List<SearchResult> {
        if (html.isBlank()) return emptyList()
        val linkRegex = Regex("""(?is)<a[^>]*class="[^"]*result-link[^"]*"[^>]*href="([^"]+)"[^>]*>(.*?)</a>""")
        val altRegex = Regex("""(?is)<a[^>]*class="[^"]*result__a[^"]*"[^>]*href="([^"]+)"[^>]*>(.*?)</a>""")
        val matches = (linkRegex.findAll(html).toList().ifEmpty { altRegex.findAll(html).toList() })
        val out = ArrayList<SearchResult>(limit)
        val seen = HashSet<String>()
        for (m in matches) {
            val rawHref = m.groupValues[1].replace("&amp;", "&").trim()
            val url = unwrapDdgRedirect(rawHref)
            if (!url.startsWith("http://") && !url.startsWith("https://")) continue
            if (!seen.add(url)) continue
            val title = distillHtmlKotlin(m.groupValues[2], 160).replace("\n", " ").trim()
            if (title.isEmpty()) continue
            out.add(SearchResult(title, url, "", "ddg"))
            if (out.size >= limit) break
        }
        return out
    }

    private fun unwrapDdgRedirect(href: String): String {
        val idx = href.indexOf("uddg=")
        if (idx < 0) return if (href.startsWith("//")) "https:$href" else href
        val encoded = href.substring(idx + 5).substringBefore('&')
        return runCatching { java.net.URLDecoder.decode(encoded, "UTF-8") }.getOrDefault(href)
    }

    /** Parallel zero-key search across DDG Lite + Wikipedia (+ optional SearXNG) with TTL cache. */
    suspend fun search(query: String, limit: Int = 6, nowMs: Long = System.currentTimeMillis()): List<SearchResult> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val cap = limit.coerceIn(1, 15)
        val cacheKey = "${q.lowercase()}|$cap"
        synchronized(lock) {
            searchCache[cacheKey]?.let { if (nowMs < it.expiresAtMs) return it.value }
        }
        val encoded = URLEncoder.encode(q, "UTF-8")
        val merged = coroutineScope {
            val ddgJob = async(Dispatchers.IO) {
                runCatching {
                    val body = httpGet("https://lite.duckduckgo.com/lite/?q=$encoded")
                    parseDuckDuckGoHtml(body, cap)
                }.getOrDefault(emptyList())
            }
            val wikiJob = async(Dispatchers.IO) {
                runCatching {
                    val body = httpGet("https://en.wikipedia.org/w/api.php?action=opensearch&search=$encoded&limit=3&format=json")
                    parseWikipediaOpenSearch(body)
                }.getOrDefault(emptyList())
            }
            val searx = searxngBaseUrl.trim().trimEnd('/')
            val sxJob = if (searx.startsWith("http")) {
                async(Dispatchers.IO) {
                    runCatching {
                        val body = httpGet("$searx/search?q=$encoded&format=json")
                        parseSearxngJson(body, cap)
                    }.getOrDefault(emptyList())
                }
            } else null

            val seen = HashSet<String>()
            val out = ArrayList<SearchResult>(cap)
            val all = (sxJob?.await().orEmpty()) + ddgJob.await() + wikiJob.await()
            for (r in all) {
                if (seen.add(r.url)) {
                    out.add(r)
                    if (out.size >= cap) break
                }
            }
            out
        }
        if (merged.isNotEmpty()) {
            synchronized(lock) {
                searchCache[cacheKey] = CachedValue(merged, nowMs + SEARCH_TTL_MS)
            }
        }
        return merged
    }

    /** Pure-Kotlin parser for Wikipedia OpenSearch JSON `[query, [titles], [descs], [urls]]`. */
    fun parseWikipediaOpenSearch(json: String): List<SearchResult> {
        if (json.isBlank() || !json.trimStart().startsWith("[")) return emptyList()
        val urlMatches = Regex(""""(https://[a-z]+\.wikipedia\.org/wiki/[^"]+)"""").findAll(json).map { it.groupValues[1] }.toList()
        if (urlMatches.isEmpty()) return emptyList()
        return urlMatches.take(3).map { url ->
            val title = url.substringAfterLast("/wiki/").replace('_', ' ')
            SearchResult(title, url, "Wikipedia article", "wikipedia")
        }
    }

    private fun parseSearxngJson(json: String, limit: Int): List<SearchResult> {
        if (json.isBlank()) return emptyList()
        val urlRegex = Regex(""""url"\s*:\s*"(https?://[^"]+)"""")
        val titleRegex = Regex(""""title"\s*:\s*"([^"]+)"""")
        val urls = urlRegex.findAll(json).map { it.groupValues[1] }.toList()
        val titles = titleRegex.findAll(json).map { it.groupValues[1] }.toList()
        val count = minOf(urls.size, titles.size, limit)
        return (0 until count).map { i ->
            SearchResult(titles[i], urls[i], "", "searxng")
        }
    }

    /** Fetches URL and returns clean distilled Markdown (Rust fast path, Jina Reader fallback for JS SPAs). */
    suspend fun fetchMarkdown(url: String, maxChars: Int = 6_000, nowMs: Long = System.currentTimeMillis()): String {
        val target = url.trim()
        if (!target.startsWith("http://") && !target.startsWith("https://")) return ""
        val cacheKey = "$target|$maxChars"
        synchronized(lock) {
            pageCache[cacheKey]?.let { if (nowMs < it.expiresAtMs) return it.value }
        }
        val text = withContext(Dispatchers.IO) {
            val raw = runCatching { httpGet(target) }.getOrDefault("")
            val distilled = if (raw.isNotEmpty()) distillHtml(raw, maxChars) else ""
            if (distilled.length >= 160) {
                distilled
            } else {
                // JS-rendered page fallback via free Jina Reader (no key required)
                val jina = runCatching { httpGet("https://r.jina.ai/$target") }.getOrDefault("")
                if (jina.isNotBlank()) jina.take(maxChars).trimEnd() else distilled
            }
        }
        val sanitized = if (text.isNotBlank()) {
            TaintFirewall.inspectUntrustedText(text, TaintFirewall.TrustLevel.UNTRUSTED_WEB).sanitized
        } else {
            text
        }
        if (sanitized.isNotBlank()) {
            synchronized(lock) {
                pageCache[cacheKey] = CachedValue(sanitized, nowMs + PAGE_TTL_MS)
            }
        }
        return sanitized
    }

    /** One-shot parallel research: search + fetch top 3 pages concurrently + compact cited digest. */
    suspend fun researchFast(query: String, maxCharsPerPage: Int = 1_800): String {
        val hits = search(query, limit = 5)
        if (hits.isEmpty()) return "No free search results found for '$query'."
        val top = hits.take(3)
        val bodies = coroutineScope {
            top.map { hit ->
                async(Dispatchers.IO) {
                    hit to runCatching { fetchMarkdown(hit.url, maxCharsPerPage) }.getOrDefault("")
                }
            }.map { it.await() }
        }
        val sb = StringBuilder(4096)
        sb.append("Free web research for: ").append(query).append('\n')
        for ((hit, content) in bodies) {
            sb.append("\n## ").append(hit.title).append(" (").append(hit.source).append(")\n")
            sb.append(hit.url).append('\n')
            if (content.isNotBlank()) {
                sb.append(content.take(maxCharsPerPage)).append('\n')
            } else if (hit.snippet.isNotBlank()) {
                sb.append(hit.snippet).append('\n')
            }
        }
        return sb.toString().trim()
    }

    private fun httpGet(urlString: String): String {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Accept", "text/html,application/json,text/plain;q=0.9,*/*;q=0.8")
        }
        return try {
            val code = conn.responseCode
            if (code in 200..299) {
                conn.inputStream.bufferedReader(Charsets.UTF_8).use { r ->
                    val buf = CharArray(8192)
                    val sb = StringBuilder(8192)
                    var n: Int
                    while (r.read(buf).also { n = it } > 0 && sb.length < 256_000) {
                        sb.append(buf, 0, n)
                    }
                    sb.toString()
                }
            } else ""
        } finally {
            conn.disconnect()
        }
    }

    fun cacheStats(): String = synchronized(lock) {
        "search_cache=${searchCache.size} page_cache=${pageCache.size}"
    }

    fun clearCache() = synchronized(lock) {
        searchCache.clear()
        pageCache.clear()
    }
}

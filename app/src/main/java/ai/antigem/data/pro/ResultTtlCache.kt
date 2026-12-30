package ai.antigem.data.pro

import java.security.MessageDigest
import java.util.LinkedHashMap

/**
 * Bounded, content-addressed TTL cache for read-only agent results (`web_search`,
 * `blood_fetch`, file outlines) so agents stop re-fetching identical docs over weak mobile data.
 *
 * Thread-safe via synchronized LRU map. Rejects empty keys, non-positive TTLs, and oversized values.
 */
class ResultTtlCache(
    private val maxEntries: Int = 64,
    private val defaultTtlMs: Long = 5 * 60_000L,
    private val maxValueChars: Int = 64_000,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private data class Entry(val value: String, val expiresAtMs: Long)

    private val lock = Any()
    private val map = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean =
            size > maxEntries.coerceAtLeast(1)
    }

    private var hits = 0L
    private var misses = 0L

    /** Stable SHA-256 hex key combining namespace + normalized query/URL. */
    fun keyFor(namespace: String, input: String): String {
        val raw = "${namespace.trim().lowercase()}\u0000${input.trim()}"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return buildString(digest.size * 2) {
            for (b in digest) append(String.format("%02x", b))
        }
    }

    fun get(namespace: String, input: String): String? {
        if (input.isBlank()) return null
        val k = keyFor(namespace, input)
        val now = clockMs()
        synchronized(lock) {
            val e = map[k]
            if (e == null || now >= e.expiresAtMs) {
                if (e != null) map.remove(k)
                misses++
                return null
            }
            hits++
            return e.value
        }
    }

    fun put(namespace: String, input: String, value: String, ttlMs: Long = defaultTtlMs): Boolean {
        if (input.isBlank() || value.isEmpty() || value.length > maxValueChars) return false
        val safeTtl = ttlMs.coerceAtLeast(0L)
        if (safeTtl == 0L) return false
        val k = keyFor(namespace, input)
        val expiresAt = safeAdd(clockMs(), safeTtl)
        synchronized(lock) {
            map[k] = Entry(value, expiresAt)
        }
        return true
    }

    fun clear() = synchronized(lock) {
        map.clear()
        hits = 0L
        misses = 0L
    }

    fun size(): Int = synchronized(lock) { map.size }
    fun hitCount(): Long = synchronized(lock) { hits }
    fun missCount(): Long = synchronized(lock) { misses }

    fun statsLine(): String = synchronized(lock) {
        val total = hits + misses
        val pct = if (total == 0L) 0 else ((hits * 100L) / total).toInt()
        "Cache: ${map.size}/$maxEntries entries · $pct% hit ($hits/$total)"
    }

    private fun safeAdd(a: Long, b: Long): Long =
        if (b > 0L && a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b

    companion object {
        /** Shared process-wide cache for read-only web search & doc fetches. */
        val shared = ResultTtlCache(maxEntries = 96, defaultTtlMs = 5 * 60_000L)
    }
}

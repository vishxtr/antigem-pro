package ai.antigem.data.pro

import java.util.Locale
import kotlin.math.sqrt

/**
 * Local-first hybrid semantic memory index over chats, notes, `TemporalMemoryGraph`, and `fix-memory`.
 *
 * Uses zero-dependency hashed word + character trigram cosine similarity right out of the box
 * (sub-millisecond, zero cloud API keys, zero `org.json` stubs) and accepts optional external
 * dense vectors (e.g., when `EmbeddingGemma 2` is downloaded under `~/.agents/models/`).
 */
object SemanticMemoryIndex {

    private const val DIMS = 128

    data class Doc(
        val id: String,
        val source: String,
        val text: String,
        val vec: FloatArray
    )

    data class Hit(
        val id: String,
        val source: String,
        val text: String,
        val score: Float
    )

    private const val MAX_DOCS = 500
    private val lock = Any()
    private val docs = LinkedHashMap<String, Doc>()
    private var file: java.io.File? = null

    fun init(homeDir: java.io.File) = synchronized(lock) {
        val dir = java.io.File(homeDir, ".agents/memory").apply { mkdirs() }
        file = java.io.File(dir, "semantic-index.tsv")
        loadLocked()
    }

    fun embedLocal(text: String): FloatArray {
        val v = FloatArray(DIMS)
        val clean = text.lowercase(Locale.US).trim()
        if (clean.isEmpty()) return v
        val words = clean.split(Regex("""[^\p{L}\p{N}_]+""")).filter { it.length >= 2 }
        for (w in words) {
            addFeature(v, "w:$w", 2.0f)
            if (w.length >= 3) {
                for (i in 0..w.length - 3) {
                    addFeature(v, "g:${w.substring(i, i + 3)}", 1.0f)
                }
            }
        }
        var normSq = 0f
        for (x in v) normSq += x * x
        if (normSq > 0f) {
            val inv = 1f / sqrt(normSq)
            for (i in v.indices) v[i] *= inv
        }
        return v
    }

    private fun addFeature(vec: FloatArray, key: String, weight: Float) {
        val h = key.hashCode()
        val idx = (h and 0x7FFFFFFF) % DIMS
        val sign = if ((h and 1) == 0) 1f else -1f
        vec[idx] += sign * weight
    }

    fun upsert(id: String, source: String, text: String, customVector: FloatArray? = null) = synchronized(lock) {
        val cleanId = clean(id, 120)
        val cleanSource = clean(source, 40)
        val cleanText = clean(text, 1_200)
        val vec = customVector ?: embedLocal(cleanText)
        docs[cleanId] = Doc(id = cleanId, source = cleanSource, text = cleanText, vec = vec)
        while (docs.size > MAX_DOCS) {
            val first = docs.keys.firstOrNull() ?: break
            docs.remove(first)
        }
        persistLocked()
    }

    fun search(query: String, limit: Int = 5, minScore: Float = 0.05f): List<Hit> = synchronized(lock) {
        if (query.isBlank() || docs.isEmpty()) return emptyList()
        val qVec = embedLocal(query)
        return docs.values
            .map { d -> Hit(d.id, d.source, d.text, cosine(qVec, d.vec)) }
            .filter { it.score >= minScore }
            .sortedByDescending { it.score }
            .take(limit.coerceIn(1, 50))
    }

    fun size(): Int = synchronized(lock) { docs.size }

    fun clearForTests() = synchronized(lock) {
        docs.clear()
        file = null
    }

    private fun clean(s: String, max: Int): String =
        s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim().take(max)

    private fun persistLocked() {
        val f = file ?: return
        try {
            f.parentFile?.mkdirs()
            val body = docs.values.joinToString("\n") { "${it.id}\t${it.source}\t${it.text}" }
            f.writeText(if (body.isEmpty()) "" else "$body\n", Charsets.UTF_8)
        } catch (_: Throwable) {
            // Best-effort local persistence
        }
    }

    private fun loadLocked() {
        docs.clear()
        val f = file ?: return
        if (!f.isFile) return
        try {
            f.readLines(Charsets.UTF_8).takeLast(MAX_DOCS).forEach { line ->
                val p = line.split('\t', limit = 3)
                if (p.size == 3 && p[0].isNotBlank() && p[2].isNotBlank()) {
                    docs[p[0]] = Doc(id = p[0], source = p[1], text = p[2], vec = embedLocal(p[2]))
                }
            }
        } catch (_: Throwable) {
            // Best-effort restore
        }
    }

    fun cosine(a: FloatArray, b: FloatArray): Float {
        val n = minOf(a.size, b.size)
        if (n == 0) return 0f
        var dot = 0f
        var na = 0f
        var nb = 0f
        for (i in 0 until n) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        val denom = sqrt(na * nb)
        return if (denom > 0f) (dot / denom).coerceIn(-1f, 1f) else 0f
    }
}

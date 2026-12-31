package ai.antigem.data.pro

import java.io.File
import java.util.Locale
import java.util.UUID

/**
 * Graphiti-inspired local bi-temporal knowledge graph + `fix-memory-mcp` bug-fix recall store.
 *
 * Persisted as pure-Kotlin TSV under `~/.agents/memory/temporal-graph.tsv` and
 * `~/.agents/memory/fix-memory.tsv` (zero `org.json` dependency — identical behavior on
 * Android and JVM unit tests). Updating an `(entity, relation)` fact automatically marks
 * the previous record as superseded while preserving the full historical timeline.
 */
object TemporalMemoryGraph {

    data class FactEdge(
        val id: String,
        val entity: String,
        val relation: String,
        val value: String,
        val validFromMs: Long,
        val supersededAtMs: Long? = null,
        val source: String = "agent",
        val confidence: Float = 1.0f
    ) {
        val isActive: Boolean get() = supersededAtMs == null
    }

    data class FixEntry(
        val id: String,
        val symptom: String,
        val rootCause: String,
        val fix: String,
        val tags: String,
        val createdAtMs: Long
    )

    private const val MAX_EDGES = 600
    private const val MAX_FIXES = 300
    private val lock = Any()
    private val edges = ArrayList<FactEdge>()
    private val fixes = ArrayList<FixEntry>()
    private var graphFile: File? = null
    private var fixFile: File? = null

    fun init(homeDir: File) = synchronized(lock) {
        val dir = File(homeDir, ".agents/memory").apply { mkdirs() }
        graphFile = File(dir, "temporal-graph.tsv")
        fixFile = File(dir, "fix-memory.tsv")
        loadLocked()
    }

    fun assertFact(
        entity: String,
        relation: String,
        value: String,
        source: String = "agent",
        confidence: Float = 1.0f,
        nowMs: Long = System.currentTimeMillis()
    ): FactEdge = synchronized(lock) {
        val ent = clean(entity, 80)
        val rel = clean(relation, 60).lowercase(Locale.US)
        val valClean = clean(value, 500)
        require(ent.isNotEmpty() && rel.isNotEmpty() && valClean.isNotEmpty()) {
            "entity, relation, and value must be non-empty"
        }
        // Supersede any existing active edge for (entity, relation) with a different value
        for (i in edges.indices) {
            val e = edges[i]
            if (e.isActive && e.entity.equals(ent, ignoreCase = true) && e.relation == rel) {
                if (e.value == valClean) return@synchronized e
                edges[i] = e.copy(supersededAtMs = nowMs)
            }
        }
        val edge = FactEdge(
            id = "e_" + UUID.randomUUID().toString().replace("-", "").take(10),
            entity = ent,
            relation = rel,
            value = valClean,
            validFromMs = nowMs,
            supersededAtMs = null,
            source = clean(source, 40).ifEmpty { "agent" },
            confidence = if (confidence.isFinite()) confidence.coerceIn(0f, 1f) else 1f
        )
        edges.add(edge)
        if (edges.size > MAX_EDGES) {
            val drop = edges.size - MAX_EDGES
            // Prefer evicting superseded edges first
            var removed = 0
            val it = edges.iterator()
            while (it.hasNext() && removed < drop) {
                if (!it.next().isActive) {
                    it.remove()
                    removed++
                }
            }
            while (edges.size > MAX_EDGES) edges.removeAt(0)
        }
        persistGraphLocked()
        edge
    }

    fun activeFacts(entity: String? = null, relation: String? = null): List<FactEdge> = synchronized(lock) {
        val entQ = entity?.trim()?.lowercase(Locale.US).orEmpty()
        val relQ = relation?.trim()?.lowercase(Locale.US).orEmpty()
        edges.filter { e ->
            e.isActive &&
                (entQ.isEmpty() || e.entity.lowercase(Locale.US) == entQ) &&
                (relQ.isEmpty() || e.relation == relQ)
        }.sortedByDescending { it.validFromMs }
    }

    fun history(entity: String, relation: String? = null): List<FactEdge> = synchronized(lock) {
        val entQ = entity.trim().lowercase(Locale.US)
        val relQ = relation?.trim()?.lowercase(Locale.US).orEmpty()
        edges.filter { e ->
            e.entity.lowercase(Locale.US) == entQ && (relQ.isEmpty() || e.relation == relQ)
        }.sortedByDescending { it.validFromMs }
    }

    fun recordFix(
        symptom: String,
        rootCause: String,
        fix: String,
        tags: String = "",
        nowMs: Long = System.currentTimeMillis()
    ): FixEntry = synchronized(lock) {
        val entry = FixEntry(
            id = "fx_" + UUID.randomUUID().toString().replace("-", "").take(10),
            symptom = clean(symptom, 300),
            rootCause = clean(rootCause, 300),
            fix = clean(fix, 500),
            tags = clean(tags, 120).lowercase(Locale.US),
            createdAtMs = nowMs
        )
        require(entry.symptom.isNotEmpty() && entry.fix.isNotEmpty()) {
            "symptom and fix must be non-empty"
        }
        fixes.add(entry)
        while (fixes.size > MAX_FIXES) fixes.removeAt(0)
        persistFixesLocked()
        entry
    }

    fun findFixes(query: String, limit: Int = 5): List<FixEntry> = synchronized(lock) {
        val tokens = query.trim().lowercase(Locale.US).split(Regex("""\s+""")).filter { it.length >= 2 }
        if (tokens.isEmpty()) return@synchronized fixes.sortedByDescending { it.createdAtMs }.take(limit)
        fixes.mapNotNull { f ->
            val hay = "${f.symptom} ${f.rootCause} ${f.fix} ${f.tags}".lowercase(Locale.US)
            val hits = tokens.count { hay.contains(it) }
            if (hits > 0) f to hits else null
        }
            .sortedWith(compareByDescending<Pair<FixEntry, Int>> { it.second }.thenByDescending { it.first.createdAtMs })
            .take(limit)
            .map { it.first }
    }

    fun clearForTests() = synchronized(lock) {
        edges.clear()
        fixes.clear()
        graphFile = null
        fixFile = null
    }

    private fun clean(s: String, max: Int): String =
        s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim().take(max)

    private fun loadLocked() {
        edges.clear()
        fixes.clear()
        graphFile?.takeIf { it.isFile }?.let { f ->
            runCatching {
                f.forEachLine(Charsets.UTF_8) { line ->
                    val p = line.split('\t')
                    if (p.size >= 8) {
                        val validFrom = p[4].toLongOrNull() ?: return@forEachLine
                        val sup = p[5].takeIf { it.isNotEmpty() }?.toLongOrNull()
                        val conf = p[7].toFloatOrNull() ?: 1f
                        edges.add(FactEdge(p[0], p[1], p[2], p[3], validFrom, sup, p[6], conf))
                    }
                }
            }
        }
        fixFile?.takeIf { it.isFile }?.let { f ->
            runCatching {
                f.forEachLine(Charsets.UTF_8) { line ->
                    val p = line.split('\t')
                    if (p.size >= 6) {
                        val ts = p[5].toLongOrNull() ?: return@forEachLine
                        fixes.add(FixEntry(p[0], p[1], p[2], p[3], p[4], ts))
                    }
                }
            }
        }
    }

    private fun persistGraphLocked() {
        val f = graphFile ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val text = buildString(edges.size * 80) {
                for (e in edges) {
                    append(e.id).append('\t')
                        .append(clean(e.entity, 80)).append('\t')
                        .append(clean(e.relation, 60)).append('\t')
                        .append(clean(e.value, 500)).append('\t')
                        .append(e.validFromMs).append('\t')
                        .append(e.supersededAtMs?.toString().orEmpty()).append('\t')
                        .append(clean(e.source, 40)).append('\t')
                        .append(e.confidence).append('\n')
                }
            }
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(text, Charsets.UTF_8)
            tmp.renameTo(f)
        }
    }

    private fun persistFixesLocked() {
        val f = fixFile ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val text = buildString(fixes.size * 120) {
                for (fx in fixes) {
                    append(fx.id).append('\t')
                        .append(clean(fx.symptom, 300)).append('\t')
                        .append(clean(fx.rootCause, 300)).append('\t')
                        .append(clean(fx.fix, 500)).append('\t')
                        .append(clean(fx.tags, 120)).append('\t')
                        .append(fx.createdAtMs).append('\n')
                }
            }
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(text, Charsets.UTF_8)
            tmp.renameTo(f)
        }
    }
}

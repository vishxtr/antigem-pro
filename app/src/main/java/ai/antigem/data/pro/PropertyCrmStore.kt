package ai.antigem.data.pro

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.UUID

/**
 * Local-first offline Property CRM (`~/.agents/crm/properties.tsv`).
 * Uses tab-separated atomic persistence so it stays tiny, crash-safe, and 100% testable
 * on the JVM without Android `org.json` stub issues.
 */
object PropertyCrmStore {

    enum class LeadStatus {
        NEW, CONTACTED, SITE_VISIT, NEGOTIATION, CLOSED;

        fun next(): LeadStatus = values()[(ordinal + 1) % values().size]
    }

    data class Lead(
        val id: String,
        val name: String,
        val phone: String,
        val property: String,
        val budgetInr: Long,
        val status: LeadStatus = LeadStatus.NEW,
        val followUp: String = "",
        val notes: String = "",
        val updatedAt: Long = System.currentTimeMillis()
    )

    private val lock = Any()
    private val items = ArrayList<Lead>()
    private var file: File? = null

    private val _leads = MutableStateFlow<List<Lead>>(emptyList())
    val leads: StateFlow<List<Lead>> = _leads.asStateFlow()

    fun init(homeDir: File) = synchronized(lock) {
        val dir = File(homeDir, ".agents/crm").apply { mkdirs() }
        file = File(dir, "properties.tsv")
        loadLocked()
    }

    fun add(
        name: String,
        phone: String,
        property: String,
        budgetInr: Long,
        followUp: String = "",
        notes: String = ""
    ): Lead = synchronized(lock) {
        val lead = Lead(
            id = "ld_${UUID.randomUUID().toString().replace("-", "").take(8)}",
            name = clean(name, 80).ifBlank { "Unnamed Lead" },
            phone = clean(phone, 24),
            property = clean(property, 120),
            budgetInr = budgetInr.coerceAtLeast(0L),
            status = LeadStatus.NEW,
            followUp = clean(followUp, 32),
            notes = clean(notes, 300),
            updatedAt = System.currentTimeMillis()
        )
        items.add(0, lead)
        persistLocked()
        lead
    }

    fun cycleStatus(id: String): Lead? = synchronized(lock) {
        val idx = items.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val updated = items[idx].copy(status = items[idx].status.next(), updatedAt = System.currentTimeMillis())
        items[idx] = updated
        persistLocked()
        updated
    }

    fun delete(id: String): Boolean = synchronized(lock) {
        val removed = items.removeAll { it.id == id }
        if (removed) persistLocked()
        removed
    }

    fun search(query: String): List<Lead> = synchronized(lock) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return items.toList()
        items.filter {
            it.name.lowercase().contains(q) ||
                it.property.lowercase().contains(q) ||
                it.phone.contains(q) ||
                it.status.name.lowercase().contains(q) ||
                it.notes.lowercase().contains(q)
        }
    }

    fun formatInr(amount: Long): String {
        val safe = amount.coerceAtLeast(0L)
        return when {
            safe >= 10_000_000L -> String.format("₹%.2f Cr", safe / 10_000_000.0)
            safe >= 100_000L -> String.format("₹%.2f L", safe / 100_000.0)
            safe >= 1_000L -> String.format("₹%.1f K", safe / 1_000.0)
            else -> "₹$safe"
        }
    }

    fun summaryLine(): String = synchronized(lock) {
        if (items.isEmpty()) return "CRM: 0 leads"
        val open = items.count { it.status != LeadStatus.CLOSED }
        val pipeline = items.filter { it.status != LeadStatus.CLOSED }.sumOf { it.budgetInr }
        "CRM: ${items.size} lead(s), $open open (${formatInr(pipeline)})"
    }

    private fun clean(s: String, max: Int): String =
        s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim().take(max)

    private fun loadLocked() {
        items.clear()
        val f = file ?: return
        if (f.isFile) {
            runCatching {
                f.readLines().forEach { line ->
                    if (line.isBlank()) return@forEach
                    val p = line.split('\t')
                    if (p.size < 9) return@forEach
                    val status = runCatching { LeadStatus.valueOf(p[5]) }.getOrDefault(LeadStatus.NEW)
                    items.add(
                        Lead(
                            id = p[0],
                            name = p[1],
                            phone = p[2],
                            property = p[3],
                            budgetInr = p[4].toLongOrNull() ?: 0L,
                            status = status,
                            followUp = p[6],
                            notes = p[7],
                            updatedAt = p[8].toLongOrNull() ?: 0L
                        )
                    )
                }
            }
        }
        _leads.value = items.toList()
    }

    private fun persistLocked() {
        _leads.value = items.toList()
        val f = file ?: return
        runCatching {
            val content = buildString {
                for (l in items) {
                    append(l.id).append('\t')
                        .append(clean(l.name, 80)).append('\t')
                        .append(clean(l.phone, 24)).append('\t')
                        .append(clean(l.property, 120)).append('\t')
                        .append(l.budgetInr).append('\t')
                        .append(l.status.name).append('\t')
                        .append(clean(l.followUp, 32)).append('\t')
                        .append(clean(l.notes, 300)).append('\t')
                        .append(l.updatedAt).append('\n')
                }
            }
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(content)
            if (!tmp.renameTo(f)) { f.writeText(content); tmp.delete() }
        }
    }

    fun clearForTests() = synchronized(lock) {
        items.clear()
        file = null
        _leads.value = emptyList()
    }
}

package ai.antigem.data.guard

import java.io.File

/**
 * Append-only audit log (`guard_audit_log.tsv`) recording every `Deny`, `RequireApproval`,
 * and `EscalateStall` verdict emitted by `antipro-guard` for inspection inside the Control Hub.
 */
object GuardAuditLog {

    data class AuditRecord(
        val tsMs: Long,
        val requestId: String,
        val sessionId: String,
        val profile: String,
        val verdictKind: String,
        val riskLevel: String,
        val summary: String
    )

    private const val MAX_MEMORY = 200
    private val lock = Any()
    private val records = ArrayList<AuditRecord>(64)
    private var file: File? = null

    fun init(homeDir: File) = synchronized(lock) {
        val dir = File(homeDir, ".agents/guard").apply { mkdirs() }
        file = File(dir, "guard_audit_log.tsv")
        loadLocked()
    }

    fun record(inv: ToolInvocation, verdict: Verdict) {
        val (kind, risk, summary) = when (verdict) {
            Verdict.Allow -> return
            is Verdict.Deny -> Triple("deny", RiskLevel.CRITICAL.label, "${verdict.code}: ${verdict.reason}")
            is Verdict.RequireApproval -> Triple("approval", verdict.riskLevel.label, verdict.summary)
            is Verdict.EscalateStall -> Triple("stall", RiskLevel.HIGH.label, "${verdict.pattern.id}: ${verdict.suggestion}")
        }
        val entry = AuditRecord(
            tsMs = System.currentTimeMillis(),
            requestId = inv.requestId.take(40),
            sessionId = inv.sessionId.take(40),
            profile = inv.profileId.id,
            verdictKind = kind,
            riskLevel = risk,
            summary = summary.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').take(240)
        )
        synchronized(lock) {
            records.add(entry)
            while (records.size > MAX_MEMORY) records.removeAt(0)
            file?.let { f ->
                try {
                    f.parentFile?.mkdirs()
                    f.appendText("${entry.tsMs}\t${entry.requestId}\t${entry.sessionId}\t${entry.profile}\t${entry.verdictKind}\t${entry.riskLevel}\t${entry.summary}\n")
                } catch (_: Throwable) {
                    // Best-effort audit persistence
                }
            }
        }
    }

    fun recent(limit: Int = 30): List<AuditRecord> = synchronized(lock) {
        records.takeLast(limit.coerceIn(1, MAX_MEMORY)).reversed()
    }

    fun clearForTests() = synchronized(lock) {
        records.clear()
        file = null
    }

    private fun loadLocked() {
        records.clear()
        val f = file ?: return
        if (!f.isFile) return
        try {
            f.readLines().takeLast(MAX_MEMORY).forEach { line ->
                val p = line.split('\t', limit = 7)
                if (p.size == 7) {
                    records.add(
                        AuditRecord(
                            tsMs = p[0].toLongOrNull() ?: 0L,
                            requestId = p[1],
                            sessionId = p[2],
                            profile = p[3],
                            verdictKind = p[4],
                            riskLevel = p[5],
                            summary = p[6]
                        )
                    )
                }
            }
        } catch (_: Throwable) {
            // Best-effort audit load
        }
    }
}

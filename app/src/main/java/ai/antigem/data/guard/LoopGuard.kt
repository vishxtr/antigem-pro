package ai.antigem.data.guard

import java.io.File

/**
 * Module 3: Persistent infinite-loop & stall detector (`LoopGuard`).
 *
 * Tracks a sliding window of the last 20 action/outcome fingerprints per `sessionId`
 * (persisted as TSV so Android OOM kills do not reset stall history mid-session).
 * Detects:
 * - [StallPattern.REPEAT_COMMAND]: same normalized `(command, cwd, errorHash)` fails 3× in last 6 calls.
 * - [StallPattern.EDIT_THRASH]: 4+ completed `FileWrite -> Verify(Fail)` cycles on the same file with unchanged error hash.
 * - [StallPattern.OSCILLATION]: `A -> B -> A -> B` content hash cycle on the last 4 writes to a file.
 * Supports a per-session [graceBudget] (`allowThreeMore`).
 */
object LoopGuard {

    const val WINDOW_SIZE = 20
    const val DEFAULT_GRACE_BUDGET = 3

    private data class EventEntry(
        val kind: String,
        val target: String,
        val hash: String,
        val success: Boolean,
        val isVerifier: Boolean,
        val tsMs: Long
    )

    private val lock = Any()
    private val windows = HashMap<String, ArrayDeque<EventEntry>>()
    private val graceBudgets = HashMap<String, Int>()
    private val pendingWriteFile = HashMap<String, String>()
    private val editThrashCounts = HashMap<String, MutableMap<String, Pair<String, Int>>>()
    private var file: File? = null

    fun init(homeDir: File) = synchronized(lock) {
        val dir = File(homeDir, ".agents/guard").apply { mkdirs() }
        file = File(dir, "loop-guard.tsv")
        loadLocked()
    }

    /** Records a completed tool invocation + outcome and returns [Verdict.EscalateStall] if a loop is detected. */
    fun observe(inv: ToolInvocation, outcome: ToolOutcome): Verdict? = synchronized(lock) {
        val session = inv.sessionId.ifBlank { "default" }
        val budget = graceBudgets[session] ?: 0
        if (budget > 0) {
            graceBudgets[session] = budget - 1
            recordEntryLocked(session, toEntry(inv, outcome))
            return null
        }

        val entry = toEntry(inv, outcome)
        val dq = windows.getOrPut(session) { ArrayDeque(WINDOW_SIZE) }
        dq.addLast(entry)
        while (dq.size > WINDOW_SIZE) dq.removeFirst()
        persistEntryLocked(session, entry)

        // Track completed FileWrite -> Verify(Fail) cycles for EditThrash
        when (val t = inv.tool) {
            is ToolKind.FileWrite -> {
                pendingWriteFile[session] = t.path
                val fileWrites = dq.filter { it.kind == "write" && it.target == t.path }.map { it.hash }
                if (fileWrites.size >= 4) {
                    val last4 = fileWrites.takeLast(4)
                    if (last4[0] == last4[2] && last4[1] == last4[3] && last4[0] != last4[1]) {
                        return Verdict.EscalateStall(
                            StallPattern.OSCILLATION,
                            "File '${t.path}' alternated A→B→A→B. Switch model, inject a hint, or allow 3 more tries."
                        )
                    }
                }
            }
            else -> {
                if (outcome.isVerifier) {
                    val lastFile = pendingWriteFile.remove(session)
                    if (lastFile != null) {
                        val map = editThrashCounts.getOrPut(session) { HashMap() }
                        if (outcome.success) {
                            map.remove(lastFile)
                        } else {
                            val errHash = outcome.errorHash.orEmpty().ifBlank { "unknown" }
                            val prev = map[lastFile]
                            val nextCount = if (prev != null && prev.first == errHash) prev.second + 1 else 1
                            map[lastFile] = errHash to nextCount
                            if (nextCount >= 4) {
                                return Verdict.EscalateStall(
                                    StallPattern.EDIT_THRASH,
                                    "4+ failed edit→verify cycles on '$lastFile' with unchanged error ($errHash). Switch model or inject hint."
                                )
                            }
                        }
                    }
                }
            }
        }

        // RepeatCommand: same normalized (target, hash) fails 3+ times in last 6 calls
        if (!outcome.success && (entry.kind == "shell" || entry.kind == "exec" || entry.kind == "git")) {
            val errHash = outcome.errorHash.orEmpty().ifBlank { "fail" }
            val recent6 = dq.toList().takeLast(6)
            val repeats = recent6.count { !it.success && it.target == entry.target && it.hash == errHash }
            if (repeats >= 3) {
                return Verdict.EscalateStall(
                    StallPattern.REPEAT_COMMAND,
                    "Repeated failing command (${repeats}× in last 6): ${entry.target.take(80)}"
                )
            }
        }
        null
    }

    /** Grants 3 more tool attempts before LoopGuard re-evaluates the session. */
    fun allowThreeMore(sessionId: String) = synchronized(lock) {
        graceBudgets[sessionId.ifBlank { "default" }] = DEFAULT_GRACE_BUDGET
    }

    fun graceRemaining(sessionId: String): Int = synchronized(lock) {
        graceBudgets[sessionId.ifBlank { "default" }] ?: 0
    }

    fun clearSession(sessionId: String) = synchronized(lock) {
        val key = sessionId.ifBlank { "default" }
        windows.remove(key)
        graceBudgets.remove(key)
        pendingWriteFile.remove(key)
        editThrashCounts.remove(key)
    }

    fun clearForTests() = synchronized(lock) {
        windows.clear()
        graceBudgets.clear()
        pendingWriteFile.clear()
        editThrashCounts.clear()
        file = null
    }

    private fun toEntry(inv: ToolInvocation, outcome: ToolOutcome): EventEntry {
        val now = System.currentTimeMillis()
        return when (val t = inv.tool) {
            is ToolKind.ShellExec -> EventEntry("shell", "${t.command.trim()}|${t.cwd.trim()}", outcome.errorHash.orEmpty().ifBlank { "fail" }, outcome.success, outcome.isVerifier, now)
            is ToolKind.DirectExec -> EventEntry("exec", "${t.bin} ${t.args.joinToString(" ")}|${t.cwd}", outcome.errorHash.orEmpty().ifBlank { "fail" }, outcome.success, outcome.isVerifier, now)
            is ToolKind.GitOp -> EventEntry("git", "git ${t.subcommand} ${t.args.joinToString(" ")}", outcome.errorHash.orEmpty().ifBlank { "fail" }, outcome.success, outcome.isVerifier, now)
            is ToolKind.FileWrite -> EventEntry("write", t.path, t.contentHash, outcome.success, outcome.isVerifier, now)
            is ToolKind.FileRead -> EventEntry("read", t.path, "", outcome.success, outcome.isVerifier, now)
            is ToolKind.McpCall -> EventEntry("mcp", "${t.server}.${t.method}", outcome.errorHash.orEmpty(), outcome.success, outcome.isVerifier, now)
            is ToolKind.AndroidAuto -> EventEntry("android", t.action, outcome.errorHash.orEmpty(), outcome.success, outcome.isVerifier, now)
        }
    }

    private fun recordEntryLocked(session: String, entry: EventEntry) {
        val dq = windows.getOrPut(session) { ArrayDeque(WINDOW_SIZE) }
        dq.addLast(entry)
        while (dq.size > WINDOW_SIZE) dq.removeFirst()
        persistEntryLocked(session, entry)
    }

    private fun clean(s: String): String = s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').take(240)

    private fun persistEntryLocked(session: String, e: EventEntry) {
        val f = file ?: return
        try {
            f.parentFile?.mkdirs()
            f.appendText("${clean(session)}\t${e.kind}\t${clean(e.target)}\t${clean(e.hash)}\t${e.success}\t${e.isVerifier}\t${e.tsMs}\n")
        } catch (_: Throwable) {
            // Best-effort loop history persistence
        }
    }

    private fun loadLocked() {
        windows.clear()
        val f = file ?: return
        if (!f.isFile) return
        try {
            f.readLines().takeLast(200).forEach { line ->
                val p = line.split('\t')
                if (p.size >= 7) {
                    val session = p[0]
                    val dq = windows.getOrPut(session) { ArrayDeque(WINDOW_SIZE) }
                    dq.addLast(
                        EventEntry(
                            kind = p[1],
                            target = p[2],
                            hash = p[3],
                            success = p[4].toBooleanStrictOrNull() ?: true,
                            isVerifier = p[5].toBooleanStrictOrNull() ?: false,
                            tsMs = p[6].toLongOrNull() ?: 0L
                        )
                    )
                    while (dq.size > WINDOW_SIZE) dq.removeFirst()
                }
            }
        } catch (_: Throwable) {
            // Best-effort loop history load
        }
    }
}

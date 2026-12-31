package ai.antigem.data.pro

import java.util.ArrayDeque

/**
 * Self-healing agent loop detector & watchdog (applies to ALL agents calling JarvisMcp).
 * Catches when an agent repeats the same failing tool call 3+ times or spins identically 4+ times,
 * returning a concise recovery hint instead of wasting tokens and time.
 */
object AgentLoopGuard {

    data class CallEvent(
        val tool: String,
        val argsHash: Int,
        val failed: Boolean,
        val timestampMs: Long
    )

    data class Status(
        val trackedCalls: Int,
        val recentFailures: Int,
        val loopAlert: String?
    )

    private const val MAX_HISTORY = 24
    private val lock = Any()
    private val history = ArrayDeque<CallEvent>(MAX_HISTORY)

    fun record(tool: String, argsSignature: String, failed: Boolean, nowMs: Long = System.currentTimeMillis()): String? {
        val hash = argsSignature.hashCode()
        synchronized(lock) {
            history.addFirst(CallEvent(tool, hash, failed, nowMs))
            while (history.size > MAX_HISTORY) history.removeLast()

            var sameFailStreak = 0
            var sameCallStreak = 0
            for (ev in history) {
                if (ev.tool == tool && ev.argsHash == hash) {
                    sameCallStreak++
                    if (ev.failed) sameFailStreak++ else break
                } else {
                    break
                }
            }
            return when {
                sameFailStreak >= 3 ->
                    "LoopGuard: '$tool' failed ${sameFailStreak}x in a row with the same inputs. Stop retrying and switch strategy, fallback tool, or ask the user."
                sameCallStreak >= 4 ->
                    "LoopGuard: '$tool' repeated ${sameCallStreak}x identically. Move to the next step."
                else -> null
            }
        }
    }

    fun status(): Status = synchronized(lock) {
        val fails = history.count { it.failed }
        val latest = history.firstOrNull()
        val alert = if (latest != null && latest.failed) {
            val streak = history.takeWhile { it.tool == latest.tool && it.argsHash == latest.argsHash && it.failed }.size
            if (streak >= 3) "'${latest.tool}' failing streak=$streak" else null
        } else null
        Status(history.size, fails, alert)
    }

    fun reset() = synchronized(lock) {
        history.clear()
    }
}

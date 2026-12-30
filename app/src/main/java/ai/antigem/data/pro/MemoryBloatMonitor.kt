package ai.antigem.data.pro

/**
 * Monitors context bloat across `SharedMemoryStore` rules & memory items and builds a compact
 * compaction-recovery packet preserving pinned decisions & key facts after context compaction.
 */
object MemoryBloatMonitor {

    const val WARN_TOKENS = 1_500
    const val BLOAT_TOKENS = 3_000

    enum class Level { OK, GROWING, BLOATED }

    data class Report(
        val rulesChars: Int,
        val memoryItems: Int,
        val memoryChars: Int,
        val pinnedCount: Int,
        val estimatedTokens: Int,
        val level: Level
    ) {
        val compactSummary: String
            get() = "Memory: ~$estimatedTokens tok (${level.name}) · $memoryItems items ($pinnedCount pinned)"
    }

    fun estimateTokens(charCount: Int): Int = (charCount.coerceAtLeast(0) + 3) / 4

    fun inspect(
        rulesText: String,
        items: List<SharedMemoryStore.MemoryItem>
    ): Report {
        val rChars = rulesText.length
        val mChars = items.sumOf { it.key.length + it.content.length + 12 }
        val pinned = items.count { it.pinned }
        val tokens = estimateTokens(rChars + mChars)
        val level = when {
            tokens >= BLOAT_TOKENS -> Level.BLOATED
            tokens >= WARN_TOKENS -> Level.GROWING
            else -> Level.OK
        }
        return Report(
            rulesChars = rChars,
            memoryItems = items.size,
            memoryChars = mChars,
            pinnedCount = pinned,
            estimatedTokens = tokens,
            level = level
        )
    }

    /**
     * Generates a compact recovery summary (prioritizing pinned items and trimmed rules)
     * so agents restore key decisions immediately after context compaction.
     */
    fun buildRecoveryPacket(
        rulesText: String,
        items: List<SharedMemoryStore.MemoryItem>,
        maxChars: Int = 2_400
    ): String {
        val cap = maxChars.coerceIn(200, 12_000)
        return buildString {
            appendLine("=== AntiGem Pro Compaction Recovery ===")
            val cleanRules = rulesText.trim()
            if (cleanRules.isNotEmpty()) {
                appendLine("Rules:")
                appendLine(cleanRules.take(cap / 3))
            }
            val prioritized = items.sortedWith(
                compareByDescending<SharedMemoryStore.MemoryItem> { it.pinned }
                    .thenByDescending { it.updatedAt }
            )
            if (prioritized.isNotEmpty()) {
                appendLine("Key Decisions:")
                for (m in prioritized) {
                    val line = "- ${if (m.pinned) "[PIN] " else ""}${m.key}: ${m.content.replace('\n', ' ').take(180)}"
                    if (length + line.length + 1 > cap) break
                    appendLine(line)
                }
            }
        }.trim()
    }
}

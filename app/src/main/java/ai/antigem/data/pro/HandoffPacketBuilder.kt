package ai.antigem.data.pro

import ai.antigem.domain.model.AgentKind

/**
 * Builds ultra-compact, token-frugal agent-to-agent handoff packets using
 * TOON schema-once tables + Rust-trimmed transcripts + short pointer refs (`mem:`, `diff:`, `ipc:`).
 * Eliminates verbose prose chatter when switching coding agents mid-session
 * while keeping the original goal, git diff stat, shared memory, and active Swarm state intact.
 */
object HandoffPacketBuilder {

    data class HandoffInput(
        val sourceAgent: AgentKind,
        val targetAgent: AgentKind,
        val sourceChatId: String,
        val reason: String,
        val originalGoal: String = "",
        val sharedMemory: String = "",
        val gitSnapshot: String = "",
        val transcript: String = "",
        val swarmToon: String = "",
        val maxTranscriptChars: Int = 4_500
    )

    data class HandoffPacket(
        val text: String,
        val rawEstimateChars: Int,
        val compactChars: Int,
        val savedPercent: Int
    )

    fun build(input: HandoffInput): HandoffPacket {
        val trimmedTranscript = if (input.transcript.isNotBlank()) {
            ToolOutputTrimmer.trim(input.transcript, input.maxTranscriptChars)
        } else ""

        val headerRows = listOf(
            listOf(
                input.sourceAgent.name.lowercase(),
                input.targetAgent.name.lowercase(),
                input.reason.ifBlank { "switch" },
                ToonCodec.refIpc(0L).replace("#0", input.sourceChatId.take(12))
            )
        )
        val metaToon = ToonCodec.encodeTable(
            name = "handoff",
            headers = listOf("from", "to", "reason", "src"),
            rows = headerRows
        )

        val rawCompact = buildString {
            appendLine(metaToon)
            appendLine("RULE: resume without redoing finished work; inspect files first.")
            appendLine("TOOLS: ${CompactToolDispatcher.COMPACT_SCHEMA}; blood_fetch(public docs); web_search(zero-key IPC fallback)")
            appendLine(DeferredMcpCatalog.compactIndex())
            if (input.originalGoal.isNotBlank()) {
                appendLine("GOAL: ${input.originalGoal.trim().take(1_600)}")
            }
            val memBlock = input.sharedMemory.trim().ifBlank {
                SharedMemoryStore.buildRelevantContextSnippet(
                    query = input.originalGoal,
                    maxChars = 1_200,
                    topK = 5
                ).ifBlank {
                    val itemsNow = SharedMemoryStore.items.value
                    val rulesNow = SharedMemoryStore.rules.value
                    if (itemsNow.isNotEmpty() || rulesNow.isNotBlank()) {
                        MemoryBloatMonitor.buildRecoveryPacket(rulesNow, itemsNow, maxChars = 900)
                    } else ""
                }
            }
            if (memBlock.isNotBlank()) {
                appendLine("MEM:")
                appendLine(memBlock.take(1_400))
            }
            if (input.swarmToon.isNotBlank()) {
                appendLine(input.swarmToon.trim().take(900))
            }
            if (input.gitSnapshot.isNotBlank()) {
                appendLine("GIT:")
                appendLine(ToolOutputTrimmer.compressCommandOutput("git diff", input.gitSnapshot.trim(), 1_400))
            }
            if (trimmedTranscript.isNotBlank()) {
                appendLine("CTX:")
                appendLine(trimmedTranscript)
            }
        }.trim()
        val compact = ToolOutputTrimmer.scanAndRedactOutbound(rawCompact)

        val rawEstimate = (
            input.originalGoal.length +
                input.sharedMemory.length +
                input.gitSnapshot.length +
                input.transcript.length +
                input.swarmToon.length +
                240
            )
        return HandoffPacket(
            text = compact,
            rawEstimateChars = rawEstimate,
            compactChars = compact.length,
            savedPercent = if (rawEstimate > compact.length && rawEstimate > 0) {
                (((rawEstimate - compact.length) * 100L) / rawEstimate).toInt().coerceIn(0, 99)
            } else 0
        )
    }
}

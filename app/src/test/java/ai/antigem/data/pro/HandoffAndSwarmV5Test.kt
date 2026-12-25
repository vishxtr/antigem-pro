package ai.antigem.data.pro

import ai.antigem.data.ipc.ProEventBus
import ai.antigem.domain.model.AgentKind
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class HandoffAndSwarmV5Test {

    @Before
    fun setUp() {
        ProEventBus.clearForTests()
        SwarmBoard.clearForTests()
    }

    @Test
    fun handoffPacketBuilderCompressesLongTranscriptAndKeepsGoalAndSwarm() {
        val longTranscript = buildString {
            repeat(180) { i ->
                if (i == 90) appendLine("e: Main.kt:42 Unresolved reference fooBar")
                else appendLine("chat log line $i with routine status output padding")
            }
        }
        SwarmBoard.startSwarm("V5 Test", brief = "Fix switch UX")
        SwarmBoard.upsertWorker("w1", "opencode", "coder", "Edit ControlHub", branch = "wt/hub")

        val packet = HandoffPacketBuilder.build(
            HandoffPacketBuilder.HandoffInput(
                sourceAgent = AgentKind.OPENCODE,
                targetAgent = AgentKind.AGY,
                sourceChatId = "chat-123456",
                reason = "quota_exhausted",
                originalGoal = "Make agent switching fast and reliable",
                sharedMemory = "PIN: keep signing cert 2cb5dbe0",
                gitSnapshot = "M ControlHubSheet.kt",
                transcript = longTranscript,
                swarmToon = SwarmBoard.toToonSummary(4),
                maxTranscriptChars = 1_200
            )
        )
        assertTrue(packet.text.contains("handoff[1]{from,to,reason,src}:"))
        assertTrue(packet.text.contains("opencode|agy|quota_exhausted|"))
        assertTrue(packet.text.contains("Make agent switching fast and reliable"))
        assertTrue(packet.text.contains("Unresolved reference fooBar"))
        assertTrue(packet.text.contains("swarm: V5 Test [ACTIVE]"))
        assertTrue(packet.savedPercent >= 40)
    }
}

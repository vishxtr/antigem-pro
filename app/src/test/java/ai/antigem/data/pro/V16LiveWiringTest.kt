package ai.antigem.data.pro

import ai.antigem.domain.model.AgentKind
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class V16LiveWiringTest {

    private lateinit var tempHome: File

    @Before
    fun setup() {
        tempHome = kotlin.io.path.createTempDirectory("antipro-v16-test").toFile()
        ToolOutputTrimmer.resetSavingsStats()
        SharedMemoryStore.clearForTests()
        SharedMemoryStore.init(tempHome)
    }

    @After
    fun tearDown() {
        SharedMemoryStore.clearForTests()
        tempHome.deleteRecursively()
    }

    @Test
    fun handoffPacketBuilderAutoPullsTopKMemoryAndRunsRtkOnGitDiff() {
        SharedMemoryStore.put("cert_rule", "Keep signing cert 2cb5dbe0 identical", pinned = true)
        repeat(12) { i ->
            SharedMemoryStore.put("unrelated_$i", "Random wallpaper preference note $i")
        }
        SharedMemoryStore.put("voice_fix", "AEC echo cancellation for full duplex barge-in")

        val bigDiff = buildString {
            appendLine("diff --git a/Voice.kt b/Voice.kt")
            appendLine("--- a/Voice.kt")
            appendLine("+++ b/Voice.kt")
            appendLine("@@ -1,5 +1,60 @@")
            repeat(60) { i -> appendLine("+val line$i = $i // added diff padding line") }
        }

        val packet = HandoffPacketBuilder.build(
            HandoffPacketBuilder.HandoffInput(
                sourceAgent = AgentKind.AGY,
                targetAgent = AgentKind.OPENCODE,
                sourceChatId = "chat_v16",
                reason = "quota_failover",
                originalGoal = "Fix full duplex voice echo",
                gitSnapshot = bigDiff
            )
        )

        assertTrue(packet.text.contains("cert_rule"))
        assertTrue(packet.text.contains("voice_fix"))
        assertFalse(packet.text.contains("unrelated_11"))
        assertTrue(packet.text.contains("GIT:"))
    }
}

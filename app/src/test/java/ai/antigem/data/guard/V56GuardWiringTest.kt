package ai.antigem.data.guard

import ai.antigem.data.pro.LocalLlmRuntimeAdapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class V56GuardWiringTest {

    @Before
    fun setUp() {
        LoopGuard.clearForTests()
        GuardAuditLog.clearForTests()
        PendingApprovalQueue.clearForTests()
        AntiproGuardEngine.setProfile(CapabilityProfile.BUILDER)
    }

    @Test
    fun engineEvaluatesRecordsAuditAndTracksStall() {
        AntiproGuardEngine.setProfile(CapabilityProfile.REVIEWER)
        val denyInv = ToolInvocation(
            requestId = "e1",
            sessionId = "s-wire",
            agentId = "jarvis",
            profileId = CapabilityProfile.REVIEWER,
            workspaceRoot = "/workspace",
            tool = ToolKind.ShellExec("ls", "/workspace")
        )
        assertTrue(AntiproGuardEngine.evaluate(denyInv) is Verdict.Deny)
        assertEquals(1, GuardAuditLog.recent().size)

        AntiproGuardEngine.setProfile(CapabilityProfile.BUILDER)
        val cmdInv = denyInv.copy(requestId = "e2", profileId = CapabilityProfile.BUILDER, tool = ToolKind.ShellExec("cargo test", "/workspace"))
        val fail = ToolOutcome(success = false, exitCode = 1, errorHash = "h99")
        AntiproGuardEngine.observeOutcome(cmdInv, fail)
        AntiproGuardEngine.observeOutcome(cmdInv, fail)
        val stall = AntiproGuardEngine.observeOutcome(cmdInv, fail)
        assertTrue(stall is Verdict.EscalateStall)
        assertNotNull(AntiproGuardEngine.activeStall.value)
        AntiproGuardEngine.allowThreeMore("s-wire")
        assertEquals(3, LoopGuard.graceRemaining("s-wire"))
    }

    @Test
    fun localLlmCatalogIncludesGemma4AndEmbeddingGemma2() {
        val ids = LocalLlmRuntimeAdapter.CATALOG.map { it.id }.toSet()
        assertTrue("gemma-4-e2b-litert" in ids)
        assertTrue("embedding-gemma-2-int8" in ids)
        assertTrue("qwen2.5-1.5b-q4" in ids)
        assertTrue("qwen2.5-3b-q4" in ids)
    }
}

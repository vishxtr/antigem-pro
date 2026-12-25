package ai.antigem.data.pro

import ai.antigem.data.ipc.ProEventBus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SwarmAndToonTest {

    @Before
    fun setUp() {
        ProEventBus.clearForTests()
        SwarmBoard.clearForTests()
    }

    @Test
    fun toonEncodesTabularDataMoreCompactlyThanJson() {
        val headers = listOf("id", "agent", "role", "status", "branch")
        val rows = listOf(
            listOf("w1", "opencode", "coder", "WORKING", "wt-ui"),
            listOf("w2", "claude", "verifier", "WAITING", "wt-test"),
            listOf("w3", "codex", "tester", "DONE", "wt-api")
        )
        val toon = ToonCodec.encodeTable("workers", headers, rows)
        val json = """[{"id":"w1","agent":"opencode","role":"coder","status":"WORKING","branch":"wt-ui"},{"id":"w2","agent":"claude","role":"verifier","status":"WAITING","branch":"wt-test"},{"id":"w3","agent":"codex","role":"tester","status":"DONE","branch":"wt-api"}]"""
        assertTrue(toon.startsWith("workers[3]{id,agent,role,status,branch}:"))
        assertTrue(ToonCodec.savingsPercent(json, toon) >= 30)
        assertEquals("mem:m12", ToonCodec.refMemory("m12"))
        assertEquals("diff:Foo.kt#L42", ToonCodec.refDiff("Foo.kt", 42))
    }

    @Test
    fun swarmBoardRoutesMentionsAndExportsToon() {
        SwarmBoard.startSwarm("Parallel Feature", coordinator = "aria", brief = "Split work across UI and tests")
        assertTrue(SwarmBoard.upsertWorker("w-ui", "opencode", "coder", "Update ControlHub", branch = "swarm/ui"))
        assertTrue(SwarmBoard.upsertWorker("w-ver", "claude", "verifier", "Verify unit tests", status = SwarmBoard.WorkerStatus.WAITING))

        val msg = SwarmBoard.postMessage("w-ui", "@w-ver UI card ready diff:ControlHubSheet.kt#L455")
        assertEquals("w-ver", msg.to)

        assertTrue(SwarmBoard.updateWorkerStatus("w-ui", SwarmBoard.WorkerStatus.DONE, "compiled ok"))
        val toon = SwarmBoard.toToonSummary()
        assertTrue(toon.contains("swarm: Parallel Feature [ACTIVE]"))
        assertTrue(toon.contains("w-ui|opencode|coder|DONE|swarm/ui"))
        assertTrue(toon.contains("w-ver"))
    }

    @Test
    fun swarmBoardEnforcesMaxWorkersCapAndCancelAll() {
        SwarmBoard.startSwarm("Cap Test")
        for (i in 1..SwarmBoard.MAX_WORKERS) {
            assertTrue(SwarmBoard.upsertWorker("w$i", "opencode", "worker", "slice $i"))
        }
        assertFalse(SwarmBoard.upsertWorker("overflow", "codex", "worker", "should fail"))
        assertEquals(SwarmBoard.MAX_WORKERS, SwarmBoard.state.value.workers.size)

        val cancelled = SwarmBoard.cancelAll("user_stop")
        assertEquals(SwarmBoard.MAX_WORKERS, cancelled)
        assertFalse(SwarmBoard.state.value.active)
        assertTrue(SwarmBoard.state.value.workers.all { it.status == SwarmBoard.WorkerStatus.CANCELLED })
    }
}

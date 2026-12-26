package ai.antigem.data.pro

import ai.antigem.data.voice.OnnxVadAdapter
import ai.antigem.domain.model.AgentKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class V17GapClosureTest {

    private lateinit var tempHome: File

    @Before
    fun setup() {
        tempHome = kotlin.io.path.createTempDirectory("antipro-v17-test").toFile()
        QuotaWatcher.clearForTests()
        QuotaFailoverCoordinator.clearForTests()
        TurnCheckpointStore.init(tempHome)
    }

    @After
    fun tearDown() {
        QuotaWatcher.clearForTests()
        QuotaFailoverCoordinator.clearForTests()
        tempHome.deleteRecursively()
    }

    @Test
    fun failoverBannerStateTransitionsCleanly() {
        assertNull(QuotaFailoverCoordinator.pendingFailover.value)
        val plan = QuotaFailoverCoordinator.evaluateError(
            chatId = "ses_123",
            currentAgent = AgentKind.OPENCODE,
            errorText = "429 Too Many Requests: rate limit reached"
        )
        assertNotNull(plan)
        assertEquals(AgentKind.OPENCODE, QuotaFailoverCoordinator.pendingFailover.value?.fromAgent)
        QuotaFailoverCoordinator.dismissPending()
        assertNull(QuotaFailoverCoordinator.pendingFailover.value)
    }

    @Test
    fun onnxVadStatusAndVideoVerifyReportAreClear() {
        val status = OnnxVadAdapter.inspect(tempHome)
        assertTrue(status.activeEngineLabel().contains("DSP Fallback"))

        val res = VideoVerifyGate.verify(
            transcript = "hello anti gem pro demo video testing one two three four five six seven eight nine ten",
            durationSeconds = 10.0,
            requiredKeywords = listOf("demo")
        )
        assertTrue(res.passed)
        assertTrue(res.formatReport().contains("PASS"))
    }
}

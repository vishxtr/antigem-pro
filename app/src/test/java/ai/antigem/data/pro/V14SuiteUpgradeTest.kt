package ai.antigem.data.pro

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class V14SuiteUpgradeTest {

    private lateinit var tempHome: File

    @Before
    fun setup() {
        tempHome = kotlin.io.path.createTempDirectory("antipro-v14-test").toFile()
        PropertyCrmStore.clearForTests()
        SelfImproveQueue.clearForTests()
        SharedMemoryStore.clearForTests()
        ToolOutputTrimmer.resetSavingsStats()
        PropertyCrmStore.init(tempHome)
        SelfImproveQueue.init(tempHome)
        SharedMemoryStore.init(tempHome)
    }

    @After
    fun tearDown() {
        PropertyCrmStore.clearForTests()
        SelfImproveQueue.clearForTests()
        SharedMemoryStore.clearForTests()
        tempHome.deleteRecursively()
    }

    @Test
    fun propertyCrmPersistsSearchesAndFormatsInr() {
        val lead = PropertyCrmStore.add(
            name = "Rahul Verma",
            phone = "9876543210",
            property = "3BHK Noida Sec 75",
            budgetInr = 12_500_000L,
            followUp = "2026-12-28",
            notes = "Prefers top floor"
        )
        assertEquals("₹1.25 Cr", PropertyCrmStore.formatInr(12_500_000L))
        assertEquals("₹65.00 L", PropertyCrmStore.formatInr(6_500_000L))
        assertEquals(PropertyCrmStore.LeadStatus.NEW, lead.status)

        val cycled = PropertyCrmStore.cycleStatus(lead.id)
        assertEquals(PropertyCrmStore.LeadStatus.CONTACTED, cycled?.status)
        assertEquals(1, PropertyCrmStore.search("noida").size)
        assertTrue(PropertyCrmStore.summaryLine().contains("1 open"))

        // Reload from disk to verify atomic persistence
        PropertyCrmStore.clearForTests()
        PropertyCrmStore.init(tempHome)
        assertEquals(1, PropertyCrmStore.leads.value.size)
        assertEquals("Rahul Verma", PropertyCrmStore.leads.value.first().name)
        assertEquals(PropertyCrmStore.LeadStatus.CONTACTED, PropertyCrmStore.leads.value.first().status)
    }

    @Test
    fun videoVerifyGateDetectsPassAndCommonDefects() {
        val goodTranscript = (1..30).joinToString(" ") { "word$it" } + " subscribe antipro"
        val pass = VideoVerifyGate.verify(
            transcript = goodTranscript,
            durationSeconds = 15.0,
            requiredKeywords = listOf("antipro"),
            silenceSeconds = 1.0
        )
        assertTrue(pass.passed)
        assertTrue(pass.formatReport().startsWith("PASS"))

        val fail = VideoVerifyGate.verify(
            transcript = "hello world this is repeated\nhello world this is repeated\nhello world this is repeated",
            durationSeconds = 12.0,
            requiredKeywords = listOf("missing_brand"),
            silenceSeconds = 6.0
        )
        assertFalse(fail.passed)
        assertTrue(fail.missingKeywords.contains("missing_brand"))
        assertTrue(fail.issues.any { it.contains("silence") })
        assertTrue(fail.issues.any { it.contains("loop") })
    }

    @Test
    fun selfImproveApproveL1AppendsRuleAndUpdatesBriefing() {
        val l1 = SelfImproveQueue.propose(
            SelfImproveQueue.Level.L1,
            "Always run RTK",
            "Compress gradle and git output before prompting."
        )
        assertEquals(1, SelfImproveQueue.pendingCount())
        val briefingBefore = DailyBriefingManager.generateText()
        assertTrue(briefingBefore.contains("Self-Improve pending: 1"))

        assertTrue(SelfImproveQueue.approve(l1.id))
        assertEquals(0, SelfImproveQueue.pendingCount())
        assertTrue(SharedMemoryStore.getRules().contains("Always run RTK"))
    }
}

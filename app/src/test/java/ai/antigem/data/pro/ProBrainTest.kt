package ai.antigem.data.pro

import ai.antigem.domain.model.AgentKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class ProBrainTest {

    private lateinit var tempHome: File

    @Before
    fun setUp() {
        tempHome = createTempDirectory("antipro_test_").toFile()
        SharedSessionStore.clearForTests()
        SharedMemoryStore.clearForTests()
        QuotaWatcher.clearForTests()
    }

    @Test
    fun sharedSessionLinksHandoffAndFindsByEitherChat() {
        SharedSessionStore.init(tempHome)
        val linked = SharedSessionStore.linkHandoff(
            sourceChatId = "chat_agy_1",
            sourceAgent = AgentKind.AGY,
            targetChatId = "chat_oc_2",
            targetAgent = AgentKind.OPENCODE,
            title = "Refactor Auth",
            projectPath = "/tmp/proj",
            goal = "Finish OAuth refresh",
            reason = "quota_exhausted",
            checkpoint = "M auth.kt"
        )
        assertEquals(2, linked.runs.size)
        assertEquals(linked.id, SharedSessionStore.findByChat("chat_agy_1")?.id)
        assertEquals(linked.id, SharedSessionStore.findByChat("chat_oc_2")?.id)
        assertEquals(AgentKind.OPENCODE, linked.currentRun?.agent)
    }

    @Test
    fun sharedMemorySearchesAndBuildsContextWithRules() {
        SharedMemoryStore.init(tempHome)
        SharedMemoryStore.setRules("Always use Kotlin coroutines.")
        SharedMemoryStore.put("signing_key", "Use ai.antipro debug keystore", pinned = true, sourceAgent = "user")
        SharedMemoryStore.put("theme", "Dark AMOLED", pinned = false, sourceAgent = "claude")

        val hits = SharedMemoryStore.search("keystore")
        assertEquals(1, hits.size)
        assertEquals("signing_key", hits[0].key)

        val snippet = SharedMemoryStore.buildContextSnippet()
        assertTrue(snippet.contains("Always use Kotlin coroutines."))
        assertTrue(snippet.contains("[PIN] signing_key"))
    }

    @Test
    fun quotaWatcherDetectsErrorsAndRotatesCooldowns() {
        assertTrue(QuotaWatcher.isQuotaError("HTTP 429 Too Many Requests"))
        assertTrue(QuotaWatcher.isQuotaError("RESOURCE_EXHAUSTED: quota exceeded"))
        assertFalse(QuotaWatcher.isQuotaError("Syntax error on line 12"))

        val now = 1_000_000L
        assertEquals(AgentKind.OPENCODE, QuotaWatcher.nextFallback(AgentKind.AGY, now))
        QuotaWatcher.markExhausted(AgentKind.OPENCODE, nowMs = now, cooldownMs = 60_000L)
        assertEquals(AgentKind.CLAUDE, QuotaWatcher.nextFallback(AgentKind.AGY, now + 1000L))
        // After cooldown expires, OpenCode is healthy again
        assertEquals(AgentKind.OPENCODE, QuotaWatcher.nextFallback(AgentKind.AGY, now + 70_000L))
    }

    @Test
    fun builtInProfilesResolveById() {
        assertNotNull(SettingsProfiles.find("coding_focus"))
        assertNotNull(SettingsProfiles.find("Voice Hands-Free"))
        assertNotNull(SettingsProfiles.find("battery_saver"))
    }
}

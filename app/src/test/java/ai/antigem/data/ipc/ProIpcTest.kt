package ai.antigem.data.ipc

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ProIpcTest {

    @Before
    fun setUp() {
        ProEventBus.clearForTests()
        FileLeaseManager.clearForTests()
    }

    @Test
    fun eventBusPublishesFiltersAndWakesWaiter() = runBlocking {
        val waiter = async {
            ProEventBus.awaitEvent(topicPrefix = "build.", containsText = "ok", timeoutMs = 2_000L)
        }
        delay(40L)
        ProEventBus.publish("screen.window", "unrelated", "a11y")
        ProEventBus.publish("build.done", "apk ok", "gradle")
        val hit = waiter.await()
        assertNotNull(hit)
        assertEquals("build.done", hit!!.topic)
        assertEquals(1, ProEventBus.recent(10, "build.").size)
    }

    @Test
    fun fileLeasePreventsConflictsAndExpiresCleanly() {
        val now = 1_000_000L
        val g1 = FileLeaseManager.acquire("src/Auth.kt", "agy", ttlMs = 10_000L, nowMs = now)
        assertTrue(g1 is FileLeaseManager.AcquireResult.Granted)

        val c = FileLeaseManager.acquire("src/Auth.kt", "opencode", ttlMs = 10_000L, nowMs = now + 1_000L)
        assertTrue(c is FileLeaseManager.AcquireResult.Conflict)
        assertEquals("agy", (c as FileLeaseManager.AcquireResult.Conflict).holder.owner)

        // Same owner can renew
        val r = FileLeaseManager.acquire("src/Auth.kt", "agy", ttlMs = 10_000L, nowMs = now + 2_000L)
        assertTrue(r is FileLeaseManager.AcquireResult.Granted)

        // Wrong owner cannot release
        assertFalse(FileLeaseManager.release("src/Auth.kt", "opencode"))

        // After TTL expires, another agent can acquire automatically
        val afterExpiry = FileLeaseManager.acquire("src/Auth.kt", "opencode", ttlMs = 10_000L, nowMs = now + 15_000L)
        assertTrue(afterExpiry is FileLeaseManager.AcquireResult.Granted)

        // releaseOwner frees all leases held by that owner
        assertEquals(1, FileLeaseManager.releaseOwner("opencode"))
        assertEquals(0, FileLeaseManager.list(now + 15_000L).size)
    }

    @Test
    fun buildDigestKeepsOnlyImportantErrorLines() {
        val raw = """
            > Task :app:compileDebugKotlin
            Checking dependencies...
            Reading cache entry 1
            e: file:///src/Main.kt:42 Unresolved reference 'foo'
            > Task :app:compileDebugKotlin FAILED
            BUILD FAILED in 12s
        """.trimIndent()
        val digest = BuildDigest.digest(raw)
        assertTrue(digest.contains("Unresolved reference"))
        assertTrue(digest.contains("BUILD FAILED"))
        assertFalse(digest.contains("Reading cache entry 1"))
    }

    @Test
    fun eventBusPersistsAcrossInit() {
        val dir = kotlin.io.path.createTempDirectory("antipro_ipc_").toFile()
        ProEventBus.init(dir)
        ProEventBus.publish("build.done", "persisted_ok", "gradle")
        Thread.sleep(80L)
        ProEventBus.clearForTests()
        ProEventBus.init(dir)
        val reloaded = ProEventBus.recent(5, "build.")
        assertEquals(1, reloaded.size)
        assertEquals("persisted_ok", reloaded[0].payload)
    }
}

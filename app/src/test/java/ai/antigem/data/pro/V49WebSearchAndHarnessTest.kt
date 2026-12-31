package ai.antigem.data.pro

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class V49WebSearchAndHarnessTest {

    @Before
    fun setUp() {
        AgentLoopGuard.reset()
        FreeWebSearch.clearCache()
    }

    @After
    fun tearDown() {
        AgentLoopGuard.reset()
        FreeWebSearch.clearCache()
    }

    @Test
    fun htmlDistillerStripsScriptsNavFooterAndPreservesBody() {
        val html = "<html><script>bad()</script><nav>Nav</nav><h1>Docs</h1><p>Ultra &amp; fast free search.</p><footer>Foot</footer></html>"
        val md = FreeWebSearch.distillHtmlKotlin(html, 500)
        assertTrue("got: $md", md.contains("Ultra & fast free search."))
        assertFalse(md.contains("bad()"))
        assertFalse(md.contains("Nav"))
        assertFalse(md.contains("Foot"))
    }

    @Test
    fun duckDuckGoAndWikipediaParsersExtractCleanUrls() {
        val ddgHtml = """<a class="result-link" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fexample.com%2Fguide">Fast Guide</a>"""
        val ddg = FreeWebSearch.parseDuckDuckGoHtml(ddgHtml, 5)
        assertEquals(1, ddg.size)
        assertEquals("https://example.com/guide", ddg[0].url)
        assertEquals("Fast Guide", ddg[0].title)

        val wikiJson = """["kotlin",["Kotlin"],[""],["https://en.wikipedia.org/wiki/Kotlin_(programming_language)"]]"""
        val wiki = FreeWebSearch.parseWikipediaOpenSearch(wikiJson)
        assertEquals(1, wiki.size)
        assertEquals("wikipedia", wiki[0].source)
    }

    @Test
    fun loopGuardCatchesRepeatedFailuresAndResetsCleanly() {
        assertNull(AgentLoopGuard.record("web_fetch_fast", "url=a", failed = true))
        assertNull(AgentLoopGuard.record("web_fetch_fast", "url=a", failed = true))
        val alert = AgentLoopGuard.record("web_fetch_fast", "url=a", failed = true)
        assertNotNull(alert)
        assertTrue(alert!!.contains("LoopGuard"))
        assertNotNull(AgentLoopGuard.status().loopAlert)

        AgentLoopGuard.reset()
        assertEquals(0, AgentLoopGuard.status().trackedCalls)
        assertNull(AgentLoopGuard.status().loopAlert)
    }

    @Test
    fun harnessBaselineRoundTripsAndAllTwelveChecksPass() {
        val dir = Files.createTempDirectory("v49_base_").toFile()
        try {
            val f = File(dir, "baseline.txt")
            AntiProHarness.saveBaselineMs(f, 42L)
            assertEquals(42L, AntiProHarness.loadBaselineMs(f))

            val report = AntiProHarness.run("quick")
            assertTrue("failed: ${report.checks.filter { !it.passed }}", report.allPassed)
            assertTrue("expected >=12 checks, got ${report.totalCount}", report.totalCount >= 12)
        } finally {
            dir.deleteRecursively()
        }
    }
}

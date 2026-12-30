package ai.antigem.data.pro

import ai.antigem.data.voice.LowBandwidthPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class V22EdgeCaseTest {

    @Test
    fun bloodBrowserBlocksRfc1918AndIpv6LocalWhileAllowingAuthDocs() {
        // RFC 1918 172.16.0.0/12 must be blocked, 172.32.0.1 allowed
        assertFalse(BloodBrowserMcpHelper.isSafePublicUrl("http://172.16.0.1"))
        assertFalse(BloodBrowserMcpHelper.isSafePublicUrl("http://172.31.255.1"))
        assertTrue(BloodBrowserMcpHelper.isSafePublicUrl("http://172.32.0.1"))

        // IPv6 ULA and link-local must be blocked
        assertFalse(BloodBrowserMcpHelper.isSafePublicUrl("http://[fc00::1]"))
        assertFalse(BloodBrowserMcpHelper.isSafePublicUrl("http://[fd00::1]"))
        assertFalse(BloodBrowserMcpHelper.isSafePublicUrl("http://[fe80::1]"))

        // Public documentation discussing authentication must NOT be falsely blocked
        assertTrue(BloodBrowserMcpHelper.isSafePublicUrl("https://kotlinlang.org/docs/authentication.html"))

        // Explicit sensitive path segments must still be blocked
        assertFalse(BloodBrowserMcpHelper.isSafePublicUrl("https://example.com/login"))
        assertFalse(BloodBrowserMcpHelper.isSafePublicUrl("https://example.com/checkout"))
        assertFalse(BloodBrowserMcpHelper.isSafePublicUrl("https://example.com/pay/order"))
    }

    @Test
    fun localModelRegistryHandlesNonExistentHomeAndZeroFreeSpace() {
        val parent = kotlin.io.path.createTempDirectory("antipro-v22-edge").toFile()
        try {
            val missingHome = File(parent, "does-not-exist-yet")
            // Parent exists and has space, so models should be MISSING, not falsely LOW_STORAGE
            val states = LocalModelRegistry.inspectAll(missingHome)
            assertEquals(10, states.size)
            assertTrue(states.all { it.status == LocalModelRegistry.Status.MISSING })

            // Explicit unknown/zero free space must return MISSING, not LOW_STORAGE
            val zeroStates = LocalModelRegistry.inspectAll(missingHome, freeSpaceMb = 0L)
            assertTrue(zeroStates.all { it.status == LocalModelRegistry.Status.MISSING })
        } finally {
            parent.deleteRecursively()
        }
    }

    @Test
    fun lowBandwidthBackoffNeverOverflows() {
        val result = LowBandwidthPolicy.backoffDelayMs(
            attempt = 10,
            baseMs = Long.MAX_VALUE / 4,
            maxMs = 15_000L
        )
        assertEquals(15_000L, result)

        val extremeAttempt = LowBandwidthPolicy.backoffDelayMs(
            attempt = 100,
            baseMs = 1_000L,
            maxMs = 15_000L
        )
        assertEquals(15_000L, extremeAttempt)
        assertEquals(0L, LowBandwidthPolicy.backoffDelayMs(attempt = 3, baseMs = 1_000L, maxMs = 0L))
    }

    @Test
    fun propertyCrmFormatInrClampsNegativeAmountsToZero() {
        assertEquals("₹0", PropertyCrmStore.formatInr(-500L))
        assertEquals("₹0", PropertyCrmStore.formatInr(Long.MIN_VALUE))
        assertEquals("₹0", PropertyCrmStore.formatInr(0L))
    }

    @Test
    fun compactToolDispatcherParsesDurationAndTranscriptForVideoVerify() {
        val (ok, report) = CompactToolDispatcher.dispatchLocal(
            "video_verify",
            "10.0|word one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen"
        )
        assertTrue(ok)
        assertTrue("Expected PASS report, got: $report", report.startsWith("PASS"))
        assertTrue("Expected 16 words in report, got: $report", report.contains("16 words"))

        // Too slow when parsed duration is 60s for 16 words (~16 WPM)
        val (okSlow, slowReport) = CompactToolDispatcher.dispatchLocal(
            "video_verify",
            "60.0|word one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen"
        )
        assertTrue(okSlow)
        assertTrue("Expected FAIL report for slow pace, got: $slowReport", slowReport.startsWith("FAIL"))
    }

    @Test
    fun bloodBrowserDefaultAutoRegisterAndFallback() {
        val home = kotlin.io.path.createTempDirectory("antipro-v23-blood").toFile()
        try {
            // Absent binary: must NOT write broken MCP config, must return fallback status & BINARY_MISSING
            assertFalse(BloodBrowserMcpHelper.ensureDefaultMcpConfig(home))
            assertFalse(BloodBrowserMcpHelper.defaultConfigFile(home).exists())
            assertTrue(BloodBrowserMcpHelper.statusLine(home).contains("fallback"))

            val (unsafeOk, unsafeMsg) = BloodBrowserMcpHelper.fetchPublicMarkdown(home, "https://netbanking.hdfcbank.com")
            assertFalse(unsafeOk)
            assertEquals("BLOCKED_UNSAFE_URL", unsafeMsg)

            val (missOk, missMsg) = BloodBrowserMcpHelper.fetchPublicMarkdown(home, "https://example.com")
            assertFalse(missOk)
            assertTrue(missMsg.startsWith("BINARY_MISSING"))

            // Present binary stub: must atomically write MCP config and report default status
            val bin = BloodBrowserMcpHelper.defaultBinaryFile(home).apply { parentFile?.mkdirs() }
            bin.writeBytes(ByteArray(2_048) { 1 })
            assertTrue(BloodBrowserMcpHelper.ensureDefaultMcpConfig(home))
            val cfg = BloodBrowserMcpHelper.defaultConfigFile(home)
            assertTrue(cfg.isFile)
            assertTrue(cfg.readText().contains("blood-browser"))
            assertTrue(BloodBrowserMcpHelper.statusLine(home).contains("default"))
        } finally {
            home.deleteRecursively()
        }
    }

    @Test
    fun presetsAndModelGuideHelpersWork() {
        val groq = ProviderVaultPresets.findById("  GROQ_WHISPER ")
        assertEquals("https://api.groq.com/openai/v1", groq?.baseUrl)
        assertEquals(null, ProviderVaultPresets.findById("nonexistent_provider"))

        val home = kotlin.io.path.createTempDirectory("antipro-v24-guide").toFile()
        try {
            val guide = LocalModelRegistry.installGuideText(home)
            assertTrue(guide.contains("Blood Browser"))
            assertTrue(guide.contains("silero_vad.onnx"))
            assertTrue(guide.contains("MISSING"))
        } finally {
            home.deleteRecursively()
        }
    }

    @Test
    fun optionalAssetDownloaderAndEnsureDirsWork() {
        assertTrue(OptionalAssetDownloader.isSafeDownloadUrl("https://github.com/snakers4/silero-vad/raw/master/src/silero_vad/data/silero_vad.onnx"))
        assertFalse(OptionalAssetDownloader.isSafeDownloadUrl("http://example.com/file.bin"))
        assertFalse(OptionalAssetDownloader.isSafeDownloadUrl("file:///etc/passwd"))
        assertFalse(OptionalAssetDownloader.isSafeDownloadUrl(null))

        val home = kotlin.io.path.createTempDirectory("antipro-v25-dl").toFile()
        try {
            LocalModelRegistry.ensureDirectories(home)
            assertTrue(File(home, ".agents/models/bin").isDirectory)
            assertTrue(File(home, ".agents/models/neutts").isDirectory)
            assertTrue(File(home, ".agents/models/ocria").isDirectory)
            assertTrue(File(home, ".agents/mcp").isDirectory)

            // Test gzip extraction cleanly
            val gz = File(home, "sample.gz")
            java.util.zip.GZIPOutputStream(gz.outputStream()).use { it.write("hello-antipro".toByteArray()) }
            val dest = File(home, "extracted.bin")
            val n = OptionalAssetDownloader.gunzipToFile(gz, dest)
            assertEquals("hello-antipro".length.toLong(), n)
            assertEquals("hello-antipro", dest.readText())
            assertFalse(File(home, "extracted.bin.tmp").exists())
        } finally {
            home.deleteRecursively()
        }
    }

    @Test
    fun huggingFaceHostCheckIsStrict() {
        assertTrue(OptionalAssetDownloader.isHuggingFaceHost("https://huggingface.co/neuphonic/neutts-mini-1/resolve/main/neutts-backbone-q8_0.gguf"))
        assertTrue(OptionalAssetDownloader.isHuggingFaceHost("https://cdn-lfs.hf.co/repos/foo"))
        assertFalse(OptionalAssetDownloader.isHuggingFaceHost("https://evil-huggingface.co/steal"))
        assertFalse(OptionalAssetDownloader.isHuggingFaceHost("https://github.com/snakers4/silero-vad"))
        assertFalse(OptionalAssetDownloader.isHuggingFaceHost("http://huggingface.co/insecure"))
    }

    @Test
    fun bloodshotHelperValidatesFlagsAndGeneratesTemplate() {
        val args = BloodshotHelper.buildStillArgs(
            binaryPath = "/bin/bloodshot",
            atSeconds = 1.25,
            params = mapOf("glaze" to "0.4", "bad;key" to "rm -rf /", "exposure" to "1.2")
        )
        assertEquals(listOf("/bin/bloodshot", "--still", "--at", "1.25", "--set", "glaze=0.4", "--set", "exposure=1.2"), args)
        assertEquals(listOf("/bin/bloodshot", "qa"), BloodshotHelper.buildQaArgs("/bin/bloodshot"))

        val (ok, tpl) = CompactToolDispatcher.dispatchLocal("bloodshot_template", "Demo \"Ad\"\nLine2")
        assertTrue(ok)
        assertTrue(tpl.contains("Demo Ad Line2"))
        assertTrue(tpl.contains("BeatGrid.new"))
    }

    @Test
    fun v27MathAndWorkflowEdgeCases() {
        // RFC 6598 CGNAT / Tailscale blocked; 100.128.0.1 allowed
        assertFalse(BloodBrowserMcpHelper.isSafePublicUrl("http://100.64.0.1/status"))
        assertFalse(BloodBrowserMcpHelper.isSafePublicUrl("http://100.127.255.254/"))
        assertTrue(BloodBrowserMcpHelper.isSafePublicUrl("http://100.128.0.1/docs"))

        // Bloodshot NaN/Infinity safe fallback (Locale.US decimal)
        val nanArgs = BloodshotHelper.buildStillArgs("/bin/bloodshot", Double.NaN)
        assertEquals(listOf("/bin/bloodshot", "--still", "--at", "0.00"), nanArgs)
        val infTpl = BloodshotHelper.starterBeatTitleTemplate("Demo", Double.POSITIVE_INFINITY)
        assertTrue(infTpl.contains("const BPM = 120.0;"))

        // VideoVerifyGate NaN/Infinity guards
        val badDur = VideoVerifyGate.verify("hello world", Double.NaN)
        assertFalse(badDur.passed)
        assertTrue(badDur.issues.contains("invalid duration"))

        val nanSilence = VideoVerifyGate.verify(
            "word one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen",
            durationSeconds = 10.0,
            silenceSeconds = Double.NaN
        )
        assertTrue(nanSilence.passed)

        val (okDisp, dispReport) = CompactToolDispatcher.dispatchLocal(
            "video_verify",
            "NaN|word one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen"
        )
        assertTrue(okDisp)
        assertTrue(dispReport.startsWith("PASS"))

        // Corrupt gzip must clean up .tmp file
        val dir = kotlin.io.path.createTempDirectory("antipro-v27-gz").toFile()
        try {
            val badGz = File(dir, "bad.gz").apply { writeText("not a real gzip stream") }
            val dest = File(dir, "out.bin")
            val threw = runCatching { OptionalAssetDownloader.gunzipToFile(badGz, dest) }.isFailure
            assertTrue(threw)
            assertFalse(File(dir, "out.bin.tmp").exists())
            assertFalse(dest.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun webSearchNormalizeDdgUrlWorks() {
        val raw = "//duckduckgo.com/l/?uddg=https%3A%2F%2Fkotlinlang.org%2Fdocs%2Fhome.html&rut=abc"
        assertEquals(
            "https://kotlinlang.org/docs/home.html",
            ai.antigem.data.web.WebSearchManager.normalizeDdgUrl(raw)
        )
        assertEquals(
            "https://example.com/page",
            ai.antigem.data.web.WebSearchManager.normalizeDdgUrl("//example.com/page")
        )
        assertEquals(
            "https://github.com/vishxtr/antigem-pro",
            ai.antigem.data.web.WebSearchManager.normalizeDdgUrl("  https://github.com/vishxtr/antigem-pro  ")
        )
    }

    @Test
    fun webSearchMcpHelperInstallsScriptAndConfig() {
        val home = kotlin.io.path.createTempDirectory("antipro-v31-webmcp").toFile()
        try {
            assertTrue(WebSearchMcpHelper.ensureInstalled(home, "/tmp/test.sock"))
            val script = WebSearchMcpHelper.defaultScriptFile(home)
            val cfg = WebSearchMcpHelper.defaultConfigFile(home)
            assertTrue(script.isFile)
            assertTrue(cfg.isFile)
            assertTrue(script.readText().contains("antipro_web_search"))
            assertTrue(script.readText().contains("/tmp/test.sock"))
            assertTrue(cfg.readText().contains("antipro-web-search"))
        } finally {
            home.deleteRecursively()
        }
    }
}

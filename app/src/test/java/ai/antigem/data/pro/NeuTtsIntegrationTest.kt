package ai.antigem.data.pro

import ai.antigem.data.audio.speech.NeuTtsEngine
import ai.antigem.data.audio.speech.VoiceProfile
import ai.antigem.data.audio.speech.VoiceProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class NeuTtsIntegrationTest {

    @Test
    fun voiceProviderExposesNeuTtsAsOfflineLocalEngine() {
        assertEquals(VoiceProvider.NEUTTS, VoiceProvider.fromId("neutts"))
        val profile = VoiceProfile(VoiceProvider.NEUTTS)
        assertTrue(profile.isNeuTts)
        assertFalse(profile.online)
        assertTrue(profile.usesBlockPlayback)
        assertTrue(profile.hasLanguage)
        assertFalse(profile.hasPitch)
        assertFalse(profile.hasBitrate)
        assertEquals("", profile.endpoint)
        assertEquals("neutts-mini-1", profile.modelId)
    }

    @Test
    fun registryIncludesBothBackboneAndDecoderGatedUrls() {
        val backbone = LocalModelRegistry.SPECS.firstOrNull { it.id == "neutts_mini_1" }
        val decoder = LocalModelRegistry.SPECS.firstOrNull { it.id == "neutts_decoder_q8" }
        assertTrue(backbone != null && backbone.isGated)
        assertTrue(decoder != null && decoder.isGated)
        assertTrue(OptionalAssetDownloader.isHuggingFaceHost(backbone?.downloadUrl))
        assertTrue(OptionalAssetDownloader.isHuggingFaceHost(decoder?.downloadUrl))
    }

    @Test
    fun builtinVoicesAndLanguageNormalizationAreComplete() {
        assertEquals(22, NeuTtsEngine.BUILTIN_VOICES.size)
        assertEquals(22, NeuTtsEngine.BUILTIN_VOICES.map { it.id }.distinct().size)
        assertTrue(NeuTtsEngine.BUILTIN_VOICES.all { it.transcript.isNotBlank() && it.language.isNotBlank() })

        assertEquals("en", NeuTtsEngine.normalizeLanguage("en-US"))
        assertEquals("en-GB", NeuTtsEngine.normalizeLanguage("en-GB"))
        assertEquals("fr", NeuTtsEngine.normalizeLanguage("fr-FR"))
        assertEquals("en", NeuTtsEngine.normalizeLanguage("unknown-XX"))

        assertEquals("amelia", NeuTtsEngine.resolveVoice("", "en").id)
        assertEquals("oscar", NeuTtsEngine.resolveVoice("oscar", "en").id)
        assertEquals("jonas", NeuTtsEngine.resolveVoice("", "de").id)
        assertEquals("haruka", NeuTtsEngine.resolveVoice("", "ja-JP").id)
    }

    @Test
    fun engineStatusReportsMissingAndReadyStatesAccurately() {
        val home = kotlin.io.path.createTempDirectory("antipro-neutts-test").toFile()
        try {
            val missing = NeuTtsEngine.status(home)
            assertFalse(missing.backboneReady)
            assertFalse(missing.decoderReady)
            assertFalse(missing.runtimeReady)
            assertFalse(missing.isFullyReady)

            val models = NeuTtsEngine.modelsDir(home).apply { mkdirs() }
            File(models, NeuTtsEngine.BACKBONE_FILE).writeBytes(ByteArray(10_000_001))
            val partial = NeuTtsEngine.status(home)
            assertTrue(partial.backboneReady)
            assertFalse(partial.decoderReady)
            assertFalse(partial.weightsReady)

            File(models, NeuTtsEngine.DECODER_FILE).writeBytes(ByteArray(5_000_001))
            val weightsOnly = NeuTtsEngine.status(home)
            assertTrue(weightsOnly.weightsReady)
            assertFalse(weightsOnly.runtimeReady)
            assertFalse(weightsOnly.isFullyReady)

            val bin = File(home, ".agents/models/bin").apply { mkdirs() }
            val cli = File(bin, "neutts").apply {
                writeText("#!/bin/sh\nexit 0\n")
                setExecutable(true)
            }
            assertTrue(cli.canExecute())
            val ready = NeuTtsEngine.status(home)
            assertTrue(ready.isFullyReady)
        } finally {
            home.deleteRecursively()
        }
    }

    @Test
    fun mathAndEdgeCaseGuardsHandleBadInputs() {
        // safeSpeed clamps extremes and guards NaN/Infinity
        assertEquals(1.0f, NeuTtsEngine.safeSpeed(Float.NaN), 0.0001f)
        assertEquals(1.0f, NeuTtsEngine.safeSpeed(Float.POSITIVE_INFINITY), 0.0001f)
        assertEquals(1.0f, NeuTtsEngine.safeSpeed(Float.NEGATIVE_INFINITY), 0.0001f)
        assertEquals(0.5f, NeuTtsEngine.safeSpeed(0f), 0.0001f)
        assertEquals(2.0f, NeuTtsEngine.safeSpeed(9.5f), 0.0001f)
        assertEquals(1.25f, NeuTtsEngine.safeSpeed(1.25f), 0.0001f)

        // combinedDownloadPercent weights backbone (52 MB) + decoder (24 MB) = 76 MB
        assertEquals(0, NeuTtsEngine.combinedDownloadPercent(-10, 0))
        assertEquals(68, NeuTtsEngine.combinedDownloadPercent(100, 0)) // 52/76 = 68.4%
        assertEquals(84, NeuTtsEngine.combinedDownloadPercent(100, 50)) // (52+12)/76 = 84.2%
        assertEquals(100, NeuTtsEngine.combinedDownloadPercent(150, 150))

        // isValidWav validates RIFF/WAVE header & min size
        assertFalse(NeuTtsEngine.isValidWav(ByteArray(0)))
        assertFalse(NeuTtsEngine.isValidWav(ByteArray(64)))
        val goodWav = ByteArray(64)
        "RIFF".toByteArray().copyInto(goodWav, 0)
        "WAVE".toByteArray().copyInto(goodWav, 8)
        assertTrue(NeuTtsEngine.isValidWav(goodWav))

        // splitForNeuTts respects empty, short, sentence, and max length boundaries
        assertTrue(NeuTtsEngine.splitForNeuTts("   ").isEmpty())
        assertEquals(listOf("Hello world."), NeuTtsEngine.splitForNeuTts("Hello world."))
        val longText = "This is sentence one. ".repeat(30)
        val chunks = NeuTtsEngine.splitForNeuTts(longText, maxChars = 120)
        assertTrue(chunks.size > 1)
        assertTrue(chunks.all { it.length <= 120 && it.isNotBlank() })
    }

    @Test
    fun devanagariFallbackThermalScalingPathGuardAndDownloaderHelpers() {
        // Devanagari script detection for Hindi auto-fallback
        assertFalse(NeuTtsEngine.containsDevanagari("Hello, how are you?"))
        assertFalse(NeuTtsEngine.containsDevanagari("Aaj mausam accha hai"))
        assertTrue(NeuTtsEngine.containsDevanagari("नमस्ते"))
        assertTrue(NeuTtsEngine.containsDevanagari("Hello नमस्ते world"))

        // Thermal scaling drops to 1 thread under moderate+ throttling
        assertEquals(2, NeuTtsEngine.recommendedThreadsForThermal(8, 0))
        assertEquals(2, NeuTtsEngine.recommendedThreadsForThermal(8, 1))
        assertEquals(1, NeuTtsEngine.recommendedThreadsForThermal(8, 2))
        assertEquals(1, NeuTtsEngine.recommendedThreadsForThermal(8, 3))

        // Canonical path containment blocks traversal and sibling prefix tricks
        val root = kotlin.io.path.createTempDirectory("antipro-path-guard").toFile()
        try {
            val allowed = File(root, "bin").apply { mkdirs() }
            val sibling = File(root, "bin-evil").apply { mkdirs() }
            val goodFile = File(allowed, "neutts").apply { writeText("ok") }
            val evilSibling = File(sibling, "neutts").apply { writeText("no") }
            val traversal = File(allowed, "../bin-evil/neutts")
            assertTrue(NeuTtsEngine.isPathInsideDir(goodFile, allowed))
            assertFalse(NeuTtsEngine.isPathInsideDir(evilSibling, allowed))
            assertFalse(NeuTtsEngine.isPathInsideDir(traversal, allowed))

            // Downloader helpers
            assertEquals("0.0 MB", OptionalAssetDownloader.formatBytesMb(-100L))
            assertEquals("1.0 MB", OptionalAssetDownloader.formatBytesMb(1024L * 1024L))
            val spec = LocalModelRegistry.SPECS.first { it.id == "neutts_decoder_q8" }
            val target = File(root, ".agents/models/${spec.relativePath}").apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(32))
            }
            val partial = File(target.parentFile, "${target.name}.download.tmp").apply { writeBytes(ByteArray(16)) }
            assertTrue(OptionalAssetDownloader.deleteAsset(root, spec))
            assertFalse(target.exists())
            assertFalse(partial.exists())
        } finally {
            root.deleteRecursively()
        }
    }
}

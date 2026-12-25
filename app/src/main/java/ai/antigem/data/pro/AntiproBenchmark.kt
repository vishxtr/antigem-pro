package ai.antigem.data.pro

import ai.antigem.data.automation.SensitiveScreenRedactor
import ai.antigem.data.automation.UiTreeDiff
import ai.antigem.data.ipc.BuildDigest

/**
 * Lightweight on-device benchmark comparing Rust `libantipro_core.so` vs. pure Kotlin
 * across real hot-path workloads (UI tree diffing, build log digest, sensitive redaction).
 */
object AntiproBenchmark {

    data class Result(
        val rustLoaded: Boolean,
        val iterations: Int,
        val diffRustMs: Double,
        val diffKotlinMs: Double,
        val digestRustMs: Double,
        val digestKotlinMs: Double,
        val redactRustMs: Double,
        val redactKotlinMs: Double
    ) {
        fun formatSummary(): String {
            if (!rustLoaded) {
                return "Rust core not loaded (running pure Kotlin baseline):\n" +
                    "• UI Diff ($iterations×): ${"%.2f".format(diffKotlinMs)} ms\n" +
                    "• Log Digest ($iterations×): ${"%.2f".format(digestKotlinMs)} ms\n" +
                    "• Redact ($iterations×): ${"%.2f".format(redactKotlinMs)} ms"
            }
            fun ratio(k: Double, r: Double): String =
                if (r <= 0.001) "∞×" else "${"%.1f".format(k / r)}×"
            return "Rust vs Kotlin ($iterations× on-device):\n" +
                "• UI Diff: ${"%.2f".format(diffRustMs)} ms vs ${"%.2f".format(diffKotlinMs)} ms (${ratio(diffKotlinMs, diffRustMs)})\n" +
                "• Log Digest: ${"%.2f".format(digestRustMs)} ms vs ${"%.2f".format(digestKotlinMs)} ms (${ratio(digestKotlinMs, digestRustMs)})\n" +
                "• Redact: ${"%.2f".format(redactRustMs)} ms vs ${"%.2f".format(redactKotlinMs)} ms (${ratio(redactKotlinMs, redactRustMs)})"
        }
    }

    private fun sampleTree(offset: Int): String = buildString {
        for (i in 1..60) {
            append("[e").append(i + offset).append("] btn \"Action ").append(i).append("\" @500,").append(i * 30).append('\n')
        }
    }

    private fun sampleLog(): String = buildString {
        for (i in 1..200) {
            append("> Task :app:step").append(i).append(" UP-TO-DATE\n")
        }
        append("e: file:///src/Main.kt:42 Unresolved reference 'foo'\n")
        append("BUILD FAILED in 14s\n")
    }

    private const val SAMPLE_TEXT =
        "Your OTP is 482910 and token=abcdefghijkl123456 for card 4111 1111 1111 1234"

    private fun measureMs(iterations: Int, block: () -> Any?): Double {
        val start = System.nanoTime()
        repeat(iterations) { block() }
        return (System.nanoTime() - start) / 1_000_000.0
    }

    fun run(iterations: Int = 100): Result {
        val n = iterations.coerceIn(10, 1000)
        val prev = sampleTree(0)
        val curr = sampleTree(5) + "[e99] txt \"Updated\" @500,900\n"
        val log = sampleLog()

        // Warmup
        UiTreeDiff.diff(prev, curr)
        BuildDigest.digest(log)
        SensitiveScreenRedactor.redactText(SAMPLE_TEXT)

        val rustLoaded = AntiproRustCore.loaded
        val diffRust = if (rustLoaded) measureMs(n) { AntiproRustCore.diffUiTreesOrNull(prev, curr, 80) } else 0.0
        val digestRust = if (rustLoaded) measureMs(n) { AntiproRustCore.digestBuildLogOrNull(log, 35) } else 0.0
        val redactRust = if (rustLoaded) measureMs(n) { AntiproRustCore.redactSensitiveOrNull(SAMPLE_TEXT) } else 0.0

        // Pure-Kotlin baselines (true apples-to-apples comparison)
        val diffKt = measureMs(n) { UiTreeDiff.diffKotlin(prev, curr, 80) }
        val digestKt = measureMs(n) { BuildDigest.digestKotlin(log, 35) }
        val redactKt = measureMs(n) { SensitiveScreenRedactor.redactKotlin(SAMPLE_TEXT) }

        return Result(
            rustLoaded = rustLoaded,
            iterations = n,
            diffRustMs = diffRust,
            diffKotlinMs = diffKt,
            digestRustMs = digestRust,
            digestKotlinMs = digestKt,
            redactRustMs = redactRust,
            redactKotlinMs = redactKt
        )
    }
}

package ai.antigem.data.pro

import ai.antigem.data.ipc.BuildDigest
import ai.antigem.data.ipc.ProEventBus
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Dynamic multi-domain workflow runner for reusable coding, debugging, and media/video pipelines.
 * Emits zero-token lifecycle events (`workflow.start`, `workflow.step`, `workflow.done`, `workflow.failed`)
 * on [ProEventBus] and returns digested output to minimize LLM tokens.
 */
object WorkflowRunner {

    data class Workflow(
        val id: String,
        val name: String,
        val description: String,
        val commandTemplate: String,
        val doneTopic: String = "workflow.done"
    )

    val builtIn = listOf(
        Workflow(
            id = "git_quick_status",
            name = "Git Quick Status",
            description = "Compact branch, status, and diff stat snapshot.",
            commandTemplate = "git status -sb && git diff --stat"
        ),
        Workflow(
            id = "gradle_test_digest",
            name = "Gradle Test Digest",
            description = "Runs Gradle unit tests and returns only failure/summary lines.",
            commandTemplate = "./gradlew testDebugUnitTest"
        ),
        Workflow(
            id = "ffmpeg_check",
            name = "FFmpeg Probe",
            description = "Checks local ffmpeg/ffprobe availability for video/audio generation pipelines.",
            commandTemplate = "ffmpeg -version | head -n 2"
        ),
        Workflow(
            id = "media_shorts_9x16",
            name = "Video 9:16 Vertical Export",
            description = "Converts an input video to 1080x1920 vertical format (requires INPUT env/arg).",
            commandTemplate = "ffmpeg -y -i \"\$INPUT\" -vf \"scale=1080:1920:force_original_aspect_ratio=increase,crop=1080:1920\" -c:a copy \"\${OUTPUT:-out_9x16.mp4}\"",
            doneTopic = "media.render.done"
        )
    )

    fun find(id: String): Workflow? = builtIn.firstOrNull { it.id == id.trim().lowercase() }

    fun runWorkflow(id: String, workDir: File, env: Map<String, String> = emptyMap(), timeoutSec: Int = 180): Pair<Int, String> {
        val wf = find(id) ?: return -1 to "Unknown workflow '$id'. Available: ${builtIn.joinToString { it.id }}"
        ProEventBus.publish("workflow.start", wf.id, "workflow")
        return runCatching {
            val pb = ProcessBuilder("sh", "-c", wf.commandTemplate)
                .directory(if (workDir.isDirectory) workDir else null)
                .redirectErrorStream(true)
            pb.environment().putAll(env)
            val proc = pb.start()
            val ok = proc.waitFor(timeoutSec.coerceIn(5, 300).toLong(), TimeUnit.SECONDS)
            if (!ok) {
                proc.destroyForcibly()
                ProEventBus.publish("workflow.failed", "${wf.id} timeout", "workflow")
                return@runCatching -2 to "Workflow '${wf.id}' timed out after ${timeoutSec}s"
            }
            val raw = proc.inputStream.bufferedReader().readText()
            val code = proc.exitValue()
            ProEventBus.publish(if (code == 0) wf.doneTopic else "workflow.failed", "${wf.id} exit=$code", "workflow")
            code to BuildDigest.digest(raw)
        }.getOrElse {
            ProEventBus.publish("workflow.failed", "${wf.id} error=${it.message}", "workflow")
            -3 to "Workflow error: ${it.message}"
        }
    }
}

package ai.antigem.data.pro

import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/**
 * Opt-in, zero-root Telegram Bot API bridge helper.
 *
 * Completely dormant unless the user explicitly configures a Bot API token and allowed chat ID.
 * Lets the user check ready tasks (`/tasks`), live trace latency (`/traces`), or status (`/status`)
 * from another device. Every inbound text message is checked against `allowedChatId` and
 * scrubbed through [TaintFirewall.inspectUntrustedText] before use.
 */
object TelegramBridgeHelper {

    data class Config(
        val botToken: String = "",
        val allowedChatId: String = "",
        val enabled: Boolean = false
    ) {
        val isReady: Boolean
            get() = enabled && botToken.isNotBlank() && allowedChatId.isNotBlank()
    }

    data class CommandReply(
        val authorized: Boolean,
        val sanitizedInput: String,
        val replyText: String
    )

    /** Handles a single inbound Telegram text message purely locally (safe in JVM unit tests). */
    fun handleCommand(config: Config, chatId: String, rawText: String): CommandReply {
        if (!config.isReady) {
            return CommandReply(false, "", "Telegram bridge is disabled.")
        }
        if (chatId.trim() != config.allowedChatId.trim()) {
            return CommandReply(false, "", "Unauthorized chat.")
        }
        val inspected = TaintFirewall.inspectUntrustedText(rawText, TaintFirewall.TrustLevel.UNTRUSTED_NOTIFICATION)
        val clean = inspected.sanitized.trim()
        val cmd = clean.substringBefore(' ').lowercase(Locale.US)
        val reply = when (cmd) {
            "/status" -> {
                val traces = AgentTraceStore.summarize()
                val ready = TaskDagStore.ready().size
                "AntiGem Pro OK · ready_tasks=$ready · traces=${traces.count} (p50=${traces.p50TotalMs}ms, p95=${traces.p95TotalMs}ms)"
            }
            "/tasks" -> {
                val ready = TaskDagStore.ready()
                if (ready.isEmpty()) "No ready tasks."
                else ready.take(10).joinToString("\n") { "- ${it.id}: ${it.title}" }
            }
            "/traces" -> {
                val s = AgentTraceStore.summarize()
                "Traces: count=${s.count}, errors=${s.errorCount}, p50=${s.p50TotalMs}ms, p95=${s.p95TotalMs}ms"
            }
            "/help", "/start" -> "Commands: /status, /tasks, /traces, /help"
            else -> if (inspected.suspicious) {
                "Flagged untrusted input (${inspected.reasons.joinToString(",")})."
            } else {
                "Received: ${clean.take(160)}"
            }
        }
        return CommandReply(true, clean, reply)
    }

    /** Sends a plain-text reply via Telegram Bot API HTTPS endpoint. */
    fun sendMessage(config: Config, text: String): Result<Int> = runCatching {
        require(config.isReady) { "Telegram bridge is not configured." }
        val token = config.botToken.trim()
        val chatId = URLEncoder.encode(config.allowedChatId.trim(), "UTF-8")
        val body = URLEncoder.encode(text.take(3_500), "UTF-8")
        val url = "https://api.telegram.org/bot$token/sendMessage?chat_id=$chatId&text=$body"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10_000
            readTimeout = 15_000
        }
        try {
            conn.responseCode
        } finally {
            conn.disconnect()
        }
    }
}

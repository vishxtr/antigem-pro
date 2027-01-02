package ai.antigem.data.ipc

import ai.antigem.data.pro.AntiproRustCore
import ai.antigem.data.pro.ToolOutputTrimmer
import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.PrintWriter
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * High-speed app-private Unix Domain Socket IPC server (`<files>/run/antipro-ipc.sock`).
 * Lets external CLI agents (agy, opencode, claude, codex, dsh) and bash scripts push/read
 * events, manage file leases, and call Rust hot paths (`trim`, `redact`, `batch_pub`)
 * over AF_UNIX JSONL without TCP loopback overhead.
 *
 * Hardening: owner-only 0600 socket permissions, bounded client cap, read timeout,
 * and `req_id` correlation echoing.
 */
object UnixIpcServer {
    private const val MAX_CLIENTS = 16
    private const val CLIENT_SO_TIMEOUT_MS = 30_000
    internal const val MAX_LINE_CHARS = 512_000
    private val running = AtomicBoolean(false)
    private val connectedClients = AtomicInteger(0)
    private var serverSocket: LocalServerSocket? = null
    @Volatile private var appContext: Context? = null
    @Volatile var socketPath: String = ""
        private set

    fun isRunning(): Boolean = running.get()
    fun clientCount(): Int = connectedClients.get()

    @Volatile private var boundLocalSocket: LocalSocket? = null

    fun start(context: Context) {
        appContext = context.applicationContext
        if (!running.compareAndSet(false, true)) return
        val runDir = File(context.applicationContext.filesDir, "run").apply { mkdirs() }
        val sockFile = File(runDir, "antipro-ipc.sock")
        socketPath = sockFile.absolutePath

        Thread({
            try {
                if (sockFile.exists()) sockFile.delete()
                val localSock = LocalSocket()
                localSock.bind(LocalSocketAddress(sockFile.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                // Hold strong ref so ART GC finalizer never closes the underlying server FD while accepting.
                boundLocalSocket = localSock
                val server = LocalServerSocket(localSock.fileDescriptor)
                serverSocket = server
                // Lock socket permissions to owner only (0600)
                try { sockFile.setReadable(false, false); sockFile.setReadable(true, true) } catch (_: Throwable) {}
                try { sockFile.setWritable(false, false); sockFile.setWritable(true, true) } catch (_: Throwable) {}
                // Auto-register Blood Browser, Free Web Search, Memory, Code & Docs MCP servers
                try {
                    val home = ai.antigem.data.local.LocalEnvironmentManager.getHomeDir(context)
                    ai.antigem.data.pro.TemporalMemoryGraph.init(home)
                    ai.antigem.data.pro.SemanticMemoryIndex.init(home)
                    ai.antigem.data.pro.MacroReplayStore.init(home)
                    ai.antigem.data.pro.AgentTraceStore.init(home)
                    ai.antigem.data.guard.AntiproGuardEngine.init(home)
                    ai.antigem.data.pro.OfflineActionQueue.init(home)
                    ai.antigem.data.pro.CheckpointBackgroundWorker.schedulePeriodic(context)
                    ai.antigem.data.pro.BloodBrowserMcpHelper.ensureDefaultMcpConfig(home)
                    ai.antigem.data.pro.WebSearchMcpHelper.ensureInstalled(home, sockFile.absolutePath)
                    ai.antigem.data.pro.ProMcpBundleHelper.ensureInstalled(home)
                    ai.antigem.data.pro.DesktopMcpHelper.ensureInstalled(home, sockFile.absolutePath)
                    ai.antigem.data.pro.CodeModeSdkHelper.ensureInstalled(home, sockFile.absolutePath)
                    ai.antigem.data.pro.BloodMotionHelper.ensureInstalled(home, sockFile.absolutePath)
                } catch (_: Throwable) {
                    // Best-effort helper auto-registration
                }

                var consecutiveErrors = 0
                while (running.get()) {
                    val client = try {
                        val c = server.accept()
                        consecutiveErrors = 0
                        c
                    } catch (_: Throwable) {
                        consecutiveErrors++
                        if (!running.get() || consecutiveErrors >= 10) break
                        try { Thread.sleep(100) } catch (_: InterruptedException) { break }
                        continue
                    }
                    if (connectedClients.get() >= MAX_CLIENTS) {
                        try {
                            PrintWriter(client.outputStream, true)
                                .println(JSONObject().put("ok", false).put("error", "max_clients_reached"))
                            client.close()
                        } catch (_: Throwable) {}
                        continue
                    }
                    Thread({ handleClient(client) }, "antipro-ipc-client").apply {
                        isDaemon = true
                        start()
                    }
                }
            } catch (_: Throwable) {
                // Fall through to finally cleanup
            } finally {
                running.set(false)
                try { serverSocket?.close() } catch (_: Throwable) {}
                serverSocket = null
                try { boundLocalSocket?.close() } catch (_: Throwable) {}
                boundLocalSocket = null
            }
        }, "antipro-ipc-server").apply {
            isDaemon = true
            start()
        }
    }

    private fun readBoundedLine(reader: BufferedReader, maxChars: Int = MAX_LINE_CHARS): String? {
        val sb = StringBuilder(256)
        while (true) {
            val ch = reader.read()
            if (ch == -1) return if (sb.isEmpty()) null else sb.toString()
            if (ch == '\n'.code) return sb.toString()
            if (ch != '\r'.code) {
                if (sb.length >= maxChars) {
                    // Drain rest of oversized line so framing stays aligned
                    while (true) {
                        val drop = reader.read()
                        if (drop == -1 || drop == '\n'.code) break
                    }
                    throw IllegalArgumentException("ipc_line_too_large")
                }
                sb.append(ch.toChar())
            }
        }
    }

    private fun handleClient(client: LocalSocket) {
        connectedClients.incrementAndGet()
        try {
            client.use { sock ->
                try { sock.soTimeout = CLIENT_SO_TIMEOUT_MS } catch (_: Throwable) {}
                val peerOk = runCatching { sock.peerCredentials?.uid == android.os.Process.myUid() }.getOrDefault(true)
                val writer = PrintWriter(sock.outputStream, true)
                if (!peerOk) {
                    writer.println(JSONObject().put("ok", false).put("error", "peer_uid_denied").toString())
                    return
                }
                val reader = BufferedReader(InputStreamReader(sock.inputStream, Charsets.UTF_8))
                while (running.get()) {
                    val line = try {
                        readBoundedLine(reader)
                    } catch (e: IllegalArgumentException) {
                        writer.println(JSONObject().put("ok", false).put("error", e.message ?: "ipc_line_too_large").toString())
                        continue
                    } ?: break
                    val resp = dispatchLine(line)
                    writer.println(resp.toString())
                }
            }
        } catch (_: Throwable) {
            // Client disconnected or timed out
        } finally {
            connectedClients.decrementAndGet()
        }
    }

    /** Handles a single JSONL IPC command and returns a JSON response object. */
    private fun dispatchLine(raw: String): JSONObject {
        val startNs = System.nanoTime()
        var reqId = ""
        var cmdName = ""
        val resp = runCatching {
            val req = JSONObject(raw)
            reqId = req.optString("req_id")
            val cmd = req.optString("cmd").trim().lowercase()
            cmdName = cmd
            val owner = req.optString("owner", "cli")
            when (cmd) {
                "ping", "status" -> JSONObject()
                    .put("ok", true)
                    .put("running", running.get())
                    .put("socket", socketPath)
                    .put("clients", connectedClients.get())
                    .put("max_clients", MAX_CLIENTS)
                    .put("events_total", ProEventBus.totalPublished())
                    .put("events_dropped_low", ProEventBus.droppedCount())
                    .put("active_leases", FileLeaseManager.list().size)
                    .put("rust_core", AntiproRustCore.version())
                    .put("sdk", Build.VERSION.SDK_INT)

                "pub" -> {
                    val rawPayload = req.optString("payload")
                    val trustRaw = req.optString("trust").trim().lowercase()
                    val payload = when (trustRaw) {
                        "web", "untrusted_web" -> ai.antigem.data.pro.TaintFirewall.inspectUntrustedText(
                            rawPayload, ai.antigem.data.pro.TaintFirewall.TrustLevel.UNTRUSTED_WEB
                        ).sanitized
                        "notification", "untrusted_notification" -> ai.antigem.data.pro.TaintFirewall.inspectUntrustedText(
                            rawPayload, ai.antigem.data.pro.TaintFirewall.TrustLevel.UNTRUSTED_NOTIFICATION
                        ).sanitized
                        "file", "untrusted_file" -> ai.antigem.data.pro.TaintFirewall.inspectUntrustedText(
                            rawPayload, ai.antigem.data.pro.TaintFirewall.TrustLevel.UNTRUSTED_FILE
                        ).sanitized
                        else -> rawPayload
                    }
                    val ev = ProEventBus.publish(
                        topic = req.optString("topic", "general"),
                        payload = payload,
                        source = owner
                    )
                    JSONObject().put("ok", true).put("seq", ev.seq).put("topic", ev.topic)
                }

                "batch_pub" -> {
                    val items = req.optJSONArray("events") ?: JSONArray()
                    var count = 0
                    var lastSeq = 0L
                    for (i in 0 until items.length().coerceAtMost(64)) {
                        val obj = items.optJSONObject(i) ?: continue
                        val ev = ProEventBus.publish(
                            topic = obj.optString("topic", "general"),
                            payload = obj.optString("payload"),
                            source = obj.optString("owner", owner)
                        )
                        lastSeq = ev.seq
                        count++
                    }
                    JSONObject().put("ok", true).put("published", count).put("last_seq", lastSeq)
                }

                "recent" -> {
                    val list = ProEventBus.recent(
                        limit = req.optInt("limit", 15),
                        topicPrefix = req.optString("topic"),
                        sinceSeq = req.optLong("since_seq", 0L)
                    )
                    val arr = JSONArray()
                    list.forEach { ev ->
                        arr.put(
                            JSONObject()
                                .put("seq", ev.seq)
                                .put("ts", ev.ts)
                                .put("topic", ev.topic)
                                .put("source", ev.source)
                                .put("payload", ev.payload)
                        )
                    }
                    JSONObject().put("ok", true).put("events", arr).put("last_seq", ProEventBus.totalPublished())
                }

                "trim" -> {
                    val text = req.optString("text")
                    val maxChars = req.optInt("max_chars", 24_000)
                    JSONObject().put("ok", true).put("result", ToolOutputTrimmer.trim(text, maxChars))
                }

                "redact" -> {
                    val text = req.optString("text")
                    JSONObject().put("ok", true).put("result", ToolOutputTrimmer.scanAndRedactOutbound(text))
                }

                "kill" -> {
                    val reason = req.optString("reason", "ipc_kill_request")
                    val cancelled = ai.antigem.data.pro.SwarmBoard.cancelAll(reason)
                    val ev = ProEventBus.publish("kill.requested", "$reason|swarm_cancelled=$cancelled", owner)
                    JSONObject().put("ok", true).put("seq", ev.seq).put("topic", ev.topic).put("swarm_cancelled", cancelled)
                }

                "swarm_start" -> {
                    val snap = ai.antigem.data.pro.SwarmBoard.startSwarm(
                        title = req.optString("title", "Swarm Task"),
                        coordinator = req.optString("owner", "coordinator"),
                        brief = req.optString("brief")
                    )
                    JSONObject().put("ok", true).put("active", snap.active).put("title", snap.title)
                }

                "swarm_register" -> {
                    val st = runCatching {
                        ai.antigem.data.pro.SwarmBoard.WorkerStatus.valueOf(req.optString("status", "WORKING").uppercase())
                    }.getOrDefault(ai.antigem.data.pro.SwarmBoard.WorkerStatus.WORKING)
                    val ok = ai.antigem.data.pro.SwarmBoard.upsertWorker(
                        id = req.optString("id"),
                        agent = req.optString("agent", owner),
                        role = req.optString("role", "worker"),
                        task = req.optString("task"),
                        status = st,
                        branch = req.optString("branch"),
                        worktreePath = req.optString("worktree"),
                        result = req.optString("result")
                    )
                    JSONObject().put("ok", ok).put("max_workers", ai.antigem.data.pro.SwarmBoard.MAX_WORKERS)
                }

                "swarm_status" -> {
                    val st = runCatching {
                        ai.antigem.data.pro.SwarmBoard.WorkerStatus.valueOf(req.optString("status", "DONE").uppercase())
                    }.getOrDefault(ai.antigem.data.pro.SwarmBoard.WorkerStatus.DONE)
                    val updated = ai.antigem.data.pro.SwarmBoard.updateWorkerStatus(
                        id = req.optString("id"),
                        status = st,
                        result = req.optString("result")
                    )
                    JSONObject().put("ok", updated)
                }

                "swarm_post" -> {
                    val m = ai.antigem.data.pro.SwarmBoard.postMessage(
                        from = req.optString("from", owner),
                        body = req.optString("body"),
                        to = req.optString("to")
                    )
                    JSONObject().put("ok", true).put("seq", m.seq).put("to", m.to)
                }

                "swarm_toon" -> {
                    val maxMsgs = req.optInt("max_messages", 12)
                    JSONObject().put("ok", true).put("toon", ai.antigem.data.pro.SwarmBoard.toToonSummary(maxMsgs))
                }

                "swarm_cancel" -> {
                    val count = ai.antigem.data.pro.SwarmBoard.cancelAll(req.optString("reason", "ipc_cancel"))
                    JSONObject().put("ok", true).put("cancelled", count)
                }

                "lock" -> {
                    val path = req.optString("path")
                    val ttlMs = req.optLong("ttl_seconds", 300L) * 1000L
                    when (val r = FileLeaseManager.acquire(path, owner, ttlMs)) {
                        is FileLeaseManager.AcquireResult.Granted -> JSONObject()
                            .put("ok", true)
                            .put("granted", true)
                            .put("path", r.lease.path)
                            .put("expires_in", r.lease.remainingSeconds())
                        is FileLeaseManager.AcquireResult.Conflict -> JSONObject()
                            .put("ok", false)
                            .put("granted", false)
                            .put("holder", r.holder.owner)
                            .put("expires_in", r.holder.remainingSeconds())
                    }
                }

                "unlock" -> {
                    val released = FileLeaseManager.release(req.optString("path"), owner)
                    JSONObject().put("ok", true).put("released", released)
                }

                "locks" -> {
                    val arr = JSONArray()
                    FileLeaseManager.list().forEach { l ->
                        arr.put(
                            JSONObject()
                                .put("path", l.path)
                                .put("owner", l.owner)
                                .put("expires_in", l.remainingSeconds())
                        )
                    }
                    JSONObject().put("ok", true).put("locks", arr)
                }

                "video_verify" -> {
                    val kwArr = req.optJSONArray("keywords")
                    val kws = ArrayList<String>()
                    if (kwArr != null) {
                        for (i in 0 until kwArr.length()) {
                            val k = kwArr.optString(i).trim()
                            if (k.isNotEmpty()) kws.add(k)
                        }
                    }
                    val res = ai.antigem.data.pro.VideoVerifyGate.verify(
                        transcript = req.optString("transcript"),
                        durationSeconds = req.optDouble("duration_seconds", 0.0),
                        requiredKeywords = kws,
                        silenceSeconds = req.optDouble("silence_seconds", 0.0)
                    )
                    JSONObject()
                        .put("ok", true)
                        .put("passed", res.passed)
                        .put("word_count", res.wordCount)
                        .put("wpm", res.wordsPerMinute)
                        .put("report", res.formatReport())
                }

                "rtk_stats" -> {
                    JSONObject()
                        .put("ok", true)
                        .put("saved_bytes", ai.antigem.data.pro.ToolOutputTrimmer.totalSavedBytes())
                        .put("commands", ai.antigem.data.pro.ToolOutputTrimmer.commandsCompressed())
                        .put("est_tokens_saved", ai.antigem.data.pro.ToolOutputTrimmer.estimatedTokensSaved())
                }

                "models_status" -> {
                    val ctx = appContext ?: return JSONObject().put("ok", false).put("error", "IPC not initialized")
                    val home = ai.antigem.data.local.LocalEnvironmentManager.getHomeDir(ctx)
                    val arr = JSONArray()
                    ai.antigem.data.pro.LocalModelRegistry.inspectAll(home).forEach { m ->
                        arr.put(
                            JSONObject()
                                .put("id", m.spec.id)
                                .put("label", m.spec.label)
                                .put("status", m.status.name)
                                .put("approx_mb", m.spec.approxSizeMb)
                                .put("threads", m.spec.recommendedThreads)
                        )
                    }
                    JSONObject()
                        .put("ok", true)
                        .put("summary", ai.antigem.data.pro.LocalModelRegistry.summaryLine(home))
                        .put("models", arr)
                }

                "blood_check" -> {
                    val url = req.optString("url")
                    val safe = ai.antigem.data.pro.BloodBrowserMcpHelper.isSafePublicUrl(url)
                    JSONObject().put("ok", true).put("safe", safe).put("url", url)
                }

                "blood_fetch" -> {
                    val ctx = appContext ?: return JSONObject().put("ok", false).put("error", "IPC not initialized")
                    val home = ai.antigem.data.local.LocalEnvironmentManager.getHomeDir(ctx)
                    val url = req.optString("url")
                    val maxChars = req.optInt("max_chars", 8_000)
                    val cacheKey = "$url#$maxChars"
                    val cached = ai.antigem.data.pro.ResultTtlCache.shared.get("blood_fetch", cacheKey)
                    if (cached != null) {
                        JSONObject().put("ok", true).put("result", cached).put("url", url).put("cached", true)
                    } else {
                        val (ok, result) = ai.antigem.data.pro.BloodBrowserMcpHelper.fetchPublicMarkdown(home, url, maxChars = maxChars)
                        if (ok && result.isNotBlank()) {
                            ai.antigem.data.pro.ResultTtlCache.shared.put("blood_fetch", cacheKey, result)
                        }
                        JSONObject().put("ok", ok).put("result", result).put("url", url).put("cached", false)
                    }
                }

                "tinyasr_status" -> {
                    val ctx = appContext ?: return JSONObject().put("ok", false).put("error", "IPC not initialized")
                    val home = ai.antigem.data.local.LocalEnvironmentManager.getHomeDir(ctx)
                    val thermal = ai.antigem.data.pro.ThermalGovernor.refresh(ctx)
                    val st = ai.antigem.data.pro.TinyAsrEngine.status(home, thermalStatus = thermal)
                    JSONObject()
                        .put("ok", true)
                        .put("en_ready", st.enReady)
                        .put("hi_ready", st.hiReady)
                        .put("lid_ready", st.lidReady)
                        .put("jni_ready", st.jniReady)
                        .put("mode", st.mode.id)
                        .put("threads", st.recommendedThreads)
                        .put("thermal", ai.antigem.data.pro.ThermalGovernor.compactLabel(thermal))
                        .put("summary", st.summary)
                }

                "mcp_catalog" -> {
                    val query = req.optString("query")
                    JSONObject()
                        .put("ok", true)
                        .put("count", ai.antigem.data.pro.DeferredMcpCatalog.count())
                        .put("tokens_saved_per_turn", ai.antigem.data.pro.DeferredMcpCatalog.estimatedTokensSavedPerTurn())
                        .put("index", ai.antigem.data.pro.DeferredMcpCatalog.compactIndex(query))
                }

                "mcp_describe" -> {
                    val name = req.optString("name").trim()
                    val schema = ai.antigem.data.pro.DeferredMcpCatalog.describeTool(name)
                    if (schema == null) JSONObject().put("ok", false).put("error", "Unknown tool: $name")
                    else JSONObject().put("ok", true).put("name", name).put("schema", schema)
                }

                "code_graph_index" -> {
                    val ctx = appContext ?: return JSONObject().put("ok", false).put("error", "IPC not initialized")
                    val home = ai.antigem.data.local.LocalEnvironmentManager.getHomeDir(ctx)
                    val dirPath = req.optString("path").trim()
                    val target = if (dirPath.isEmpty()) home else java.io.File(dirPath)
                    val snap = ai.antigem.data.pro.CodeGraphIndex.indexDir(target)
                    JSONObject()
                        .put("ok", true)
                        .put("files_indexed", snap.filesIndexed)
                        .put("symbols", snap.symbols.size)
                        .put("status", ai.antigem.data.pro.CodeGraphIndex.statusLine())
                }

                "code_graph_query" -> {
                    val symbol = req.optString("symbol").trim()
                    val limit = req.optInt("limit", 12)
                    val hits = ai.antigem.data.pro.CodeGraphIndex.query(symbol, limit)
                    JSONObject()
                        .put("ok", true)
                        .put("count", hits.size)
                        .put("result", ai.antigem.data.pro.CodeGraphIndex.formatCompact(hits))
                }

                "uv_status" -> {
                    val ctx = appContext ?: return JSONObject().put("ok", false).put("error", "IPC not initialized")
                    val home = ai.antigem.data.local.LocalEnvironmentManager.getHomeDir(ctx)
                    val installed = ai.antigem.data.pro.UvEnvHelper.isInstalled(home)
                    val cmd = req.optString("cmd")
                    JSONObject()
                        .put("ok", true)
                        .put("installed", installed)
                        .put("install_cmd", ai.antigem.data.pro.UvEnvHelper.INSTALL_CMD)
                        .put("rewritten", if (cmd.isNotBlank()) ai.antigem.data.pro.UvEnvHelper.rewritePipCommand(cmd, installed) else "")
                        .put("status", ai.antigem.data.pro.UvEnvHelper.statusLine(home))
                }

                "memory_recovery" -> {
                    val maxChars = req.optInt("max_chars", 2_400)
                    val rules = ai.antigem.data.pro.SharedMemoryStore.rules.value
                    val items = ai.antigem.data.pro.SharedMemoryStore.items.value
                    val report = ai.antigem.data.pro.MemoryBloatMonitor.inspect(rules, items)
                    JSONObject()
                        .put("ok", true)
                        .put("level", report.level.name)
                        .put("estimated_tokens", report.estimatedTokens)
                        .put("summary", report.compactSummary)
                        .put("packet", ai.antigem.data.pro.MemoryBloatMonitor.buildRecoveryPacket(rules, items, maxChars))
                }

                "blood_mcp_config" -> {
                    val ctx = appContext ?: return JSONObject().put("ok", false).put("error", "IPC not initialized")
                    val home = ai.antigem.data.local.LocalEnvironmentManager.getHomeDir(ctx)
                    val registered = ai.antigem.data.pro.BloodBrowserMcpHelper.ensureDefaultMcpConfig(home)
                    val binPath = ai.antigem.data.pro.BloodBrowserMcpHelper.defaultBinaryFile(home).absolutePath
                    JSONObject()
                        .put("ok", true)
                        .put("installed", ai.antigem.data.pro.BloodBrowserMcpHelper.isBinaryInstalled(home))
                        .put("registered", registered)
                        .put("config_path", ai.antigem.data.pro.BloodBrowserMcpHelper.defaultConfigFile(home).absolutePath)
                        .put("mcp_json", ai.antigem.data.pro.BloodBrowserMcpHelper.buildMcpConfigJson(binPath))
                }

                "bloodshot_info" -> {
                    val ctx = appContext ?: return JSONObject().put("ok", false).put("error", "IPC not initialized")
                    val home = ai.antigem.data.local.LocalEnvironmentManager.getHomeDir(ctx)
                    JSONObject()
                        .put("ok", true)
                        .put("version", ai.antigem.data.pro.BloodshotHelper.VERSION)
                        .put("installed", ai.antigem.data.pro.BloodshotHelper.isBinaryInstalled(home))
                        .put("status", ai.antigem.data.pro.BloodshotHelper.statusLine(home))
                        .put("install_cmd", ai.antigem.data.pro.BloodshotHelper.LINUX_X64_INSTALL_CMD)
                        .put("template", ai.antigem.data.pro.BloodshotHelper.starterBeatTitleTemplate(req.optString("title", "AntiGem Pro")))
                }

                "web_search" -> {
                    val query = req.optString("query").trim()
                    val maxResults = req.optInt("max_results", 5).coerceIn(1, 10)
                    if (query.isEmpty()) {
                        JSONObject().put("ok", false).put("error", "Empty query")
                    } else {
                        val cacheKey = "$query#$maxResults"
                        val cachedJson = ai.antigem.data.pro.ResultTtlCache.shared.get("web_search", cacheKey)
                        if (cachedJson != null) {
                            runCatching { JSONObject(cachedJson).put("cached", true) }.getOrElse {
                                JSONObject().put("ok", true).put("raw", cachedJson).put("cached", true)
                            }
                        } else {
                            val res = kotlinx.coroutines.runBlocking {
                                ai.antigem.data.web.WebSearchManager.search(query, maxResults)
                            }
                            res.fold(
                                onSuccess = { list ->
                                    val arr = JSONArray()
                                    list.forEach { r ->
                                        arr.put(
                                            JSONObject()
                                                .put("title", ai.antigem.data.pro.ToolOutputTrimmer.scanAndRedactOutbound(r.title))
                                                .put("url", r.url)
                                                .put("snippet", ai.antigem.data.pro.ToolOutputTrimmer.scanAndRedactOutbound(r.snippet))
                                        )
                                    }
                                    val payload = JSONObject().put("ok", true).put("count", list.size).put("results", arr)
                                    if (list.isNotEmpty()) {
                                        ai.antigem.data.pro.ResultTtlCache.shared.put("web_search", cacheKey, payload.toString())
                                    }
                                    payload.put("cached", false)
                                },
                                onFailure = { e ->
                                    JSONObject().put("ok", false).put("error", e.message ?: "web search failed")
                                }
                            )
                        }
                    }
                }

                "antipro_exec" -> {
                    val (ok, msg) = ai.antigem.data.pro.CompactToolDispatcher.dispatchLocal(
                        req.optString("action"),
                        req.optString("arg")
                    )
                    JSONObject().put("ok", ok).put("result", msg)
                }

                "desktop_preview_update" -> {
                    ai.antigem.data.pro.DesktopPreviewState.update(
                        active = req.optBoolean("active", true),
                        lastAction = req.optString("last_action", "gui_action"),
                        framePath = req.optString("frame_path").takeIf { it.isNotBlank() },
                        elementCount = if (req.has("element_count")) req.optInt("element_count") else null,
                        display = req.optString("display").takeIf { it.isNotBlank() },
                        autoShow = req.optBoolean("auto_show", true)
                    )
                    JSONObject().put("ok", true)
                }

                "desktop_preview_state" -> {
                    val s = ai.antigem.data.pro.DesktopPreviewState.state.value
                    JSONObject()
                        .put("ok", true)
                        .put("active", s.active)
                        .put("visible", s.visible)
                        .put("live_enabled", s.liveEnabled)
                        .put("display", s.display)
                        .put("last_action", s.lastAction)
                        .put("frame_path", s.lastFramePath)
                        .put("element_count", s.elementCount)
                }

                "guard_profile" -> {
                    val requested = req.optString("profile").trim()
                    if (requested.isNotEmpty()) {
                        ai.antigem.data.guard.AntiproGuardEngine.setProfile(
                            ai.antigem.data.guard.CapabilityProfile.fromId(requested)
                        )
                    }
                    val active = ai.antigem.data.guard.AntiproGuardEngine.activeProfile.value
                    JSONObject()
                        .put("ok", true)
                        .put("profile", active.id)
                        .put("label", active.label)
                        .put("pending", ai.antigem.data.guard.PendingApprovalQueue.count())
                }

                "guard_audit" -> {
                    val limit = req.optInt("limit", 20).coerceIn(1, 100)
                    val arr = JSONArray()
                    ai.antigem.data.guard.GuardAuditLog.recent(limit).forEach { r ->
                        arr.put(
                            JSONObject()
                                .put("ts", r.tsMs)
                                .put("request_id", r.requestId)
                                .put("session_id", r.sessionId)
                                .put("profile", r.profile)
                                .put("kind", r.verdictKind)
                                .put("risk", r.riskLevel)
                                .put("summary", r.summary)
                        )
                    }
                    JSONObject().put("ok", true).put("records", arr)
                }

                "guard_eval" -> {
                    val profile = ai.antigem.data.guard.AntiproGuardEngine.activeProfile.value
                    val cmdStr = req.optString("command").trim()
                    val cwd = req.optString("cwd").trim()
                    val inv = ai.antigem.data.guard.ToolInvocation(
                        requestId = reqId.ifBlank { "ipc-${System.currentTimeMillis()}" },
                        sessionId = req.optString("session_id", "ipc"),
                        agentId = owner,
                        profileId = profile,
                        workspaceRoot = req.optString("workspace_root"),
                        tool = ai.antigem.data.guard.ToolKind.ShellExec(cmdStr, cwd)
                    )
                    when (val v = ai.antigem.data.guard.AntiproGuardEngine.evaluate(inv)) {
                        ai.antigem.data.guard.Verdict.Allow -> JSONObject().put("ok", true).put("verdict", "allow")
                        is ai.antigem.data.guard.Verdict.Deny -> JSONObject().put("ok", true).put("verdict", "deny").put("code", v.code).put("reason", v.reason)
                        is ai.antigem.data.guard.Verdict.RequireApproval -> JSONObject().put("ok", true).put("verdict", "require_approval").put("risk", v.riskLevel.label).put("biometric", v.requireBiometric).put("summary", v.summary)
                        is ai.antigem.data.guard.Verdict.EscalateStall -> JSONObject().put("ok", true).put("verdict", "escalate_stall").put("pattern", v.pattern.id).put("suggestion", v.suggestion)
                    }
                }

                "bloodmotion_status" -> {
                    val ctx = appContext ?: return JSONObject().put("ok", false).put("error", "IPC not initialized")
                    val home = ai.antigem.data.local.LocalEnvironmentManager.getHomeDir(ctx)
                    val dir = ai.antigem.data.pro.BloodMotionHelper.defaultInstallDir(home)
                    val binExists = dir.walkTopDown().maxDepth(3).any { it.isFile && it.name == "bloodmotion" && it.canExecute() }
                    val glibc = java.io.File("/lib/ld-linux-aarch64.so.1").exists() ||
                        java.io.File("/lib/aarch64-linux-gnu/libc.so.6").exists()
                    JSONObject()
                        .put("ok", true)
                        .put("version", ai.antigem.data.pro.BloodMotionHelper.VERSION)
                        .put("installed", binExists)
                        .put("install_dir", dir.absolutePath)
                        .put("glibc_available", glibc)
                        .put("mcp_script", ai.antigem.data.pro.BloodMotionHelper.defaultScriptFile(home).absolutePath)
                }

                else -> JSONObject().put("ok", false).put("error", "Unknown cmd: $cmd")
            }
        }.getOrElse {
            JSONObject().put("ok", false).put("error", it.message ?: "invalid request")
        }
        if (reqId.isNotEmpty()) resp.put("req_id", reqId)
        if (cmdName.isNotEmpty() && cmdName != "ping" && cmdName != "status" && cmdName != "recent") {
            val ms = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
            ai.antigem.data.pro.AgentTraceStore.record(
                name = "ipc.$cmdName",
                provider = "ipc",
                toolMs = ms,
                totalMs = ms,
                ok = resp.optBoolean("ok", false)
            )
        }
        return resp
    }

    fun stop() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Throwable) {}
        serverSocket = null
        try { boundLocalSocket?.close() } catch (_: Throwable) {}
        boundLocalSocket = null
    }
}

package ai.antigem.data.ipc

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
 * events and manage file leases over AF_UNIX JSONL without TCP loopback overhead.
 * Runs alongside the standard HTTP MCP bridge (1242/1243/8770) for full compatibility.
 */
object UnixIpcServer {
    private val running = AtomicBoolean(false)
    private val connectedClients = AtomicInteger(0)
    private var serverSocket: LocalServerSocket? = null
    @Volatile var socketPath: String = ""
        private set

    fun isRunning(): Boolean = running.get()
    fun clientCount(): Int = connectedClients.get()

    fun start(context: Context) {
        if (!running.compareAndSet(false, true)) return
        val runDir = File(context.applicationContext.filesDir, "run").apply { mkdirs() }
        val sockFile = File(runDir, "antipro-ipc.sock")
        socketPath = sockFile.absolutePath

        Thread({
            try {
                if (sockFile.exists()) sockFile.delete()
                val localSock = LocalSocket()
                localSock.bind(LocalSocketAddress(sockFile.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                val server = LocalServerSocket(localSock.fileDescriptor)
                serverSocket = server
                // Lock socket permissions to owner only (0600)
                runCatching { sockFile.setReadable(false, false); sockFile.setReadable(true, true) }
                runCatching { sockFile.setWritable(false, false); sockFile.setWritable(true, true) }

                while (running.get()) {
                    val client = runCatching { server.accept() }.getOrNull() ?: break
                    Thread({ handleClient(client) }, "antipro-ipc-client").apply {
                        isDaemon = true
                        start()
                    }
                }
            } catch (_: Throwable) {
                running.set(false)
            }
        }, "antipro-ipc-server").apply {
            isDaemon = true
            start()
        }
    }

    private fun handleClient(client: LocalSocket) {
        connectedClients.incrementAndGet()
        try {
            client.use { sock ->
                val reader = BufferedReader(InputStreamReader(sock.inputStream, Charsets.UTF_8))
                val writer = PrintWriter(sock.outputStream, true)
                var line = reader.readLine()
                while (line != null && running.get()) {
                    val resp = dispatchLine(line)
                    writer.println(resp.toString())
                    line = reader.readLine()
                }
            }
        } catch (_: Throwable) {
            // Client disconnected
        } finally {
            connectedClients.decrementAndGet()
        }
    }

    /** Handles a single JSONL IPC command and returns a JSON response object. */
    private fun dispatchLine(raw: String): JSONObject = runCatching {
        val req = JSONObject(raw)
        val cmd = req.optString("cmd").trim().lowercase()
        val owner = req.optString("owner", "cli")
        when (cmd) {
            "ping", "status" -> JSONObject()
                .put("ok", true)
                .put("running", running.get())
                .put("socket", socketPath)
                .put("clients", connectedClients.get())
                .put("events_total", ProEventBus.totalPublished())
                .put("active_leases", FileLeaseManager.list().size)
                .put("sdk", Build.VERSION.SDK_INT)

            "pub" -> {
                val ev = ProEventBus.publish(
                    topic = req.optString("topic", "general"),
                    payload = req.optString("payload"),
                    source = owner
                )
                JSONObject().put("ok", true).put("seq", ev.seq).put("topic", ev.topic)
            }

            "recent" -> {
                val list = ProEventBus.recent(
                    limit = req.optInt("limit", 15),
                    topicPrefix = req.optString("topic")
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
                JSONObject().put("ok", true).put("events", arr)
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

            else -> JSONObject().put("ok", false).put("error", "Unknown cmd: $cmd")
        }
    }.getOrElse {
        JSONObject().put("ok", false).put("error", it.message ?: "invalid request")
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
    }
}

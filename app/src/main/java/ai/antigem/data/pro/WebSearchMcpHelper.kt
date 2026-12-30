package ai.antigem.data.pro

import java.io.File

/**
 * Generates and auto-registers a tiny, zero-dependency Python 3 stdio MCP server
 * (`~/.agents/mcp/antipro-web-search.py` + `antipro-web-search.json`) that forwards
 * `antipro_web_search(query, max_results)` directly to AntiGem Pro's hardened local
 * Unix domain socket (`web_search` backed by [ai.antigem.data.web.WebSearchManager]).
 *
 * Gives OpenCode, Claude Code, Codex, AGY, and DSH a reliable, zero-API-key local
 * web search tool that bypasses flaky/rate-limited remote search endpoints.
 */
object WebSearchMcpHelper {

    fun defaultScriptFile(homeDir: File): File = File(homeDir, ".agents/mcp/antipro-web-search.py")
    fun defaultConfigFile(homeDir: File): File = File(homeDir, ".agents/mcp/antipro-web-search.json")

    fun buildMcpConfigJson(scriptPath: String): String =
        """{"mcpServers":{"antipro-web-search":{"command":"python3","args":["${scriptPath.replace("\"", "\\\"")}"]}}}"""

    fun buildServerScript(socketPath: String): String {
        val escapedSock = socketPath.replace("\\", "\\\\").replace("\"", "\\\"")
        return """
            #!/usr/bin/env python3
            import json, socket, sys

            SOCK_PATH = "$escapedSock"

            def ipc_search(query, max_results=5):
                req = json.dumps({"cmd": "web_search", "query": query, "max_results": max_results}) + "\n"
                with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as s:
                    s.settimeout(25.0)
                    s.connect(SOCK_PATH)
                    s.sendall(req.encode("utf-8"))
                    chunks = []
                    while True:
                        data = s.recv(8192)
                        if not data:
                            break
                        chunks.append(data)
                        if b"\n" in data:
                            break
                raw = b"".join(chunks).decode("utf-8", errors="replace").splitlines()[0]
                return json.loads(raw)

            def respond(req_id, result=None, error=None):
                msg = {"jsonrpc": "2.0", "id": req_id}
                if error is not None:
                    msg["error"] = error
                else:
                    msg["result"] = result
                sys.stdout.write(json.dumps(msg) + "\n")
                sys.stdout.flush()

            for line in sys.stdin:
                line = line.strip()
                if not line:
                    continue
                try:
                    req = json.loads(line)
                except Exception:
                    continue
                method = req.get("method")
                req_id = req.get("id")
                if method == "initialize":
                    respond(req_id, {
                        "protocolVersion": "2024-11-05",
                        "capabilities": {"tools": {}},
                        "serverInfo": {"name": "antipro-web-search", "version": "1.0.0"}
                    })
                elif method == "tools/list":
                    respond(req_id, {
                        "tools": [{
                            "name": "antipro_web_search",
                            "description": "Zero-key web search via AntiGem Pro (DuckDuckGo HTML + Lite fallback).",
                            "inputSchema": {
                                "type": "object",
                                "properties": {
                                    "query": {"type": "string"},
                                    "max_results": {"type": "integer", "minimum": 1, "maximum": 10}
                                },
                                "required": ["query"]
                            }
                        }]
                    })
                elif method == "tools/call":
                    params = req.get("params") or {}
                    args = params.get("arguments") or {}
                    q = str(args.get("query", "")).strip()
                    n = int(args.get("max_results", 5) or 5)
                    try:
                        res = ipc_search(q, max(1, min(10, n)))
                        text = json.dumps(res, ensure_ascii=False)
                        respond(req_id, {"content": [{"type": "text", "text": text}], "isError": not res.get("ok", False)})
                    except Exception as e:
                        respond(req_id, {"content": [{"type": "text", "text": str(e)}], "isError": True})
        """.trimIndent() + "\n"
    }

    fun ensureInstalled(homeDir: File, socketPath: String): Boolean = runCatching {
        val script = defaultScriptFile(homeDir)
        val cfg = defaultConfigFile(homeDir)
        script.parentFile?.mkdirs()
        script.writeText(buildServerScript(socketPath))
        script.setReadable(true, true)
        script.setExecutable(true, true)
        val cfgContent = buildMcpConfigJson(script.absolutePath)
        val tmp = File(cfg.parentFile, "${cfg.name}.tmp")
        tmp.writeText(cfgContent)
        if (!tmp.renameTo(cfg)) {
            cfg.writeText(cfgContent)
            tmp.delete()
        }
        true
    }.getOrDefault(false)
}

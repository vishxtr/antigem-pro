package ai.antigem.data.pro

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Generates and auto-registers a zero-dependency Python 3 stdio MCP server
 * (`~/.agents/mcp/antipro-web-search.py` + `antipro-web-search.json`) AND merges it
 * directly into OpenCode's `~/.config/opencode/opencode.json`.
 *
 * Exposes two 100% free, zero-API-key tools to OpenCode, Claude Code, Codex, AGY, and DSH:
 * - `antipro_web_search(query, max_results)`: local Unix IPC first, direct DDG Lite + Wikipedia fallback.
 * - `antipro_web_fetch(url, max_chars)`: direct HTML-to-text stripper, free Jina Reader fallback.
 */
object WebSearchMcpHelper {

    fun defaultScriptFile(homeDir: File): File = File(homeDir, ".agents/mcp/antipro-web-search.py")
    fun defaultConfigFile(homeDir: File): File = File(homeDir, ".agents/mcp/antipro-web-search.json")
    fun openCodeConfigFile(homeDir: File): File = File(homeDir, ".config/opencode/opencode.json")

    fun buildMcpConfigJson(scriptPath: String): String =
        """{"mcpServers":{"antipro-web-search":{"command":"python3","args":["${scriptPath.replace("\"", "\\\"")}"]}}}"""

    /**
     * Safely merges our local free MCP server into OpenCode's `opencode.json`, preserving all
     * existing user keys/providers/models/MCP servers. Also sets `permission.websearch = "deny"`
     * when unset so OpenCode stops calling paid remote search endpoints and uses
     * `antipro-web-search` instead.
     */
    fun mergeOpenCodeConfig(existingJson: String, scriptPath: String): String {
        val root = runCatching {
            val trimmed = existingJson.trim()
            if (trimmed.startsWith("{")) JSONObject(trimmed) else JSONObject()
        }.getOrElse { JSONObject() }

        val mcp = root.optJSONObject("mcp") ?: JSONObject().also { root.put("mcp", it) }
        val server = JSONObject()
            .put("type", "local")
            .put("command", JSONArray().put("python3").put(scriptPath))
            .put("enabled", true)
        mcp.put("antipro-web-search", server)

        val perm = root.optJSONObject("permission") ?: JSONObject().also { root.put("permission", it) }
        if (!perm.has("websearch")) {
            perm.put("websearch", "deny")
        }
        return root.toString(2) + "\n"
    }

    /** Pure-Kotlin fallback merger used in JVM unit tests when Android `org.json` is a stub. */
    internal fun mergeOpenCodeConfigText(existingJson: String, scriptPath: String): String {
        val escaped = scriptPath.replace("\\", "\\\\").replace("\"", "\\\"")
        val entry = "\"antipro-web-search\":{\"type\":\"local\",\"command\":[\"python3\",\"$escaped\"],\"enabled\":true}"
        val trimmed = existingJson.trim()
        if (trimmed.isEmpty() || trimmed == "{}") {
            return "{\"mcp\":{$entry},\"permission\":{\"websearch\":\"deny\"}}\n"
        }
        return runCatching {
            val merged = mergeOpenCodeConfig(trimmed, scriptPath)
            if (merged.contains("antipro-web-search")) merged else error("stub")
        }.getOrElse {
            if (trimmed.contains("antipro-web-search")) trimmed
            else "{\"mcp\":{$entry},\"permission\":{\"websearch\":\"deny\"}}\n"
        }
    }

    fun buildServerScript(socketPath: String): String {
        val escapedSock = socketPath.replace("\\", "\\\\").replace("\"", "\\\"")
        return """
            #!/usr/bin/env python3
            import html, json, re, socket, sys, urllib.parse, urllib.request

            SOCK_PATH = "$escapedSock"
            UA = "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36"

            def http_get(url, timeout=6.0, extra_headers=None):
                hdrs = {"User-Agent": UA, "Accept-Language": "en-US,en;q=0.9"}
                if extra_headers:
                    hdrs.update(extra_headers)
                req = urllib.request.Request(url, headers=hdrs)
                with urllib.request.urlopen(req, timeout=timeout) as r:
                    return r.read(262144).decode("utf-8", errors="replace")

            def strip_html(raw, max_chars=6000):
                s = re.sub(r"(?is)<!--.*?-->", " ", raw)
                s = re.sub(r"(?is)<(script|style|noscript|svg|nav|footer|header)\b[^>]*>.*?</\1>", " ", s)
                s = re.sub(r"(?i)<br\s*/?>", "\n", s)
                s = re.sub(r"(?i)</?(p|div|li|tr|h[1-6]|section|article|main|pre|blockquote)\b[^>]*>", "\n", s)
                s = re.sub(r"<[^>]+>", " ", s)
                s = html.unescape(s)
                s = re.sub(r"[ \t]+", " ", s)
                s = re.sub(r"\n{2,}", "\n", s).strip()
                return s[:max_chars]

            def ipc_search(query, max_results=5):
                req = json.dumps({"cmd": "web_search", "query": query, "max_results": max_results}) + "\n"
                with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as s:
                    s.settimeout(12.0)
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

            def direct_search(query, max_results=6):
                q = urllib.parse.quote_plus(query)
                results = []
                seen = set()
                errs = []
                try:
                    body = http_get("https://lite.duckduckgo.com/lite/?q=" + q, timeout=5.0)
                    # DDG Lite uses single OR double quotes on href/class depending on edge node
                    pat = re.compile(r'(?is)<a[^>]*href=["\x27]([^"\x27]+)["\x27][^>]*class=["\x27][^"\x27]*result-link[^"\x27]*["\x27][^>]*>(.*?)</a>|<a[^>]*class=["\x27][^"\x27]*result-link[^"\x27]*["\x27][^>]*href=["\x27]([^"\x27]+)["\x27][^>]*>(.*?)</a>')
                    for m in pat.finditer(body):
                        href = html.unescape((m.group(1) or m.group(3) or "")).strip()
                        raw_title = m.group(2) or m.group(4) or ""
                        if "uddg=" in href:
                            href = urllib.parse.unquote(href.split("uddg=", 1)[1].split("&", 1)[0])
                        elif href.startswith("//"):
                            href = "https:" + href
                        if not href.startswith(("http://", "https://")) or href in seen:
                            continue
                        title = strip_html(raw_title, 160).replace("\n", " ").strip()
                        if title:
                            seen.add(href)
                            results.append({"title": title, "url": href, "source": "ddg"})
                            if len(results) >= max_results:
                                break
                except Exception as e:
                    errs.append(f"ddg:{type(e).__name__}:{str(e)[:80]}")
                if len(results) < max_results:
                    try:
                        raw_w = http_get(
                            "https://en.wikipedia.org/w/api.php?action=opensearch&search=" + q + "&limit=3&format=json",
                            timeout=5.0,
                            extra_headers={"Accept": "application/json", "User-Agent": "AntiGemPro/1.0 (https://github.com/vishxtr/antigem-pro)"},
                        )
                        w = json.loads(raw_w)
                        if isinstance(w, list) and len(w) >= 4:
                            for t, u in zip(w[1], w[3]):
                                if u not in seen:
                                    seen.add(u)
                                    results.append({"title": t, "url": u, "source": "wikipedia"})
                                    if len(results) >= max_results:
                                        break
                    except Exception as e:
                        errs.append(f"wiki:{type(e).__name__}:{str(e)[:80]}")
                out = {"ok": len(results) > 0, "results": results, "source": "direct_free"}
                if not results and errs:
                    out["errors"] = errs
                return out

            def free_fetch(url, max_chars=6000):
                try:
                    raw = http_get(url, timeout=7.0)
                    text = strip_html(raw, max_chars)
                    if len(text) >= 160:
                        return {"ok": True, "url": url, "content": text, "source": "direct"}
                except Exception:
                    text = ""
                try:
                    j = http_get("https://r.jina.ai/" + url, timeout=10.0)
                    if j.strip():
                        return {"ok": True, "url": url, "content": j[:max_chars], "source": "jina"}
                except Exception:
                    pass
                return {"ok": bool(text), "url": url, "content": text, "source": "direct_partial"}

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
                        "serverInfo": {"name": "antipro-web-search", "version": "2.0.0"}
                    })
                elif method == "tools/list":
                    respond(req_id, {
                        "tools": [
                            {
                                "name": "antipro_web_search",
                                "description": "100% free zero-key web search (IPC -> DuckDuckGo Lite + Wikipedia fallback). Use instead of paid websearch.",
                                "inputSchema": {
                                    "type": "object",
                                    "properties": {
                                        "query": {"type": "string"},
                                        "max_results": {"type": "integer", "minimum": 1, "maximum": 10}
                                    },
                                    "required": ["query"]
                                }
                            },
                            {
                                "name": "antipro_web_fetch",
                                "description": "100% free URL-to-text reader (direct HTML strip -> Jina Reader fallback for JS pages).",
                                "inputSchema": {
                                    "type": "object",
                                    "properties": {
                                        "url": {"type": "string"},
                                        "max_chars": {"type": "integer", "minimum": 200, "maximum": 30000}
                                    },
                                    "required": ["url"]
                                }
                            }
                        ]
                    })
                elif method == "tools/call":
                    params = req.get("params") or {}
                    tname = params.get("name", "antipro_web_search")
                    args = params.get("arguments") or {}
                    if tname == "antipro_web_fetch":
                        url = str(args.get("url", "")).strip()
                        mc = max(200, min(30000, int(args.get("max_chars", 6000) or 6000)))
                        res = free_fetch(url, mc)
                        respond(req_id, {"content": [{"type": "text", "text": json.dumps(res, ensure_ascii=False)}], "isError": not res.get("ok", False)})
                    else:
                        q = str(args.get("query", "")).strip()
                        n = max(1, min(10, int(args.get("max_results", 6) or 6)))
                        try:
                            res = ipc_search(q, n)
                            if not res.get("ok"):
                                res = direct_search(q, n)
                        except Exception:
                            res = direct_search(q, n)
                        respond(req_id, {"content": [{"type": "text", "text": json.dumps(res, ensure_ascii=False)}], "isError": not res.get("ok", False)})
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

        // Auto-register into OpenCode's ~/.config/opencode/opencode.json so OpenCode uses free search immediately.
        val ocFile = openCodeConfigFile(homeDir)
        ocFile.parentFile?.mkdirs()
        val existing = if (ocFile.isFile) runCatching { ocFile.readText(Charsets.UTF_8) }.getOrDefault("") else ""
        val merged = mergeOpenCodeConfigText(existing, script.absolutePath)
        val ocTmp = File(ocFile.parentFile, "${ocFile.name}.tmp")
        ocTmp.writeText(merged, Charsets.UTF_8)
        if (!ocTmp.renameTo(ocFile)) {
            ocFile.writeText(merged, Charsets.UTF_8)
            ocTmp.delete()
        }
        true
    }.getOrDefault(false)
}

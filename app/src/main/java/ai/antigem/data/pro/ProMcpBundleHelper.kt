package ai.antigem.data.pro

import java.io.File

/**
 * Generates and auto-registers three zero-dependency Python 3 stdio MCP servers into
 * BOTH `~/.agents/mcp/<name>.json` AND OpenCode's `~/.config/opencode/opencode.json`:
 *
 * - `antipro-memory`: bi-temporal facts & bug-fix recall (`memory_search`, `memory_put`, `fix_record`, `fix_find`)
 * - `antipro-code`: fast symbol/outline/tree code intelligence (`code_tree`, `code_outline`, `code_find_symbol`)
 * - `antipro-docs`: local document-to-Markdown (`doc_to_markdown` with `markitdown` + pure-stdlib fallback)
 *
 * Uses pure-Kotlin safe JSON merging when Android `org.json` is stubbed in JVM unit tests.
 */
object ProMcpBundleHelper {

    data class BundleSpec(
        val name: String,
        val scriptFileName: String,
        val scriptBody: String
    )

    fun memoryScript(homePath: String): String {
        val esc = homePath.replace("\\", "\\\\").replace("\"", "\\\"")
        return """
            #!/usr/bin/env python3
            import json, os, sys, time, uuid

            MEM_DIR = os.path.join("$esc", ".agents", "memory")
            GRAPH = os.path.join(MEM_DIR, "temporal-graph.tsv")
            FIXES = os.path.join(MEM_DIR, "fix-memory.tsv")

            def clean(s, n=500):
                return str(s or "").replace("\t", " ").replace("\n", " ").replace("\r", " ").strip()[:n]

            def load_tsv(path):
                if not os.path.isfile(path):
                    return []
                rows = []
                with open(path, "r", encoding="utf-8", errors="replace") as f:
                    for line in f:
                        line = line.rstrip("\n")
                        if line:
                            rows.append(line.split("\t"))
                return rows

            def save_tsv(path, rows):
                os.makedirs(MEM_DIR, exist_ok=True)
                tmp = path + ".tmp"
                with open(tmp, "w", encoding="utf-8") as f:
                    for r in rows:
                        f.write("\t".join(r) + "\n")
                os.replace(tmp, path)

            def handle_call(name, args):
                now = str(int(time.time() * 1000))
                if name == "memory_put":
                    ent = clean(args.get("entity"), 80)
                    rel = clean(args.get("relation"), 60).lower()
                    val = clean(args.get("value"), 500)
                    if not ent or not rel or not val:
                        return "error: entity, relation, and value required"
                    rows = [r for r in load_tsv(GRAPH) if len(r) >= 8]
                    for r in rows:
                        if r[5] == "" and r[1].lower() == ent.lower() and r[2] == rel:
                            if r[3] == val:
                                return f"unchanged: {ent}.{rel} = {val}"
                            r[5] = now
                    rows.append(["e_" + uuid.uuid4().hex[:10], ent, rel, val, now, "", "opencode", "1.0"])
                    save_tsv(GRAPH, rows[-600:])
                    return f"saved: {ent}.{rel} = {val}"
                if name == "memory_search":
                    q = clean(args.get("query"), 120).lower().split()
                    rows = [r for r in load_tsv(GRAPH) if len(r) >= 8 and r[5] == ""]
                    if q:
                        rows = [r for r in rows if any(t in (r[1] + " " + r[2] + " " + r[3]).lower() for t in q)]
                    rows.sort(key=lambda r: int(r[4]) if r[4].isdigit() else 0, reverse=True)
                    return "\n".join(f"- {r[1]}.{r[2]} = {r[3]}" for r in rows[:12]) or "no matching facts"
                if name == "fix_record":
                    sym = clean(args.get("symptom"), 300)
                    cause = clean(args.get("root_cause"), 300)
                    fix = clean(args.get("fix"), 500)
                    tags = clean(args.get("tags"), 120).lower()
                    if not sym or not fix:
                        return "error: symptom and fix required"
                    rows = [r for r in load_tsv(FIXES) if len(r) >= 6]
                    rows.append(["fx_" + uuid.uuid4().hex[:10], sym, cause, fix, tags, now])
                    save_tsv(FIXES, rows[-300:])
                    return f"recorded fix for: {sym}"
                if name == "fix_find":
                    q = [t for t in clean(args.get("query"), 120).lower().split() if len(t) >= 2]
                    rows = [r for r in load_tsv(FIXES) if len(r) >= 6]
                    scored = []
                    for r in rows:
                        hay = " ".join(r[1:5]).lower()
                        hits = sum(1 for t in q if t in hay) if q else 1
                        if hits > 0:
                            scored.append((hits, int(r[5]) if r[5].isdigit() else 0, r))
                    scored.sort(key=lambda x: (x[0], x[1]), reverse=True)
                    return "\n".join(f"- [{r[1]}] cause: {r[2]} | fix: {r[3]}" for _, _, r in scored[:6]) or "no matching fixes"
                return f"unknown tool: {name}"

            TOOLS = [
                {"name": "memory_put", "description": "Store a bi-temporal fact (auto-supersedes old value).", "inputSchema": {"type": "object", "properties": {"entity": {"type": "string"}, "relation": {"type": "string"}, "value": {"type": "string"}}, "required": ["entity", "relation", "value"]}},
                {"name": "memory_search", "description": "Search active facts in shared local memory.", "inputSchema": {"type": "object", "properties": {"query": {"type": "string"}}}},
                {"name": "fix_record", "description": "Save a bug symptom -> root cause -> fix entry.", "inputSchema": {"type": "object", "properties": {"symptom": {"type": "string"}, "root_cause": {"type": "string"}, "fix": {"type": "string"}, "tags": {"type": "string"}}, "required": ["symptom", "fix"]}},
                {"name": "fix_find", "description": "Find previously solved bugs and fixes.", "inputSchema": {"type": "object", "properties": {"query": {"type": "string"}}, "required": ["query"]}}
            ]

            for line in sys.stdin:
                line = line.strip()
                if not line:
                    continue
                try:
                    msg = json.loads(line)
                except Exception:
                    continue
                mid = msg.get("id")
                method = msg.get("method", "")
                if method == "initialize":
                    resp = {"jsonrpc": "2.0", "id": mid, "result": {"protocolVersion": "2024-11-05", "capabilities": {"tools": {}}, "serverInfo": {"name": "antipro-memory", "version": "1.0.0"}}}
                elif method == "tools/list":
                    resp = {"jsonrpc": "2.0", "id": mid, "result": {"tools": TOOLS}}
                elif method == "tools/call":
                    p = msg.get("params") or {}
                    txt = handle_call(p.get("name", ""), p.get("arguments") or {})
                    resp = {"jsonrpc": "2.0", "id": mid, "result": {"content": [{"type": "text", "text": txt}]}}
                elif mid is not None:
                    resp = {"jsonrpc": "2.0", "id": mid, "result": {}}
                else:
                    continue
                sys.stdout.write(json.dumps(resp) + "\n")
                sys.stdout.flush()
        """.trimIndent() + "\n"
    }

    fun codeScript(): String = """
        #!/usr/bin/env python3
        import json, os, re, sys

        EXTS = {".kt", ".java", ".rs", ".py", ".ts", ".tsx", ".js", ".jsx", ".go", ".c", ".cpp", ".h"}
        SKIP_DIRS = {".git", "node_modules", "build", "target", ".gradle", "__pycache__", "dist"}
        SYM_RE = re.compile(r"^\s*(?:pub\s+|export\s+|private\s+|internal\s+|override\s+|suspend\s+|async\s+)*(?:class|interface|object|struct|enum|trait|fn|fun|def|function|const\s+\w+\s*=)\s+([A-Za-z_][A-Za-z0-9_]*)")

        def walk_files(root, max_files=200):
            out = []
            for dp, dns, fns in os.walk(root):
                dns[:] = sorted(d for d in dns if d not in SKIP_DIRS and not d.startswith("."))
                for fn in sorted(fns):
                    if os.path.splitext(fn)[1].lower() in EXTS:
                        out.append(os.path.join(dp, fn))
                        if len(out) >= max_files:
                            return out
            return out

        def outline_file(path, max_syms=60):
            syms = []
            try:
                with open(path, "r", encoding="utf-8", errors="replace") as f:
                    for idx, line in enumerate(f, 1):
                        m = SYM_RE.match(line)
                        if m:
                            syms.append(f"L{idx}: {m.group(1)} | {line.strip()[:80]}")
                            if len(syms) >= max_syms:
                                break
            except Exception as e:
                return f"error: {e}"
            return "\n".join(syms) or "no symbols found"

        def handle_call(name, args):
            root = os.path.expanduser(args.get("path") or args.get("root") or ".")
            if name == "code_tree":
                files = walk_files(root, int(args.get("max_files") or 120))
                return "\n".join(os.path.relpath(p, root) for p in files) or "no source files"
            if name == "code_outline":
                return outline_file(root, int(args.get("max_symbols") or 60))
            if name == "code_find_symbol":
                q = str(args.get("symbol") or "").strip().lower()
                if not q:
                    return "error: symbol required"
                hits = []
                for p in walk_files(root, 250):
                    try:
                        with open(p, "r", encoding="utf-8", errors="replace") as f:
                            for idx, line in enumerate(f, 1):
                                m = SYM_RE.match(line)
                                if m and q in m.group(1).lower():
                                    hits.append(f"{os.path.relpath(p, root)}:{idx}: {line.strip()[:90]}")
                                    if len(hits) >= 25:
                                        return "\n".join(hits)
                    except Exception:
                        continue
                return "\n".join(hits) or f"symbol not found: {q}"
            return f"unknown tool: {name}"

        TOOLS = [
            {"name": "code_tree", "description": "List source files in a repo (skips build/.git/target).", "inputSchema": {"type": "object", "properties": {"root": {"type": "string"}, "max_files": {"type": "integer"}}}},
            {"name": "code_outline", "description": "Extract compact symbol outline of a single file.", "inputSchema": {"type": "object", "properties": {"path": {"type": "string"}, "max_symbols": {"type": "integer"}}, "required": ["path"]}},
            {"name": "code_find_symbol", "description": "Find class/fn/fun/def declarations matching a name across a repo.", "inputSchema": {"type": "object", "properties": {"root": {"type": "string"}, "symbol": {"type": "string"}}, "required": ["symbol"]}}
        ]

        for line in sys.stdin:
            line = line.strip()
            if not line:
                continue
            try:
                msg = json.loads(line)
            except Exception:
                continue
            mid = msg.get("id")
            method = msg.get("method", "")
            if method == "initialize":
                resp = {"jsonrpc": "2.0", "id": mid, "result": {"protocolVersion": "2024-11-05", "capabilities": {"tools": {}}, "serverInfo": {"name": "antipro-code", "version": "1.0.0"}}}
            elif method == "tools/list":
                resp = {"jsonrpc": "2.0", "id": mid, "result": {"tools": TOOLS}}
            elif method == "tools/call":
                p = msg.get("params") or {}
                txt = handle_call(p.get("name", ""), p.get("arguments") or {})
                resp = {"jsonrpc": "2.0", "id": mid, "result": {"content": [{"type": "text", "text": txt}]}}
            elif mid is not None:
                resp = {"jsonrpc": "2.0", "id": mid, "result": {}}
            else:
                continue
            sys.stdout.write(json.dumps(resp) + "\n")
            sys.stdout.flush()
    """.trimIndent() + "\n"

    fun docsScript(): String = """
        #!/usr/bin/env python3
        import csv, html, json, os, re, sys, zipfile
        import xml.etree.ElementTree as ET

        def convert_to_md(path, max_chars=12000):
            p = os.path.expanduser(path)
            if not os.path.isfile(p):
                return f"error: file not found: {p}"
            ext = os.path.splitext(p)[1].lower()
            try:
                # Prefer markitdown when user has installed it
                import markitdown  # type: ignore
                md = markitdown.MarkItDown().convert(p)
                return str(md.text_content)[:max_chars]
            except Exception:
                pass
            try:
                if ext in (".md", ".txt", ".json", ".yaml", ".yml", ".log"):
                    with open(p, "r", encoding="utf-8", errors="replace") as f:
                        return f.read(max_chars)
                if ext in (".html", ".htm"):
                    with open(p, "r", encoding="utf-8", errors="replace") as f:
                        raw = f.read(262144)
                    raw = re.sub(r"(?is)<(script|style|noscript)[^>]*>.*?</\1>", " ", raw)
                    raw = re.sub(r"(?i)</?(p|div|li|tr|h[1-6]|br)[^>]*>", "\n", raw)
                    raw = html.unescape(re.sub(r"<[^>]+>", " ", raw))
                    return re.sub(r"\n{2,}", "\n", re.sub(r"[ \t]+", " ", raw)).strip()[:max_chars]
                if ext in (".csv", ".tsv"):
                    delim = "\t" if ext == ".tsv" else ","
                    out = []
                    with open(p, "r", encoding="utf-8", errors="replace") as f:
                        for i, row in enumerate(csv.reader(f, delimiter=delim)):
                            out.append("| " + " | ".join(c.strip() for c in row) + " |")
                            if i == 0:
                                out.append("| " + " | ".join("---" for _ in row) + " |")
                            if i >= 120:
                                break
                    return "\n".join(out)[:max_chars]
                if ext == ".docx":
                    with zipfile.ZipFile(p) as z:
                        data = z.read("word/document.xml")
                    root = ET.fromstring(data)
                    texts = [el.text for el in root.iter() if el.tag.endswith("}t") and el.text]
                    return " ".join(texts)[:max_chars]
                with open(p, "rb") as f:
                    raw = f.read(max_chars * 2)
                return raw.decode("utf-8", errors="replace")[:max_chars]
            except Exception as e:
                return f"error converting {ext}: {e}"

        TOOLS = [
            {"name": "doc_to_markdown", "description": "Convert local PDF/DOCX/XLSX/CSV/HTML/TXT to compact Markdown (markitdown or stdlib fallback).", "inputSchema": {"type": "object", "properties": {"path": {"type": "string"}, "max_chars": {"type": "integer"}}, "required": ["path"]}}
        ]

        for line in sys.stdin:
            line = line.strip()
            if not line:
                continue
            try:
                msg = json.loads(line)
            except Exception:
                continue
            mid = msg.get("id")
            method = msg.get("method", "")
            if method == "initialize":
                resp = {"jsonrpc": "2.0", "id": mid, "result": {"protocolVersion": "2024-11-05", "capabilities": {"tools": {}}, "serverInfo": {"name": "antipro-docs", "version": "1.0.0"}}}
            elif method == "tools/list":
                resp = {"jsonrpc": "2.0", "id": mid, "result": {"tools": TOOLS}}
            elif method == "tools/call":
                p = msg.get("params") or {}
                a = p.get("arguments") or {}
                txt = convert_to_md(a.get("path", ""), int(a.get("max_chars") or 12000))
                resp = {"jsonrpc": "2.0", "id": mid, "result": {"content": [{"type": "text", "text": txt}]}}
            elif mid is not None:
                resp = {"jsonrpc": "2.0", "id": mid, "result": {}}
            else:
                continue
            sys.stdout.write(json.dumps(resp) + "\n")
            sys.stdout.flush()
    """.trimIndent() + "\n"

    fun specs(homeDir: File): List<BundleSpec> = listOf(
        BundleSpec("antipro-memory", "antipro-memory.py", memoryScript(homeDir.absolutePath)),
        BundleSpec("antipro-code", "antipro-code.py", codeScript()),
        BundleSpec("antipro-docs", "antipro-docs.py", docsScript())
    )

    fun ensureInstalled(homeDir: File): List<File> {
        val mcpDir = File(homeDir, ".agents/mcp").apply { mkdirs() }
        val installed = ArrayList<File>()
        val openCodeEntries = ArrayList<Pair<String, String>>()

        for (spec in specs(homeDir)) {
            val script = File(mcpDir, spec.scriptFileName)
            script.writeText(spec.scriptBody, Charsets.UTF_8)
            runCatching { script.setExecutable(true, true) }

            val cfg = File(mcpDir, "${spec.name}.json")
            val escPath = script.absolutePath.replace("\\", "\\\\").replace("\"", "\\\"")
            cfg.writeText(
                """{"mcpServers":{"${spec.name}":{"command":"python3","args":["$escPath"]}}}""" + "\n",
                Charsets.UTF_8
            )
            installed.add(script)
            openCodeEntries.add(spec.name to script.absolutePath)
        }

        runCatching {
            val ocFile = WebSearchMcpHelper.openCodeConfigFile(homeDir)
            ocFile.parentFile?.mkdirs()
            val existing = if (ocFile.isFile) ocFile.readText(Charsets.UTF_8) else ""
            ocFile.writeText(mergeMultipleOpenCodeMcps(existing, openCodeEntries), Charsets.UTF_8)
        }
        return installed
    }

    /** Pure-Kotlin JSON object merger safe even when Android `org.json` is stubbed in JVM tests. */
    fun mergeMultipleOpenCodeMcps(existingJson: String, entries: List<Pair<String, String>>): String {
        fun esc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")
        val base = existingJson.trim()
        val missing = entries.filter { (name, _) -> !base.contains("\"$name\"") }
        if (missing.isEmpty() && base.isNotEmpty()) return base + if (base.endsWith("\n")) "" else "\n"

        val additions = missing.joinToString(",") { (name, path) ->
            """"$name":{"type":"local","command":["python3","${esc(path)}"],"enabled":true}"""
        }
        if (base.isEmpty() || base == "{}") {
            return """{"mcp":{$additions},"permission":{"websearch":"deny"}}""" + "\n"
        }
        val mcpIdx = base.indexOf("\"mcp\"")
        if (mcpIdx >= 0) {
            val braceIdx = base.indexOf('{', mcpIdx + 5)
            if (braceIdx >= 0) {
                val after = base.substring(braceIdx + 1).trimStart()
                val sep = if (after.startsWith("}")) "" else ","
                return base.substring(0, braceIdx + 1) + additions + sep + base.substring(braceIdx + 1) +
                    if (base.endsWith("\n")) "" else "\n"
            }
        }
        val lastBrace = base.lastIndexOf('}')
        if (lastBrace > 0) {
            val prefix = base.substring(0, lastBrace).trimEnd()
            val sep = if (prefix.endsWith("{")) "" else ","
            return "$prefix$sep\"mcp\":{$additions}}\n"
        }
        return """{"mcp":{$additions},"permission":{"websearch":"deny"}}""" + "\n"
    }
}

package ai.antigem.data.pro

import java.io.File

/**
 * Generates and globally registers the on-demand **BloodMotion v0.6.0** HTML-to-video MCP server
 * (`~/.agents/mcp/antipro-bloodmotion.py` + `antipro-bloodmotion.json` + `~/.config/opencode/opencode.json`)
 * and concise routing skill (`~/.agents/skills/bloodmotion/SKILL.md`).
 *
 * Keeps the AntiGem Pro APK lean (~79 MB, well under GitHub's 100 MB limit): the 46.25 MB
 * `bloodmotion-0.6.0-linux-arm64.tar.gz` (Ubuntu/glibc `arm64`, Apache 2.0) is downloaded ONLY
 * on demand into `~/.agents/tools/bloodmotion/` with strict `SHA256SUMS` verification.
 *
 * Exposes 4 MCP tools globally for all agents (OpenCode, Claude Code, Codex, AGY, DSH, Jarvis):
 * - `bloodmotion_status`: binary presence, glibc/Ubuntu runtime check, exact install command
 * - `bloodmotion_install`: on-demand HTTPS download + SHA-256 verification + extract
 * - `bloodmotion_check(target)`: runs `bloodmotion check <target>`
 * - `bloodmotion_render(input_path, output_path, extra_args)`: headless HTML/SVG/JS -> MP4 render
 *   and emits `media.render.done` on `ProEventBus` via `UnixIpcServer` on success.
 */
object BloodMotionHelper {

    const val VERSION = "0.6.0"
    const val ASSET_ARM64 = "bloodmotion-$VERSION-linux-arm64.tar.gz"
    const val DOWNLOAD_URL = "https://github.com/bikinmotion/bloodmotion/releases/download/v$VERSION/$ASSET_ARM64"
    const val SHA256SUMS_URL = "https://github.com/bikinmotion/bloodmotion/releases/download/v$VERSION/SHA256SUMS"

    fun defaultScriptFile(homeDir: File): File = File(homeDir, ".agents/mcp/antipro-bloodmotion.py")
    fun defaultConfigFile(homeDir: File): File = File(homeDir, ".agents/mcp/antipro-bloodmotion.json")
    fun defaultSkillFile(homeDir: File): File = File(homeDir, ".agents/skills/bloodmotion/SKILL.md")
    fun defaultInstallDir(homeDir: File): File = File(homeDir, ".agents/tools/bloodmotion")

    fun buildRoutingSkill(): String = """
        ---
        name: bloodmotion
        description: Render HTML/CSS/SVG/Canvas/JS animations to MP4 video without launching Chromium using BloodMotion v0.6.0 (Ubuntu/glibc arm64, on-demand install).
        ---

        # BloodMotion HTML-to-Video Engine (v$VERSION)

        Use `antipro-bloodmotion` when asked to convert HTML/CSS/SVG/JS compositions into video:
        1. Call `bloodmotion_status` first to verify whether the binary is installed and whether a glibc/Ubuntu runtime (`/lib/ld-linux-aarch64.so.1`) is available.
        2. If missing and glibc is present, call `bloodmotion_install` (downloads `46.25 MB` from official GitHub releases and verifies `SHA256SUMS`).
        3. Validate the composition with `bloodmotion_check(target=...)`, then render with `bloodmotion_render(input_path=..., output_path=...)`.
        4. Plain Android/Termux uses Bionic libc — if `glibc_available` is `false`, run it inside AntiGem's Ubuntu chroot/proot environment.
    """.trimIndent() + "\n"

    fun buildServerScript(socketPath: String = ""): String {
        val escapedSock = socketPath.replace("\\", "\\\\").replace("\"", "\\\"")
        return """
        #!/usr/bin/env python3
        import hashlib, json, os, platform, shlex, shutil, socket, subprocess, sys, tarfile, urllib.request

        VERSION = "$VERSION"
        ASSET = "$ASSET_ARM64"
        DOWNLOAD_URL = "$DOWNLOAD_URL"
        SHA256SUMS_URL = "$SHA256SUMS_URL"
        HOME = os.environ.get("HOME", os.path.expanduser("~"))
        INSTALL_DIR = os.path.join(HOME, ".agents", "tools", "bloodmotion")
        SOCK_PATH = os.environ.get("ANTIPRO_IPC_SOCK", "$escapedSock")

        def find_binary():
            on_path = shutil.which("bloodmotion")
            if on_path:
                return on_path
            for root, _dirs, files in os.walk(INSTALL_DIR) if os.path.isdir(INSTALL_DIR) else []:
                if "bloodmotion" in files:
                    p = os.path.join(root, "bloodmotion")
                    if os.access(p, os.X_OK):
                        return p
            return ""

        def has_glibc_arm64():
            return os.path.exists("/lib/ld-linux-aarch64.so.1") or os.path.exists("/lib/aarch64-linux-gnu/libc.so.6")

        def notify_event(topic, payload):
            if not SOCK_PATH or not os.path.exists(SOCK_PATH):
                return
            try:
                req = json.dumps({"cmd": "pub", "topic": topic, "payload": str(payload)[:240], "source": "bloodmotion"}) + "\n"
                with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as s:
                    s.settimeout(1.0)
                    s.connect(SOCK_PATH)
                    s.sendall(req.encode("utf-8"))
            except Exception:
                pass

        def status():
            bin_path = find_binary()
            arch = platform.machine().lower()
            glibc = has_glibc_arm64()
            return {
                "ok": True,
                "version": VERSION,
                "installed": bool(bin_path),
                "binary_path": bin_path,
                "install_dir": INSTALL_DIR,
                "arch": arch,
                "arch_supported": arch in ("aarch64", "arm64"),
                "glibc_available": glibc,
                "asset": ASSET,
                "download_url": DOWNLOAD_URL,
                "note": "Ready" if (bin_path and glibc) else (
                    "Binary requires Ubuntu/glibc arm64 (/lib/ld-linux-aarch64.so.1). Run inside AntiGem's Ubuntu chroot/proot."
                    if not glibc else "Call bloodmotion_install to download on demand (46.25 MB, SHA-256 verified)."
                ),
            }

        def install():
            arch = platform.machine().lower()
            if arch not in ("aarch64", "arm64"):
                return {"ok": False, "error": f"unsupported_arch:{arch} (need arm64/aarch64)"}
            os.makedirs(INSTALL_DIR, exist_ok=True)
            sums_path = os.path.join(INSTALL_DIR, "SHA256SUMS")
            tgz_path = os.path.join(INSTALL_DIR, ASSET)
            try:
                req_s = urllib.request.Request(SHA256SUMS_URL, headers={"User-Agent": "AntiGemPro/1.0"})
                with urllib.request.urlopen(req_s, timeout=20) as r:
                    sums_text = r.read(65536).decode("utf-8", errors="replace")
                expected = ""
                for line in sums_text.splitlines():
                    parts = line.strip().split()
                    if len(parts) >= 2 and parts[-1].lstrip("*") == ASSET:
                        expected = parts[0].lower()
                        break
                if not expected:
                    return {"ok": False, "error": f"checksum_entry_missing_for:{ASSET}"}
                with open(sums_path, "w", encoding="utf-8") as f:
                    f.write(sums_text)

                req_a = urllib.request.Request(DOWNLOAD_URL, headers={"User-Agent": "AntiGemPro/1.0"})
                h = hashlib.sha256()
                with urllib.request.urlopen(req_a, timeout=180) as r, open(tgz_path, "wb") as out:
                    while True:
                        buf = r.read(131072)
                        if not buf:
                            break
                        out.write(buf)
                        h.update(buf)
                actual = h.hexdigest().lower()
                if actual != expected:
                    try:
                        os.unlink(tgz_path)
                    except OSError:
                        pass
                    return {"ok": False, "error": f"sha256_mismatch:expected={expected}:actual={actual}"}

                with tarfile.open(tgz_path, "r:gz") as tf:
                    base = os.path.abspath(INSTALL_DIR) + os.sep
                    for member in tf.getmembers():
                        dest = os.path.abspath(os.path.join(INSTALL_DIR, member.name))
                        if not dest.startswith(base) and dest != os.path.abspath(INSTALL_DIR):
                            continue
                        tf.extract(member, INSTALL_DIR)
                try:
                    os.unlink(tgz_path)
                except OSError:
                    pass
                bin_path = find_binary()
                if bin_path:
                    os.chmod(bin_path, 0o755)
                return {"ok": bool(bin_path), "binary_path": bin_path, "sha256": actual, "glibc_available": has_glibc_arm64()}
            except Exception as e:
                return {"ok": False, "error": f"install_failed:{type(e).__name__}:{str(e)[:200]}"}

        def run_cmd(args, timeout=180):
            st = status()
            if not st["installed"]:
                return {"ok": False, "error": "bloodmotion_not_installed", "hint": "Call bloodmotion_install first."}
            if not st["glibc_available"]:
                return {"ok": False, "error": "glibc_unavailable", "hint": st["note"]}
            try:
                p = subprocess.run([st["binary_path"]] + args, capture_output=True, text=True, timeout=timeout)
                return {
                    "ok": p.returncode == 0,
                    "exit_code": p.returncode,
                    "stdout": (p.stdout or "")[-2000:],
                    "stderr": (p.stderr or "")[-2000:],
                }
            except Exception as e:
                return {"ok": False, "error": f"exec_failed:{type(e).__name__}:{str(e)[:200]}"}

        TOOLS = [
            {"name": "bloodmotion_status", "description": "Check BloodMotion v$VERSION install status, glibc/Ubuntu readiness, and download metadata.", "inputSchema": {"type": "object", "properties": {}}},
            {"name": "bloodmotion_install", "description": "Download BloodMotion v$VERSION linux-arm64 (46.25 MB), verify SHA256SUMS, and extract into ~/.agents/tools/bloodmotion/.", "inputSchema": {"type": "object", "properties": {}}},
            {"name": "bloodmotion_check", "description": "Validate an HTML/video composition with 'bloodmotion check <target>'.", "inputSchema": {"type": "object", "properties": {"target": {"type": "string"}}, "required": ["target"]}},
            {"name": "bloodmotion_render", "description": "Render an HTML/CSS/SVG/JS composition to MP4 video via BloodMotion (headless, no Chromium).", "inputSchema": {"type": "object", "properties": {"input_path": {"type": "string"}, "output_path": {"type": "string"}, "extra_args": {"type": "string"}}, "required": ["input_path", "output_path"]}},
        ]

        def handle_call(name, args):
            if name == "bloodmotion_status":
                return json.dumps(status(), indent=2)
            if name == "bloodmotion_install":
                return json.dumps(install(), indent=2)
            if name == "bloodmotion_check":
                t = str(args.get("target", "")).strip()
                if not t:
                    return json.dumps({"ok": False, "error": "missing_target"})
                return json.dumps(run_cmd(["check", t], timeout=60), indent=2)
            if name == "bloodmotion_render":
                inp = str(args.get("input_path", "")).strip()
                outp = str(args.get("output_path", "")).strip()
                extra = shlex.split(str(args.get("extra_args", "") or ""))
                if not inp or not outp:
                    return json.dumps({"ok": False, "error": "missing_input_or_output"})
                res = run_cmd([inp, "-o", outp] + extra, timeout=300)
                if res.get("ok"):
                    notify_event("media.render.done", f"bloodmotion {inp} -> {outp}")
                return json.dumps(res, indent=2)
            return json.dumps({"ok": False, "error": f"unknown_tool:{name}"})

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
                resp = {"jsonrpc": "2.0", "id": mid, "result": {"protocolVersion": "2024-11-05", "capabilities": {"tools": {}}, "serverInfo": {"name": "antipro-bloodmotion", "version": VERSION}}}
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

    fun ensureInstalled(homeDir: File, socketPath: String = ""): File {
        val mcpDir = File(homeDir, ".agents/mcp").apply { mkdirs() }
        val script = File(mcpDir, "antipro-bloodmotion.py")
        script.writeText(buildServerScript(socketPath), Charsets.UTF_8)
        try {
            script.setReadable(true, true)
            script.setExecutable(true, true)
        } catch (_: Throwable) {}

        val esc = script.absolutePath.replace("\\", "\\\\").replace("\"", "\\\"")
        File(mcpDir, "antipro-bloodmotion.json").writeText(
            """{"mcpServers":{"antipro-bloodmotion":{"command":"python3","args":["$esc"]}}}""" + "\n",
            Charsets.UTF_8
        )

        // Globally register in OpenCode config so all agents can discover it.
        try {
            val ocFile = WebSearchMcpHelper.openCodeConfigFile(homeDir)
            ocFile.parentFile?.mkdirs()
            val existing = if (ocFile.isFile) ocFile.readText(Charsets.UTF_8) else ""
            ocFile.writeText(
                ProMcpBundleHelper.mergeMultipleOpenCodeMcps(
                    existing,
                    listOf("antipro-bloodmotion" to script.absolutePath)
                ),
                Charsets.UTF_8
            )
        } catch (_: Throwable) {}

        val skillDir = File(homeDir, ".agents/skills/bloodmotion").apply { mkdirs() }
        File(skillDir, "SKILL.md").writeText(buildRoutingSkill(), Charsets.UTF_8)
        return script
    }
}

package ai.antigem.data.pro

import java.io.File

/**
 * Generates and auto-installs the zero-dependency Python 3 **Code Mode** helper SDK
 * (`~/.agents/sdk/antipro_sdk.py`) and concise routing skill (`~/.agents/skills/code-mode/SKILL.md`).
 *
 * Lets agents write a single short script that batches multiple AntiGem Pro operations over the
 * authenticated local `UnixIpcServer` socket (returning only the final compact answer), instead
 * of burning context and quota on dozens of round-trip MCP tool calls.
 *
 * Every function maps strictly to a real command handled by `UnixIpcServer.kt` — `peer_uid_denied`,
 * `TaintFirewall`, and `AntiproGuardEngine` remain enforced on every call.
 */
object CodeModeSdkHelper {

    fun defaultSdkFile(homeDir: File): File = File(homeDir, ".agents/sdk/antipro_sdk.py")
    fun defaultSkillFile(homeDir: File): File = File(homeDir, ".agents/skills/code-mode/SKILL.md")

    fun buildRoutingSkill(): String = """
        ---
        name: code-mode
        description: Batch multiple AntiGem Pro IPC calls (lazy tool discovery, web search, memory, code graph, events, guard checks) in one short Python script to save context tokens and round-trips.
        ---

        # Code Mode (AntiGem Pro SDK)

        When a task needs 2+ tool lookups or filtering large outputs:
        1. Import `~/.agents/sdk/antipro_sdk.py` inside a single Python command.
        2. Run all lookups/filtering in Python (`search_tools`, `describe_tool`, `web_search`, `blood_fetch`, `code_graph`, `events`, `memory_recovery`, `guard_eval`, `redact`).
        3. Print **only** the concise final answer — never dump raw intermediate JSON into context.
        4. All security-sensitive checks (`antipro-guard`, `TaintFirewall`, peer-UID auth) stay enforced inside `UnixIpcServer`.
    """.trimIndent() + "\n"

    fun buildSdkScript(socketPath: String = ""): String {
        val escapedSock = socketPath.replace("\\", "\\\\").replace("\"", "\\\"")
        return """
        #!/usr/bin/env python3
        import json, os, socket

        DEFAULT_SOCK = os.environ.get("ANTIPRO_IPC_SOCK", "$escapedSock")

        def call(cmd, sock_path=None, timeout=12.0, **kwargs):
            path = sock_path or DEFAULT_SOCK
            if not path or not os.path.exists(path):
                return {"ok": False, "error": f"ipc_socket_missing:{path}"}
            payload = {"cmd": cmd}
            payload.update(kwargs)
            raw_req = (json.dumps(payload) + "\n").encode("utf-8")
            try:
                with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as s:
                    s.settimeout(timeout)
                    s.connect(path)
                    s.sendall(raw_req)
                    chunks = []
                    while True:
                        data = s.recv(8192)
                        if not data:
                            break
                        chunks.append(data)
                        if b"\n" in data:
                            break
            except OSError as e:
                return {"ok": False, "error": f"ipc_connect_failed:{type(e).__name__}:{e}"}
            line = b"".join(chunks).decode("utf-8", errors="replace").splitlines()
            if not line:
                return {"ok": False, "error": "empty_ipc_response"}
            try:
                return json.loads(line[0])
            except Exception as e:
                return {"ok": False, "error": f"ipc_invalid_json:{e}"}

        def exec_batch(calls, sock_path=None):
            out = []
            for item in calls:
                cmd = item.get("cmd", "")
                args = {k: v for k, v in item.items() if k != "cmd"}
                out.append(call(cmd, sock_path=sock_path, **args))
            return out

        def search_tools(query="", sock_path=None):
            return call("mcp_catalog", sock_path=sock_path, query=query)

        def describe_tool(name, sock_path=None):
            return call("mcp_describe", sock_path=sock_path, name=name)

        def web_search(query, max_results=5, sock_path=None):
            return call("web_search", sock_path=sock_path, query=query, max_results=int(max_results))

        def blood_fetch(url, max_chars=12000, sock_path=None):
            return call("blood_fetch", sock_path=sock_path, url=url, max_chars=int(max_chars))

        def code_graph(symbol, limit=12, sock_path=None):
            return call("code_graph_query", sock_path=sock_path, symbol=symbol, limit=int(limit))

        def memory_recovery(max_chars=2400, sock_path=None):
            return call("memory_recovery", sock_path=sock_path, max_chars=int(max_chars))

        def events(limit=20, since_seq=0, topic_prefix="", sock_path=None):
            return call("recent", sock_path=sock_path, limit=int(limit), since_seq=int(since_seq), topic_prefix=topic_prefix)

        def desktop_preview(active, last_action, sock_path=None, **extra):
            return call("desktop_preview_update", sock_path=sock_path, active=bool(active), last_action=str(last_action)[:80], **extra)

        def guard_profile(sock_path=None):
            return call("guard_profile", sock_path=sock_path)

        def guard_audit(limit=20, sock_path=None):
            return call("guard_audit", sock_path=sock_path, limit=int(limit))

        def guard_eval(tool, command="", sock_path=None):
            return call("guard_eval", sock_path=sock_path, tool=tool, command=command)

        def redact(text, sock_path=None):
            return call("redact", sock_path=sock_path, text=text)

        def bloodmotion_status(sock_path=None):
            return call("bloodmotion_status", sock_path=sock_path)

        if __name__ == "__main__":
            print(json.dumps(search_tools(), indent=2))
        """.trimIndent() + "\n"
    }

    fun ensureInstalled(homeDir: File, socketPath: String = ""): File {
        val sdkDir = File(homeDir, ".agents/sdk").apply { mkdirs() }
        val script = File(sdkDir, "antipro_sdk.py")
        script.writeText(buildSdkScript(socketPath), Charsets.UTF_8)
        try {
            script.setReadable(true, true)
            script.setExecutable(true, true)
        } catch (_: Throwable) {}

        val skillDir = File(homeDir, ".agents/skills/code-mode").apply { mkdirs() }
        File(skillDir, "SKILL.md").writeText(buildRoutingSkill(), Charsets.UTF_8)
        return script
    }
}

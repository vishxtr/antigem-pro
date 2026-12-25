package ai.antigem.data.ipc

import android.content.Context
import ai.antigem.data.local.LocalEnvironmentManager
import java.io.File

/**
 * Installs a tiny executable `~/.local/bin/antipro-ipc` helper script so Termux shells
 * and all 5 coding agents can talk to [UnixIpcServer] from bash with zero boilerplate.
 */
object ProCliShimBootstrap {

    fun ensureInstalledAsync(context: Context) {
        val app = context.applicationContext
        Thread({
            runCatching { install(app) }
        }, "antipro-cli-shim").apply {
            isDaemon = true
            start()
        }
    }

    private fun install(context: Context) {
        val home = LocalEnvironmentManager.getHomeDir(context)
        val binDir = File(home, ".local/bin").apply { mkdirs() }
        val sockPath = File(context.filesDir, "run/antipro-ipc.sock").absolutePath
        val script = File(binDir, "antipro-ipc")
        val content = """#!/usr/bin/env python3
import json, socket, sys

SOCK = "$sockPath"
def send(obj):
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    s.settimeout(3.0)
    s.connect(SOCK)
    s.sendall((json.dumps(obj) + "\n").encode("utf-8"))
    data = s.recv(65536).decode("utf-8", errors="replace").strip()
    s.close()
    print(data)

args = sys.argv[1:]
if not args or args[0] == "status":
    send({"cmd": "status"})
elif args[0] == "pub" and len(args) >= 2:
    send({"cmd": "pub", "topic": args[1], "payload": " ".join(args[2:]), "owner": "shell"})
elif args[0] == "recent":
    send({"cmd": "recent", "topic": args[1] if len(args) > 1 else "", "limit": 15})
elif args[0] == "lock" and len(args) >= 2:
    send({"cmd": "lock", "path": args[1], "owner": args[2] if len(args) > 2 else "shell"})
elif args[0] == "unlock" and len(args) >= 2:
    send({"cmd": "unlock", "path": args[1], "owner": args[2] if len(args) > 2 else "shell"})
elif args[0] == "locks":
    send({"cmd": "locks"})
else:
    print("Usage: antipro-ipc [status|pub <topic> <msg>|recent [topic]|lock <path> [owner]|unlock <path> [owner]|locks]")
"""
        script.writeText(content)
        script.setExecutable(true, true)
    }
}

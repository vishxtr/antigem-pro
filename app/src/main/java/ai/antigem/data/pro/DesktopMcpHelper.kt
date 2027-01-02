package ai.antigem.data.pro

import java.io.File

/**
 * Generates and auto-registers the on-demand `antipro-desktop` Python 3 stdio MCP server
 * (`~/.agents/mcp/antipro-desktop.py` + `antipro-desktop.json` + `~/.config/opencode/opencode.json`)
 * AND writes the concise agent routing skill (`~/.agents/skills/desktop-gui-control/SKILL.md`).
 *
 * Keeps AntiGem in fast CLI mode by default — Termux:X11 (`DISPLAY=:0`) and XFCE/LXQt are
 * started ONLY when an agent explicitly calls `desktop_start` or `desktop_launch`.
 */
object DesktopMcpHelper {

    fun defaultScriptFile(homeDir: File): File = File(homeDir, ".agents/mcp/antipro-desktop.py")
    fun defaultConfigFile(homeDir: File): File = File(homeDir, ".agents/mcp/antipro-desktop.json")
    fun defaultSkillFile(homeDir: File): File = File(homeDir, ".agents/skills/desktop-gui-control/SKILL.md")

    fun buildRoutingSkill(): String = """
        ---
        name: desktop-gui-control
        description: On-demand Linux desktop UI/UX control via Termux:X11 (DISPLAY=:0) using AT-SPI2 accessibility trees first and screenshots strictly as fallback.
        ---

        # Desktop GUI Control Routing Rule

        Follow this exact workflow for every task:

        1. **CLI first:** Stay in fast CLI / terminal / file / API mode whenever possible. Do NOT start the desktop for tasks solvable via shell, Python, git, or MCP tools.
        2. **Start desktop only on demand:** Only when a task requires manual tapping, visual UI work, or a GUI-only app, call `desktop_env_check` and then `desktop_start` (starts `termux-x11 :0` with XFCE/LXQt on demand; never leave it running needlessly).
        3. **Launch & stay live:** Launch the target GUI app on `DISPLAY=:0` with `desktop_launch` so the user can view or intervene live in Termux:X11 at any time.
        4. **Accessibility tree first (no screenshot spam):** Call `desktop_tree` to read a compact, numbered list of visible interactive elements (buttons, inputs, tabs, menus) via AT-SPI2.
        5. **Deterministic actions:** Use `desktop_click(element_id=N)` and `desktop_type(text=...)` (or `desktop_key(key="Return")`), then re-read `desktop_tree` to verify the state transition.
        6. **Screenshot strictly as fallback:** Call `desktop_screenshot` ONLY when `desktop_tree` returns no usable accessibility nodes (e.g., canvas/game/custom rendering) or visual layout inspection is explicitly required.
        7. **Return to CLI mode:** Call `desktop_stop` when the GUI task is finished if the user does not need the desktop open.
    """.trimIndent() + "\n"

    fun buildServerScript(socketPath: String = ""): String {
        val escapedSock = socketPath.replace("\\", "\\\\").replace("\"", "\\\"")
        return """
        #!/usr/bin/env python3
        import json, os, shlex, shutil, socket, subprocess, sys, time

        DISPLAY = os.environ.get("ANTIPRO_DISPLAY", ":0")
        PREFIX = os.environ.get("PREFIX", "")
        TMPDIR = os.environ.get("TMPDIR") or (os.path.join(PREFIX, "tmp") if PREFIX else "/tmp")
        SOCK_PATH = os.environ.get("ANTIPRO_IPC_SOCK", "$escapedSock")
        PREVIEW_PATH = os.environ.get("ANTIPRO_DESKTOP_PREVIEW", os.path.join(TMPDIR, "antipro-desktop-preview.png"))
        SHOT_PATH = os.environ.get("ANTIPRO_DESKTOP_SHOT", os.path.join(TMPDIR, "antipro-desktop-fallback.png"))
        LAST_ELEMENTS = {}  # id (int) -> {"role","name","cx","cy","w","h","obj"}
        TREE_CALLED = False

        def x11_socket_candidates(display_num):
            cands = []
            for base in (
                TMPDIR,
                os.path.join(PREFIX, "tmp") if PREFIX else "",
                "/data/user/0/ai.antipro/files/usr/tmp",
                "/data/user/0/ai.antigem/files/usr/tmp",
                "/data/data/com.termux/files/usr/tmp",
                "/tmp",
            ):
                if base:
                    p = os.path.join(base, ".X11-unix", f"X{display_num}")
                    if p not in cands:
                        cands.append(p)
            return cands

        def find_x11_socket(display_num):
            for p in x11_socket_candidates(display_num):
                if not os.path.exists(p):
                    continue
                try:
                    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as s:
                        s.settimeout(0.25)
                        s.connect(p)
                    return p
                except OSError:
                    # Stale socket file left behind after X server exited
                    continue
            return ""

        def notify_preview(active, action, element_count=None, capture=False):
            frame = ""
            if capture and active and display_live() and shutil.which("scrot"):
                try:
                    os.makedirs(os.path.dirname(PREVIEW_PATH) or TMPDIR, exist_ok=True)
                    subprocess.run(["scrot", "-o", PREVIEW_PATH], env=gui_env(), stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=3)
                    if os.path.isfile(PREVIEW_PATH):
                        frame = PREVIEW_PATH
                except Exception:
                    pass
            if not SOCK_PATH or not os.path.exists(SOCK_PATH):
                return
            try:
                payload = {"cmd": "desktop_preview_update", "active": bool(active), "last_action": str(action)[:80], "display": DISPLAY}
                if frame:
                    payload["frame_path"] = frame
                if element_count is not None:
                    payload["element_count"] = int(element_count)
                with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as s:
                    s.settimeout(1.0)
                    s.connect(SOCK_PATH)
                    s.sendall((json.dumps(payload) + "\n").encode("utf-8"))
            except Exception:
                pass

        INTERACTIVE_ROLES = {
            "push button", "toggle button", "check box", "radio button", "text",
            "entry", "password text", "combo box", "menu item", "check menu item",
            "radio menu item", "menu", "page tab", "link", "list item", "table cell",
            "slider", "spin button", "tool bar", "icon", "button", "switch"
        }

        def detect_env():
            prefix = PREFIX
            is_termux_family = (
                "com.termux" in prefix
                or "ai.antipro" in prefix
                or "ai.antigem" in prefix
                or os.path.isdir("/data/data/com.termux")
                or os.path.isdir("/data/user/0/ai.antipro/files/usr")
                or os.path.isdir("/data/user/0/ai.antigem/files/usr")
            )
            is_proot = os.path.isfile("/etc/debian_version") and is_termux_family
            if is_termux_family and not is_proot:
                kind = "termux"
            elif is_proot:
                kind = "ubuntu-proot-chroot"
            else:
                kind = "linux"

            has = lambda c: shutil.which(c) is not None
            atspi_error = ""
            try:
                import gi
                if not hasattr(gi, "require_version"):
                    raise RuntimeError(f"python ({sys.executable}) has non-PyGObject 'gi' module")
                gi.require_version("Atspi", "2.0")
                from gi.repository import Atspi  # noqa: F401
                has_atspi_py = True
            except Exception as e:
                has_atspi_py = False
                atspi_error = str(e)

            display_num = DISPLAY.lstrip(":").split(".")[0] or "0"
            live_sock = find_x11_socket(display_num)
            sock_ok = bool(live_sock)
            desktop = "xfce4" if has("xfce4-session") else ("lxqt" if has("startlxqt") else "none")
            missing = []
            if not has("xdotool"):
                missing.append("xdotool")
            if not (has("scrot") or has("maim") or has("import")):
                missing.append("scrot")
            if not has_atspi_py:
                if kind == "termux":
                    missing.append("pygobject + at-spi2-core (run in Termux python3)")
                else:
                    missing.append("python3-gi + gir1.2-atspi-2.0 + at-spi2-core")
            if not (has("termux-x11") or has("Xvfb")):
                missing.append("termux-x11-nightly (or antigem-termux-x11)")

            if kind == "termux":
                install_hint = "pkg install x11-repo && pkg install termux-x11-nightly xdotool scrot at-spi2-core dbus xfce4"
            else:
                install_hint = "apt-get update && apt-get install -y --no-install-recommends xdotool scrot at-spi2-core gir1.2-atspi-2.0 python3-gi dbus-x11"

            has_atspi_bus = False
            atspi_bus_error = ""
            if has_atspi_py:
                try:
                    probe = subprocess.run(
                        [sys.executable, "-c", "import gi; gi.require_version('Atspi','2.0'); from gi.repository import Atspi; Atspi.init(); Atspi.get_desktop(0)"],
                        env=gui_env(),
                        capture_output=True,
                        text=True,
                        timeout=3,
                    )
                    has_atspi_bus = (probe.returncode == 0)
                    if not has_atspi_bus:
                        atspi_bus_error = (probe.stderr or probe.stdout or f"exit {probe.returncode}").strip()[:200]
                except Exception as e:
                    atspi_bus_error = str(e)[:200]

            if has_atspi_py and not has_atspi_bus:
                missing.append("at-spi-bus-launcher (accessibility bus not running)")

            return {
                "runtime": kind,
                "python": sys.executable,
                "display": DISPLAY,
                "display_socket_live": sock_ok,
                "display_socket_path": live_sock or x11_socket_candidates(display_num)[0],
                "tmpdir": TMPDIR,
                "desktop_installed": desktop,
                "has_termux_x11": has("termux-x11"),
                "has_xvfb": has("Xvfb"),
                "has_xdotool": has("xdotool"),
                "has_scrot": has("scrot"),
                "has_maim": has("maim"),
                "has_atspi_py": has_atspi_py,
                "has_atspi_bus": has_atspi_bus,
                "has_pulseaudio": has("pulseaudio"),
                "has_ffmpeg": has("ffmpeg"),
                "atspi_error": atspi_error,
                "atspi_bus_error": atspi_bus_error,
                "missing": missing,
                "install_cmd": install_hint if missing else "all core dependencies installed"
            }

        def gui_env():
            env = os.environ.copy()
            env["DISPLAY"] = DISPLAY
            if TMPDIR:
                env["TMPDIR"] = TMPDIR
            env.setdefault("PULSE_SERVER", "127.0.0.1")
            env["GTK_MODULES"] = "gail:atk-bridge"
            env["NO_AT_BRIDGE"] = "0"
            env["QT_ACCESSIBILITY"] = "1"
            return env

        def ensure_audio():
            if shutil.which("pulseaudio"):
                try:
                    subprocess.run(
                        ["sh", "-c", "(pulseaudio --check 2>/dev/null || pulseaudio --start --load='module-native-protocol-tcp auth-ip-acl=127.0.0.1 auth-anonymous=1' --exit-idle-time=-1 --daemonize=yes) >/dev/null 2>&1 || true"],
                        env=gui_env(),
                        timeout=5,
                    )
                except Exception:
                    pass

        def display_live():
            display_num = DISPLAY.lstrip(":").split(".")[0] or "0"
            return bool(find_x11_socket(display_num))

        def desktop_start(desktop="auto", timeout_s=15):
            ensure_audio()
            if display_live():
                return f"display {DISPLAY} already live (CLI-first ready; live in Termux:X11)."
            info = detect_env()
            session = None
            if desktop == "xfce" or (desktop == "auto" and info["desktop_installed"] == "xfce4"):
                session = "xfce4-session"
            elif desktop == "lxqt" or (desktop == "auto" and info["desktop_installed"] == "lxqt"):
                session = "startlxqt"

            log_path = os.path.join(TMPDIR, "antipro-x11-mcp.log")
            if info["has_termux_x11"]:
                xstartup = f"dbus-launch --exit-with-session {session}" if session else "dbus-launch --exit-with-session sh -c 'while true; do sleep 3600; done'"
                try:
                    log_fh = open(log_path, "w")
                except Exception:
                    log_fh = subprocess.DEVNULL
                subprocess.Popen(
                    ["termux-x11", DISPLAY, "-xstartup", xstartup],
                    env=gui_env(),
                    stdout=log_fh,
                    stderr=log_fh,
                    start_new_session=True,
                )
            elif info["has_xvfb"]:
                subprocess.Popen(
                    ["Xvfb", DISPLAY, "-screen", "0", "1280x720x24"],
                    env=gui_env(),
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                    start_new_session=True,
                )
                if session:
                    subprocess.Popen(
                        shlex.split(f"dbus-launch --exit-with-session {session}"),
                        env=gui_env(),
                        stdout=subprocess.DEVNULL,
                        stderr=subprocess.DEVNULL,
                        start_new_session=True,
                    )
            else:
                return "error: neither termux-x11 nor Xvfb is installed. Run: " + info["install_cmd"]

            deadline = time.time() + max(2, int(timeout_s))
            while time.time() < deadline:
                if display_live():
                    return f"started {DISPLAY} (desktop={session or 'headless-x11'}, socket={find_x11_socket(DISPLAY.lstrip(':').split('.')[0] or '0')}). Ready for live Termux:X11 viewing."
                time.sleep(0.25)
            detail = ""
            if os.path.isfile(log_path):
                try:
                    with open(log_path, "r", errors="replace") as f:
                        tail = f.read()[-400:].strip()
                    if tail:
                        detail = f" | log: {tail}"
                except Exception:
                    pass
            return f"error: timed out waiting for {DISPLAY} socket under TMPDIR={TMPDIR}{detail}"

        def desktop_launch(command):
            if not command or not command.strip():
                return "error: command is required"
            if not display_live():
                st = desktop_start("auto", 12)
                if st.startswith("error:"):
                    return st
            args = shlex.split(command)
            proc = subprocess.Popen(
                args,
                env=gui_env(),
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                start_new_session=True,
            )
            time.sleep(0.6)
            return f"launched pid={proc.pid} on {DISPLAY}: {command}"

        def desktop_tree(app_filter="", max_elements=60):
            global LAST_ELEMENTS, TREE_CALLED
            TREE_CALLED = True
            LAST_ELEMENTS = {}
            lines = []
            try:
                worker_code = (
                    "import json, sys\n"
                    "import gi\n"
                    "if not hasattr(gi, 'require_version'):\n"
                    "    raise RuntimeError(f'non-PyGObject gi in {sys.executable}')\n"
                    "gi.require_version('Atspi', '2.0')\n"
                    "from gi.repository import Atspi\n"
                    "Atspi.init()\n"
                    "roles = set(json.loads(sys.argv[1]))\n"
                    "filt = sys.argv[2].strip().lower()\n"
                    "cap = int(sys.argv[3])\n"
                    "desk = Atspi.get_desktop(0)\n"
                    "out = []\n"
                    "def walk(node, app_name, depth=0):\n"
                    "    if node is None or depth > 14 or len(out) >= cap:\n"
                    "        return\n"
                    "    try:\n"
                    "        role = (node.get_role_name() or '').strip().lower()\n"
                    "        name = (node.get_name() or '').strip().replace('\\n', ' ')[:80]\n"
                    "    except Exception:\n"
                    "        return\n"
                    "    if role in roles:\n"
                    "        try:\n"
                    "            comp = node.get_component_iface()\n"
                    "            ext = comp.get_extents(Atspi.CoordType.SCREEN) if comp else None\n"
                    "            x, y, w, h = (ext.x, ext.y, ext.width, ext.height) if ext else (0, 0, 0, 0)\n"
                    "        except Exception:\n"
                    "            x, y, w, h = (0, 0, 0, 0)\n"
                    "        if w > 0 and h > 0:\n"
                    "            out.append({'app': app_name, 'role': role, 'name': name, 'x': x, 'y': y, 'w': w, 'h': h, 'cx': x + w // 2, 'cy': y + h // 2})\n"
                    "    try:\n"
                    "        cnt = min(node.get_child_count(), 80)\n"
                    "        for i in range(cnt):\n"
                    "            if len(out) >= cap:\n"
                    "                break\n"
                    "            walk(node.get_child_at_index(i), app_name, depth + 1)\n"
                    "    except Exception:\n"
                    "        pass\n"
                    "for i in range(desk.get_child_count()):\n"
                    "    app = desk.get_child_at_index(i)\n"
                    "    if app is None:\n"
                    "        continue\n"
                    "    try:\n"
                    "        an = (app.get_name() or 'app').strip()\n"
                    "    except Exception:\n"
                    "        an = 'app'\n"
                    "    if filt and filt not in an.lower():\n"
                    "        continue\n"
                    "    walk(app, an, 0)\n"
                    "print(json.dumps(out))\n"
                )
                proc = subprocess.run(
                    [sys.executable, "-c", worker_code, json.dumps(sorted(INTERACTIVE_ROLES)), str(app_filter or ""), str(int(max_elements))],
                    env=gui_env(),
                    capture_output=True,
                    text=True,
                    timeout=5,
                )
                if proc.returncode != 0:
                    err = (proc.stderr or proc.stdout or f"exit {proc.returncode}").strip().splitlines()[-1][:200]
                    raise RuntimeError(err)
                items = json.loads(proc.stdout.strip() or "[]")
                for idx, el in enumerate(items, start=1):
                    LAST_ELEMENTS[idx] = {
                        "app": el["app"], "role": el["role"], "name": el["name"],
                        "cx": el["cx"], "cy": el["cy"], "w": el["w"], "h": el["h"], "obj": None
                    }
                    label = f' "{el["name"]}"' if el["name"] else ""
                    lines.append(f"[{idx}] {el['role']}{label} @({el['x']},{el['y']} {el['w']}x{el['h']}) [{el['app']}]")
            except Exception as e:
                # Graceful structured JSON fallback to window titles via xdotool
                if shutil.which("xdotool") and display_live():
                    r = subprocess.run(["xdotool", "search", "--onlyvisible", "--name", "."], env=gui_env(), capture_output=True, text=True, timeout=4)
                    wids = [w.strip() for w in r.stdout.splitlines() if w.strip()][:15]
                    return json.dumps({"ok": True, "mode": "xdotool_fallback", "visible_windows": len(wids), "window_ids": wids, "atspi_error": str(e)[:200], "hint": "Use desktop_screenshot only as fallback."})
                return json.dumps({"ok": False, "mode": "error", "visible_windows": 0, "atspi_error": str(e)[:200], "hint": "Start X11 + at-spi-bus-launcher for AT-SPI2 nodes."})

            if not lines:
                return json.dumps({"ok": True, "mode": "atspi", "elements": [], "note": "no interactive AT-SPI2 elements found"})
            return "\n".join(lines)

        def desktop_click(element_id=None, x=None, y=None):
            if element_id is not None:
                el = LAST_ELEMENTS.get(int(element_id))
                if not el:
                    return f"error: unknown element_id={element_id}. Call desktop_tree first."
                obj = el.get("obj")
                role = el.get("role", "")
                is_input = role in ("text", "entry", "password text", "spin button")
                if obj is not None:
                    if is_input:
                        try:
                            comp = obj.get_component_iface()
                            if comp is not None:
                                comp.grab_focus()
                        except Exception:
                            pass
                    else:
                        try:
                            action = obj.get_action_iface()
                            if action is not None and action.get_n_actions() > 0:
                                action.do_action(0)
                                return f"clicked [{element_id}] {role} \"{el['name']}\" via AT-SPI2 action"
                        except Exception:
                            pass
                x, y = el["cx"], el["cy"]
            if x is None or y is None:
                return "error: provide element_id or (x, y)"
            if not shutil.which("xdotool"):
                return "error: xdotool not installed"
            subprocess.run(["xdotool", "mousemove", str(int(x)), str(int(y)), "click", "1"], env=gui_env(), check=True, timeout=5)
            return f"clicked at ({int(x)}, {int(y)}) via xdotool"

        def desktop_type(text, submit=False):
            if not shutil.which("xdotool"):
                return "error: xdotool not installed"
            subprocess.run(["xdotool", "type", "--clearmodifiers", "--delay", "12", str(text)], env=gui_env(), check=True, timeout=15)
            if submit:
                subprocess.run(["xdotool", "key", "Return"], env=gui_env(), check=True, timeout=5)
            return f"typed {len(str(text))} chars" + (" + Return" if submit else "")

        def desktop_key(key):
            if not shutil.which("xdotool"):
                return "error: xdotool not installed"
            subprocess.run(["xdotool", "key", str(key)], env=gui_env(), check=True, timeout=5)
            return f"pressed key: {key}"

        def desktop_screenshot(path=None):
            if not display_live():
                return f"error: display {DISPLAY} is not running"
            out = path or SHOT_PATH
            env = gui_env()
            if shutil.which("scrot"):
                subprocess.run(["scrot", "-o", out], env=env, check=True, timeout=10)
                tool = "scrot"
            elif shutil.which("maim"):
                subprocess.run(["maim", out], env=env, check=True, timeout=10)
                tool = "maim"
            elif shutil.which("import"):
                subprocess.run(["import", "-window", "root", out], env=env, check=True, timeout=10)
                tool = "import"
            else:
                return "error: no screenshot tool installed (install scrot or maim)"
            sz = os.path.getsize(out) if os.path.exists(out) else 0
            note = "" if TREE_CALLED else " [note: prefer desktop_tree before fallback screenshots]"
            return f"screenshot saved ({tool}): {out} ({sz} bytes){note}"

        def desktop_stop():
            stopped = []
            for pat in ("termux-x11", "xfce4-session", "startlxqt"):
                r = subprocess.run(["pkill", "-f", pat], capture_output=True)
                if r.returncode == 0:
                    stopped.append(pat)
            return f"stopped: {', '.join(stopped)}" if stopped else "no desktop processes running"

        TOOLS = [
            {"name": "desktop_env_check", "description": "Inspect Linux/Termux/proot runtime, DISPLAY=:0 status, desktop env, AT-SPI2, xdotool, and screenshot tools.", "inputSchema": {"type": "object", "properties": {}}},
            {"name": "desktop_start", "description": "Start Termux:X11 (DISPLAY=:0) and XFCE/LXQt strictly on demand.", "inputSchema": {"type": "object", "properties": {"desktop": {"type": "string", "enum": ["auto", "xfce", "lxqt"]}, "timeout_s": {"type": "integer"}}}},
            {"name": "desktop_launch", "description": "Launch a GUI app on DISPLAY=:0 with AT-SPI2 enabled so the user can view/intervene live.", "inputSchema": {"type": "object", "properties": {"command": {"type": "string"}}, "required": ["command"]}},
            {"name": "desktop_tree", "description": "Read compact numbered interactive elements via AT-SPI2 accessibility tree (use FIRST instead of screenshots).", "inputSchema": {"type": "object", "properties": {"app_filter": {"type": "string"}, "max_elements": {"type": "integer"}}}},
            {"name": "desktop_click", "description": "Deterministically click an element by ID from desktop_tree (or fallback x/y).", "inputSchema": {"type": "object", "properties": {"element_id": {"type": "integer"}, "x": {"type": "integer"}, "y": {"type": "integer"}}}},
            {"name": "desktop_type", "description": "Type text into the focused GUI input via xdotool.", "inputSchema": {"type": "object", "properties": {"text": {"type": "string"}, "submit": {"type": "boolean"}}, "required": ["text"]}},
            {"name": "desktop_key", "description": "Send a key or shortcut (e.g., Return, Tab, ctrl+l) via xdotool.", "inputSchema": {"type": "object", "properties": {"key": {"type": "string"}}, "required": ["key"]}},
            {"name": "desktop_screenshot", "description": "FALLBACK ONLY: capture DISPLAY=:0 PNG when AT-SPI2 exposes no nodes or visual inspection is required.", "inputSchema": {"type": "object", "properties": {"path": {"type": "string"}}}},
            {"name": "desktop_stop", "description": "Stop on-demand desktop session to return to lightweight CLI mode.", "inputSchema": {"type": "object", "properties": {}}}
        ]

        def handle_call(name, args):
            try:
                if name == "desktop_env_check":
                    return json.dumps(detect_env(), indent=2)
                if name == "desktop_start":
                    out = desktop_start(args.get("desktop", "auto"), args.get("timeout_s", 15))
                    if not out.startswith("error:"):
                        notify_preview(True, "started", capture=True)
                    return out
                if name == "desktop_launch":
                    cmd = args.get("command", "")
                    out = desktop_launch(cmd)
                    if not out.startswith("error:"):
                        notify_preview(True, f"launch: {cmd[:48]}", capture=True)
                    return out
                if name == "desktop_tree":
                    out = desktop_tree(args.get("app_filter", ""), int(args.get("max_elements") or 60))
                    notify_preview(True, f"tree ({len(LAST_ELEMENTS)} el)", element_count=len(LAST_ELEMENTS), capture=False)
                    return out
                if name == "desktop_click":
                    out = desktop_click(args.get("element_id"), args.get("x"), args.get("y"))
                    if not out.startswith("error:"):
                        notify_preview(True, out[:60], element_count=len(LAST_ELEMENTS), capture=True)
                    return out
                if name == "desktop_type":
                    out = desktop_type(args.get("text", ""), bool(args.get("submit", False)))
                    if not out.startswith("error:"):
                        notify_preview(True, out[:60], capture=True)
                    return out
                if name == "desktop_key":
                    out = desktop_key(args.get("key", ""))
                    if not out.startswith("error:"):
                        notify_preview(True, out[:60], capture=True)
                    return out
                if name == "desktop_screenshot":
                    out = desktop_screenshot(args.get("path"))
                    if not out.startswith("error:"):
                        notify_preview(True, "screenshot fallback", capture=False)
                    return out
                if name == "desktop_stop":
                    out = desktop_stop()
                    notify_preview(False, "stopped", element_count=0, capture=False)
                    return out
                return f"unknown tool: {name}"
            except Exception as e:
                return f"error in {name}: {e}"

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
                resp = {"jsonrpc": "2.0", "id": mid, "result": {"protocolVersion": "2024-11-05", "capabilities": {"tools": {}}, "serverInfo": {"name": "antipro-desktop", "version": "1.0.0"}}}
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
        val script = File(mcpDir, "antipro-desktop.py")
        script.writeText(buildServerScript(socketPath), Charsets.UTF_8)
        runCatching { script.setExecutable(true, true) }

        val esc = script.absolutePath.replace("\\", "\\\\").replace("\"", "\\\"")
        File(mcpDir, "antipro-desktop.json").writeText(
            """{"mcpServers":{"antipro-desktop":{"command":"python3","args":["$esc"]}}}""" + "\n",
            Charsets.UTF_8
        )

        // Register in OpenCode config (CLI-first: does NOT launch X11 until called)
        runCatching {
            val ocFile = WebSearchMcpHelper.openCodeConfigFile(homeDir)
            ocFile.parentFile?.mkdirs()
            val existing = if (ocFile.isFile) ocFile.readText(Charsets.UTF_8) else ""
            ocFile.writeText(
                ProMcpBundleHelper.mergeMultipleOpenCodeMcps(
                    existing,
                    listOf("antipro-desktop" to script.absolutePath)
                ),
                Charsets.UTF_8
            )
        }

        // Write concise agent routing skill
        val skill = defaultSkillFile(homeDir)
        skill.parentFile?.mkdirs()
        skill.writeText(buildRoutingSkill(), Charsets.UTF_8)
        return script
    }
}

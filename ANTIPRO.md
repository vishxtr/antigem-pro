# AntiGem Pro (`ai.antipro`, `arm64-v8a`)

**AntiGem Pro** is a high-speed, local-first, side-by-side fork of [AntiGem](https://github.com/antigem/antigem) featuring a **16 KB aligned Rust hot-path core (`libantipro_core.so` v0.3.0)**, **token-efficient multi-agent coordination**, **automatic quota failover**, **low-bandwidth zero-beep voice**, **outbound security/redaction**, and an **offline Pro Suite**.

> **Latest Release:** [`v3.0.0-antipro.66`](https://github.com/vishxtr/antigem-pro/releases/tag/v3.0.0-antipro.66)
> **Direct APK Download:** https://raw.githubusercontent.com/vishxtr/antigem-pro/apk-releases/antigem-pro-v3.0.0-antipro.66-arm64-v8a.apk

---

## Install & Upgrade Safety
- **Package ID:** `ai.antipro` (installs **side-by-side** alongside official `ai.antigem` and `rs.antigem` — never overwrites them)
- **Target ABI:** `arm64-v8a` (optimized for Android 15 devices such as Moto G54 5G; 16 KB page-size ready)
- **APK Size:** `82,889,714` bytes (`79.05 MB`, `-PnoMinify=true` under GitHub's 100 MB limit; heavy models download on demand under `~/.agents/models/`)
- **APK SHA-256:** `f5b640e7815ccfc1513c34307971acf9608041564fc7a726176cf829071cdeba`
- **Signing Cert SHA-256:** `2cb5dbe0134c99bfe94731e341eef29018a5f352696f04462ac8fced5cd7de78` (consistent across all `ai.antipro` builds — **updates in-place with zero data loss**)
- **Verification:** `45` JUnit suites / `180` tests passed (`0` failures, `0` errors, `0` skipped), `24/24` Rust tests passed, `ZIP_CRC=OK`, `ZIPALIGN_16K=OK`, `SHARED_USER_ID_ABSENT=OK`, `APK_ELF_16K_OK=7/7`, `LIVE_SHA_MATCH=OK`

---

## Key Features & Architecture

### 1. Rust Hot-Path Core (`rust/antipro_core`, `libantipro_core.so` v0.3.0)
- Zero-dependency pure Rust `.so` (`401,288` bytes stripped), **all 4 ELF `LOAD` segments 16 KB aligned (`0x4000`)** for Android 15.
- **RTK-style CLI Output Compressor (`compress_command_output`):** Filters noisy `git status`, `git diff`, `git log`, `grep`/`rg`, `gradle`/`cargo`/`npm`/`pnpm`/`pytest`/`tsc`, and `ls`/`find` output while preserving errors, warnings, and summaries.
- **Accessibility UI Tree Diffing:** Normalizes volatile `[e#]` node IDs so agents only receive actual on-screen changes.
- **Outbound Secret & PII Redaction:** Masks API keys (`sk-`, `ghp_`, `AIza`, `AKIA`, `eyJ`), tokens, OTPs, and Aadhaar-like numbers before handoffs leave the device.
- **Batch Memory Scoring:** Single-JNI relevance scoring with automatic pure-Kotlin fallback on JVM tests.
- **True UTF-8 Byte Telemetry:** `ToolOutputTrimmer` exposes a reactive `StateFlow<RtkStats>` tracking actual UTF-8 bytes saved (accurate for Hindi/Devanagari/emoji text).

### 2. Multi-Agent Coordination, Shared Memory & Quota Failover
- **Universal Cross-Agent `SwarmBoard`:** Coordinates `opencode`, `agy`, `claude`, `codex`, and `dsh` with compact TOON summaries and `SwarmWorktreeManager` isolated `.worktrees/swarm-<id>` paths.
- **Live Quota Failover (`QuotaFailoverCoordinator` + `QuotaWatcher`):** Detects `429` / `RESOURCE_EXHAUSTED` / `rate limit` errors in `OpenCodeChatBackend`, marks the agent on cooldown, saves an atomic `TurnCheckpointStore` checkpoint, and surfaces a 1-tap **`Switch to <AGENT>`** banner in `Control Hub → Agents`.
- **Top-K Bounded Memory (`SharedMemoryStore.buildRelevantContextSnippet`):** `HandoffPacketBuilder` injects only user rules + pinned facts + top-K query-relevant memories and compresses `git diff` via Rust RTK automatically.
- **Fast Unix Domain IPC (`UnixIpcServer`):** Supports `trim`, `redact`, `swarm_*`, `locks`, `video_verify`, and `rtk_stats` over a permission-scoped `LocalServerSocket`.

### 3. Low-Bandwidth, Zero-Beep Full-Duplex Voice
- **`LowBandwidthPolicy`:** Adaptive profiles (`FAST_WIFI`, `SLOW_MOBILE`, `CRITICAL_LOW`), capped exponential backoff (`1s → 2s → 4s → 8s → 15s`), retryable HTTP/network classifier, and `PcmFrameBatcher`.
- **`GeminiLiveSession` (BYOK WSS):**
  - Batches 20 ms mic frames into `160 ms` chunks (**`8×` fewer WebSocket frames/sec**; `MAX_SEND_QUEUE = 24` buffers **`~3.84 s`** of speech on weak links).
  - Automatic silent reconnect using `lastResumptionHandle` on both `onFailure` and `GoAway` (up to 8 attempts).
  - Resilient timeouts (`30 s` connect, `45 s` write, `45 s` ping, `retryOnConnectionFailure(true)`).
  - 1-tap **`Start / Stop Gemini Live (BYOK WSS)`** toggle in `Control Hub → Safety` (reactively checks `ProviderVault`).
- **Beep Suppression (`AndroidSpeechTranscriber` + `BeepFreeVoicePipeline`):**
  - Safe brief `STREAM_MUSIC` + `STREAM_NOTIFICATION` + `STREAM_SYSTEM` earcon mute during `startListening()` / `destroyRecognizer()` **only** when full-duplex is enabled and `!am.isMusicActive`, restored immediately on `onReadyForSpeech` (or `450 ms` failsafe).
  - **`BeepFreeVoicePipeline`:** `SpeechRecognizer`-free continuous `AudioRecord(VOICE_COMMUNICATION)` capture + RIFF/WAVE 16 kHz mono encoder paired with **`SttUploadClient`** (Groq/OpenAI Whisper `/audio/transcriptions` with 3-attempt exponential backoff retries).
- **Adaptive Barge-In & Hinglish Pause Detection (`FullDuplexBargeInMonitor`):**
  - Dynamic ambient noise floor + speech-band zero-crossing rate (`0.02..0.38`) with `±4` DC-offset hysteresis deadzone.
  - `TurnEndDetector` wired live into `JarvisController.effectivePause(...)` for English + Hinglish mid-thought pauses (`and`, `but`, `aur`, `lekin`, `kyunki`, `toh`).
- **Pluggable External ONNX Slot (`OnnxVadAdapter`):** Detects optional `~/.agents/models/silero_vad.onnx` / `wake_word.onnx` and automatically falls back to DSP when absent.
- **Resilient Voice Timeouts:** `AgyVoiceChats` and `AgyVoicePreview` raised to `20 s` connect / `45 s` call + `retryOnConnectionFailure(true)`.

### 4. Offline Pro Suite & Control Hub UI
- **Property CRM (`PropertyCrmStore`):** Local-first atomic TSV store (`~/.agents/crm/properties.tsv`) with INR (`₹` / `L` / `Cr`) formatting, inline `+ CRM Lead` form, tap-to-cycle status (`NEW → CONTACTED → SITE_VISIT → NEGOTIATION → CLOSED`), search, and delete.
- **Video Transcription-Verify Gate (`VideoVerifyGate`):** Checks word count, speaking pace (WPM), required keyword coverage, clamped silence ratio (`>35%`), and repeated stutter/loop lines (also exposed via `video_verify` IPC).
- **Self-Improve L0/L1 Queue (`SelfImproveQueue`):** Per-item inline Approve/Reject in `Control Hub`; approving an L1 item appends directly to `SharedMemoryStore` rules.
- **Daily Briefing (`DailyBriefingWorker`):** `WorkManager` 24h job + 1-tap summary showing RTK savings, CRM pipeline, pending improvements, active Swarm workers, and failover alerts.
- **5-Tab Bilingual Quick Dock (`ProHindiLabels`):** `Home/होम · Chat/चैट · Live/लाइव · Work/काम · More/और` with active tab highlighting and `EN / हिंदी` toggle across Control Hub.

### 5. Security & Privacy
- **`SensitivePackageGuard`:** Hard-blocks sensitive screen/notification content inside `AutomationAccessibilityService` and emits only coalesced redacted `security.blocked` events.
- **`KeystoreCrypto` (AES-256-GCM):** Encrypts `ProviderVault` API keys and `LocalhostAuth` per-install 256-bit bearer token.
- **Global Cleartext Lock** (`network_security_config.xml`) and 1-tap **`STOP ALL`** kill switch in Control Hub.

---

## Real-World Use Cases
1. **Uninterrupted coding across quota walls:** Switch `AGY → OpenCode → Claude → Codex → DSH` mid-session with checkpointed context, TOON summary, RTK-compressed `git diff`, and redacted secrets.
2. **Low-internet voice in mobile areas:** `160 ms` PCM batching (`8×` fewer WS frames) + automatic `sessionResumption` reconnect keeps Gemini Live and Whisper STT working smoothly over congested 2G/3G/4G connections.
3. **Zero-beep hands-free talking:** Use `Gemini Live (BYOK WSS)` for 0% beep, or full-duplex mode with Android 15 earcon suppression and Hinglish mid-thought pause handling.
4. **Offline business & creator workflows:** Track real-estate leads in INR, verify generated video scripts/captions, and get a daily briefing right inside Control Hub.

---

## Verification Evidence (`v3.0.0-antipro.31`)
| Check | Result |
|---|---|
| Kotlin Unit Tests (`:app:testDebugUnitTest` Pro + IPC + Voice + Automation + `TermuxRelocationTest` + `NeuTtsIntegrationTest`) | **`101/101` passed** across **`26` suites** (`0` failures, `0` errors) |
| Rust Core (`cargo test` in `rust/antipro_core`) | **`14/14` passed** (`0` failures) |
| `apksigner verify` | `Verifies` (V2 `true`), cert SHA-256 `2cb5dbe0134c99bfe94731e341eef29018a5f352696f04462ac8fced5cd7de78` |
| `zipalign -c 4` | **`OK`** |
| 16 KB ELF `LOAD` alignment (`arm64-v8a`) | **`libantipro_core.so`, `libneutts_jni.so`, `libneutts.so` — all `0x4000` (16 KB aligned)** |

### New in `v3.0.0-antipro.31` (Final Combined Release: NeuTTS Mini 1 + Rust DSP + OpenCode Web Search MCP + 16 KB Gate)
- **Merged `72e12368`:** Offline **NeuTTS Mini 1 JNI** (`libneutts.so`, `libneutts_jni.so`, 22 `.mtv` voice presets, automatic Devanagari → Android TTS routing, 2-thread CPU cap), **Rust speech/DSP hot paths** (PCM RMS/ZCR + Devanagari/speech-markdown), and **`ControlHubToolsTab.kt`**.
- **Native Zero-Key Web Search MCP Bridge (`WebSearchMcpHelper`):** Auto-installs `~/.agents/mcp/antipro-web-search.py` + `.json` on startup, forwarding `antipro_web_search` to hardened `WebSearchManager` (DuckDuckGo HTML + Lite fallback via Unix IPC). Added 1-tap **`Copy Web Search MCP`** card in `Control Hub → Tools`.
- **Permanent 16 KB ELF alignment gate** added to `scripts/antipro-verify.sh` checking every `jniLibs/arm64-v8a/*.so` on every future build.

### New in `v3.0.0-antipro.30` (OpenCode & Zero-Key IPC Web Search Fix)
- **Unblocked `websearch` / `webfetch` in `jarvisOpenCode`:** Added explicit `allow` rules in `JarvisController.jarvisOpenCode.extraRules` so hidden Jarvis OpenCode chats never stall/fail on an unseen `Ask` prompt.
- **Hardened `WebSearchManager`:** Wrapped all OkHttp responses in `.use { ... }` (fixing socket leaks), added automatic `searchLite()` fallback on non-2xx HTTP & network exceptions, decoded `uddg=` redirects in Lite results, and enabled `retryOnConnectionFailure(true)`.
- **Zero-key `web_search` IPC command:** Exposed via `UnixIpcServer` (with outbound redaction) and advertised in `HandoffPacketBuilder`.

### New in `v3.0.0-antipro.29` (Jarvis Post-Answer `IDLE` Fix)
- **Stops saying/showing `THINKING / Working` after answering:** Added `JarvisController.shouldReportThinking(isBusy, turnSpoke, hasRunningTool)` so once `turnSpoke == true`, Jarvis immediately drops to `IDLE` unless a real non-Jarvis background tool is still `RUNNING`.
- Clears stale `agyBusyUntil` after speaking finishes when no tool is running, and cuts the lingering activity pill from **`5 s` → `1.5 s`**.

### New in `v3.0.0-antipro.28` (Jarvis Reliability & Hinglish Voice Fixes)
- **Barge-in OFF-state race fixed (`JarvisController`):** Never reopens mic if Jarvis was turned OFF during the handoff window; raised AudioFlinger settle delay from `120 ms` → **`180 ms`** for Dimensity 7020 / Android 15.
- **Hinglish mid-thought pause fix (`JarvisController` + `TurnEndDetector`):** Added `aur`, `lekin`, `kyunki`, `kyuki`, `toh`, `ki`, `ya`, `matlab`, `phir`, `fir`, `agar`, `jab`, `yaani` to both `continuation` and `TurnEndDetector`, fixed single-word matching, and scaled `requiredSilenceMs(text, baseOverrideMs = base)`.
- **Stuck "LISTENING" STT fix (`AndroidSpeechTranscriber`):** Sets `active = false` and emits an error prompt after exhausted network/unknown retries; guarantees `restoreBeep()` on `stop`/`cancel`.
- **Fan noise floor + monotonic clock (`FullDuplexBargeInMonitor`):** Switched echo guard to `SystemClock.elapsedRealtime()` and enabled capped non-speech ZCR noise-floor adaptation (`<= thresholdRms * 1.25`) so ceiling fans adapt smoothly without loud hiss bursts poisoning subsequent speech.

### New in `v3.0.0-antipro.27` (Blood Browser `v0.1.11`, Bloodshot `v0.1.1`, UI/UX Pass & Edge-Case Hardening)
- **Blood Browser upgraded:** `v0.1.2` → **`v0.1.11`** (`12.7 MB` `.gz` Linux `arm64`).
- **Bloodshot Studio (`anomalyco/bloodshot` `v0.1.1`):** Added `BloodshotHelper` (safe `--set` validation, `still`/`render`/`qa` arg builders, starter `.blood` template), `bloodshot_info` / `bloodshot_template` IPC & `antipro_exec` actions, and **Bloodshot Studio** card in `Control Hub → Tools` (`Copy x64 Install`, `Copy .blood`). Honest note: no `linux-arm64` prebuilt exists yet — render on paired PC/x64 or macOS arm64.
- **`Tools` tab UI/UX pass:** Live **`X/6 ready`** counter, **`LinearProgressIndicator`** bars on both `Setup All (Verified)` and each downloading row, updated `v0.1.11` copy.
- **Permanent verification gate:** Added `scripts/antipro-verify.sh` running Rust tests, all 25 Kotlin suites, JUnit XML check, APK build, `zipalign`, and signing cert match.
- **5 edge-case/math/workflow fixes:** Pipe-buffer deadlock in `BloodBrowserMcpHelper.fetchPublicMarkdown`, RFC 6598 CGNAT/Tailscale (`100.64.0.0/10`) block, `NaN`/`Infinity` + `Locale.US` decimal guards in `BloodshotHelper`, `NaN`/`Infinity` guards in `VideoVerifyGate` & `CompactToolDispatcher`, and corrupt `.gz` `.tmp` cleanup + negative size clamp in `OptionalAssetDownloader`.

### New in `v3.0.0-antipro.26` (Encrypted BYOK Hugging Face Token + NeuTTS Mini 1)
- **Encrypted Hugging Face Token card** in `Control Hub → Tools` (`KeystoreCrypto` AES-256-GCM, app-private only — never synced or logged).
- **Strict HF-only Bearer guard:** `OptionalAssetDownloader.isHuggingFaceHost` ensures the token is only ever attached on HTTPS requests to `huggingface.co` or `*.hf.co`.
- **Verified `NeuTTS Mini 1` URL:** `neuphonic/neutts-mini-1/resolve/main/neutts-backbone-q8_0.gguf` ready for 1-tap download once a read-only HF token is saved on device.

### New in `v3.0.0-antipro.25` (Dedicated `Tools` Tab + Auto Setup & Verified Downloads)
- **Expanded `ControlHubSheet` to 4 tabs:** `Agents` · `Memory` · `Safety` · **`Tools` (`टूल्स`)**, with Quick Dock **`More/और`** mapped directly to `Tools`.
- **`OptionalAssetDownloader`:** HTTPS-only, storage-guarded, atomic `.tmp` rename, `.gz` extraction, live `StateFlow` progress for verified public ungated assets (`Silero VAD 2.1 MB ONNX` + `Blood Browser v0.1.2 12.5 MB .gz Linux arm64`). Gated/manual models are honestly labeled `Gated` / `Manual`.
- **First-launch auto-setup:** `AntiGemApplication` automatically creates `~/.agents/models/{bin,neutts,ocria}` and `~/.agents/mcp`, and auto-registers `blood-browser.json` whenever installed.
- **Always-visible `ProviderVaultPresets`:** Tapping **`Use`** in `Tools` jumps straight to `Agents` with `+ Provider` opened and pre-filled.

### New in `v3.0.0-antipro.24` (1-Tap UI Controls)
- **1-tap `ProviderVaultPresets` chips** in `Control Hub → + Provider` to auto-fill ID, Base URL, and model (`Groq Whisper STT`, `Gemini Live`, `DeepSeek Flash`, `Kimi`, `OpenRouter`).
- **1-tap `Copy Blood MCP` & `Model Paths` buttons** in `Control Hub` (auto-registers `~/.agents/mcp/blood-browser.json` if installed and copies exact `~/.agents/models/` paths).

### New in `v3.0.0-antipro.23` (Default Fast Tools + Auto-MCP)
- **Blood Browser default when installed:** `UnixIpcServer` auto-registers `~/.agents/mcp/blood-browser.json` on startup if `~/.agents/models/bin/blood-browser` is present, exposes URL-guarded, bounded-timeout **`blood_fetch`** (RTK-trimmed & redacted) and **`blood_mcp_config`** IPC commands, and falls back cleanly (`BINARY_MISSING`) when absent.
- **`CompactToolDispatcher` (`antipro_exec`) default in handoffs:** `HandoffPacketBuilder` advertises `antipro_exec` + `blood_fetch` so switched agents default to compact fast tools.
- **`ControlHubSheet`:** Displays live Blood Browser default/fallback status alongside `LocalModelRegistry`.

### New in `v3.0.0-antipro.22` (Hardware-Aware Ecosystem + Edge-Case Hardening)
- **`LocalModelRegistry`:** Optional `~/.agents/models/` registry (`silero_vad`, `wake_word`, `neutts_mini_1` 81 MB, `ocria_nano_15` 55 MB, `blood_browser` 26 MB arm64) capping background mobile CPU threads to **`2`** for Dimensity 7020 / 120 Hz UI responsiveness.
- **`BloodBrowserMcpHelper`:** Read-only public Markdown MCP helper blocking loopback, RFC 1918 (`10/8`, `172.16/12`, `192.168/16`), IPv6 local (`fc/fd/fe80:`), and sensitive auth/banking hosts & paths without false-blocking public docs like `/docs/authentication.html`.
- **`ProviderVaultPresets`:** 5 curated templates (`Groq Whisper STT`, `Gemini Live BYOK WSS`, `DeepSeek Flash`, `Kimi Moonshot`, `OpenRouter`).
- **`CompactToolDispatcher`:** Single compact `antipro_exec` meta-tool replacing 6 verbose tool schemas; parses `duration|transcript` for `video_verify`.
- **Edge-case & math fixes:** Overflow-proof `LowBandwidthPolicy.backoffDelayMs`, negative `amount` clamp in `PropertyCrmStore.formatInr`, non-existent `homeDir` usable-space fallback in `LocalModelRegistry`, and cached `appContext` in `UnixIpcServer`.

## Build From Source
```bash
# 1. Test & cross-compile Rust core (optional — prebuilt .so is committed)
cd rust/antipro_core && cargo test

# 2. Run AntiGem Pro Kotlin test suites & build side-by-side arm64 APK
JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64 ./gradlew \
  -PappId=ai.antipro -PappName="AntiGem Pro" -Pabi=arm64 \
  :app:testDebugUnitTest \
  --tests "ai.antigem.data.pro.*" \
  --tests "ai.antigem.data.ipc.*" \
  --tests "ai.antigem.data.automation.*" \
  --tests "ai.antigem.data.voice.*" \
  --tests "ai.antigem.data.local.TermuxRelocationTest" \
  :app:assembleDebug
```

## Recent Releases (`v3.0.0-antipro.49` – `v65`)
- **`v3.0.0-antipro.65`:** Global **BloodMotion v0.6.0** HTML-to-video MCP integration (`BloodMotionHelper.kt`): auto-registers `~/.agents/mcp/antipro-bloodmotion.py` + `antipro-bloodmotion.json` + `~/.agents/skills/bloodmotion/SKILL.md` + `opencode.json` + `DeferredMcpCatalog` via `UnixIpcServer.start()`. Exposes `bloodmotion_status`, `bloodmotion_install` (on-demand 46.25 MB `linux-arm64` download with strict `SHA256SUMS` verification — 0 MB APK bloat), `bloodmotion_check`, and `bloodmotion_render` (emits `media.render.done` on `ProEventBus`). Clearly detects Ubuntu/glibc `arm64` vs plain Termux/Bionic.
- **`v3.0.0-antipro.64`:** Fixed `UnixIpcServer` `ConnectionRefusedError` after the 1st call: held a strong `@Volatile private var boundLocalSocket: LocalSocket?` reference so ART GC finalizer never closes the listening server FD mid-session, added resilient retry + `finally` cleanup in the accept loop, closed `boundLocalSocket` in `stop()`, and wrapped `s.connect()`/`json.loads()` in `CodeModeSdkHelper` (`antipro_sdk.py`) to return structured JSON errors instead of uncaught tracebacks.
- **`v3.0.0-antipro.63`:** Code Mode & lazy tool discovery: (1) added `CodeModeSdkHelper` auto-installing zero-dependency `~/.agents/sdk/antipro_sdk.py` + `~/.agents/skills/code-mode/SKILL.md` via `UnixIpcServer.start()` (wrapping only verified IPC commands with `peer_uid_denied`, `TaintFirewall`, and `AntiproGuardEngine` enforced), (2) added server-side keyword filtering to `DeferredMcpCatalog.compactIndex(query)` + seeded `guard_eval`, `guard_audit`, `guard_profile`, `desktop_preview_state`, (3) added `search_tools` and `get_tool_schema` lazy discovery tools to `JarvisMcp` so agents avoid loading 50+ full JSON schemas every turn.
- **`v3.0.0-antipro.62`:** Integrated in-app Fullscreen X11 viewer + smooth JPEG streaming + PulseAudio audio bridge: (1) tapping `Full` now expands edge-to-edge inside AntiGem Pro (`DesktopPreviewState.fullscreen`, `DesktopMiniPreviewOverlay`) instead of launching external `ai.antigem.x11` (which showed `"Not connected"` side-by-side without `sharedUserId`), keeping `X11 App` separate with a clear tip, (2) replaced slow 2.5s lossless PNG polling with atomic JPEG (`q=55`/`q=72`, `RGB_565`, 40ms `Smooth` loop + live FPS badge + `Eco` 1.5s toggle), (3) added PulseAudio loopback audio bridge (`PULSE_SERVER=127.0.0.1`) across `X11DesktopManager` (`startAudio`/`stopAudio`/`installAutomationDeps` includes `pulseaudio`), `DesktopMcpHelper` (`ensure_audio` + `has_pulseaudio`/`has_ffmpeg`), `DesktopMiniPreviewOverlay` (Mute/Enable Audio icon), and `X11DesktopPage`.
- **`v3.0.0-antipro.61`:** Fixed the final 3 P2 polish items from the `v60` Moto G54 5G audit: (1) `AgentTraceStore.init()` now reloads persisted `traces.jsonl` spans via pure-Kotlin `loadLocked()` so `trace_summary` survives restarts, (2) `JarvisMcp.call()` now propagates `isError: true` responses into `toolOk = false` for accurate `AgentTraceStore` and `LoopGuard` outcomes, (3) `WebSearchMcpHelper` now matches single/double-quoted DDG Lite links in either attribute order, sends Wikimedia `User-Agent`/`Accept` headers, and returns structured `errors` diagnostics when both fallbacks return empty.
- **`v3.0.0-antipro.60`:** Fixed 3 real bugs caught by the on-device `v59` audit: (1) `DesktopMcpHelper.find_x11_socket()` now runs a real `AF_UNIX` `s.connect(p)` probe (0.25s timeout) so stale `.X11-unix/X0` socket files never report `display_socket_live: true`, (2) `has_atspi_bus` probe now calls `Atspi.init(); Atspi.get_desktop(0)` instead of lazy `Atspi.init()` so missing accessibility bus is reported honestly, (3) `VoiceEngineRouter` now detects real `~/.agents/models/` layout (`silero_vad.onnx` + `tinyasr/*.tzf`) in addition to legacy `~/.agents/voice-models/`, activating `TIER_B_OFFLINE_ONNX` (`offline_pack_ready: true`).
- **`v3.0.0-antipro.59`:** Fixed all 3 P0/P1 bugs from the on-device `v58` audit: (1) added `JarvisMcp.handlesTool(name)` and updated `AndroidLocalBridgeServer.executeMcpToolCall()` so all non-`jarvis_`-prefixed `v51–v58` tools route to `JarvisMcp.call()` instead of returning `Unknown tool: <name>`, (2) isolated `Atspi.init()` / tree walking inside a child subprocess in `DesktopMcpHelper` so GLib `atspi-ERROR` never kills the `antipro-desktop` MCP server and added honest `has_atspi_bus` probing in `desktop_env_check`, (3) auto-synced `DesktopPreviewState` in `X11DesktopManager.refreshNow()` so manually launched `termux-x11` sessions activate the floating Mini Preview and loopback `scrot` capture.
- **`v3.0.0-antipro.58`:** Wired `v57` helpers live in `JarvisMcp` (`semantic_search`, `semantic_upsert`, `calendar_upcoming`, `contacts_find`, `saf_list`, `offline_queue_status` + auto-index from `mem_assert`/`fix_record`), hooked `OfflineActionQueue.processBatch()` replay into `CheckpointBackgroundWorker`, cleaned unused `runCatching` warnings across core/guard/IPC files, fixed `DesktopMiniPreviewOverlay` (`ContentScale.Fit` + `DesktopPreviewMath` + real bounds + 2.5s loopback `scrot` refresh + `X11DesktopManager.start/stop` wiring), fixed `DesktopMcpHelper` (`$TMPDIR`/`$PREFIX` X11 socket resolution, `ai.antipro`/`ai.antigem` Termux detection, real Termux package names, `hasattr(gi, "require_version")` guard), added `termux-x11` loader package/signature mismatch diagnostics & `at-spi2-core` in `X11DesktopManager`, and added `V58LiveWiringTest`.
- **`v3.0.0-antipro.57`:** Native Rust `antipro-guard` port (`rust/antipro_core/src/guard.rs` + JNI exports + rebuilt 16 KB–aligned `libantipro_core.so`, `24/24` Rust tests) wired into `RiskInterceptor`, Control Hub `LocalLlmDownloaderCard` (all 5 models, resumable HTTPS + SHA-256 progress bar + delete), `SemanticMemoryIndex` (offline hashed word+trigram cosine similarity + optional `EmbeddingGemma 2` hook), `WakeWordVadEngine` (RMS+ZCR gate + `ten-vad`/`sherpa-onnx` model manager), scoped `PersonalIntegrationsHelper` (`CalendarContract`, `ContactsContract`, `SAF`), `OfflineActionQueue` + WorkManager `CheckpointBackgroundWorker`, and `V57FullStackTest`.
- **`v3.0.0-antipro.56`:** Live `AntiproGuardEngine` enforcement in `JarvisMcp` (`phone_shell_exec`, `phone_tap`, `phone_type`, `phone_app_open`, `phone_deep_link`, `phone_uninstall` + `observeOutcome()` into `LoopGuard`), IPC `guard_profile` / `guard_audit` / `guard_eval` endpoints in `UnixIpcServer`, 2026 LLM catalog (`Gemma 4 E2B LiteRT-LM` + `EmbeddingGemma 2`), live `NotificationAutoTriage` summary in `AntiproGuardCard`, and `V56GuardWiringTest`.
- **`v3.0.0-antipro.55`:** Full `antipro-guard` middleware implementation (`AntiproGuardTypes`, `CapabilityGuard`, `RiskInterceptor`, `LoopGuard`, `GuardAuditLog`, `PendingApprovalQueue`, `AntiproGuardEngine`), split approval routing (`GuardApprovalReceiver` for Medium risk + translucent `BiometricApprovalActivity` for High risk using built-in `android.hardware.biometrics.BiometricPrompt`), isolated Control Hub `AntiproGuardCard` (Capability Profile Pill, `N Pending` FIFO queue card, inline `LoopGuard` escalation card, audit log viewer), `NotificationAutoTriage` deduplication fix, and `V55AntiproGuardTest`.
- **`v3.0.0-antipro.54`:** X11 `exit 100` fix (`DEBIAN_FRONTEND=noninteractive`, `dpkg --configure -a`, conflict cleanup, `apt-get install -f -y` retry, `extractErrorSummary()`), one-tap **Install Automation Deps** button, live wiring (`SmartTurnScorer` in `TinyAsrTranscriber`, `AgentTraceStore.record()` in TinyASR/Jarvis/IPC, `TaintFirewall` in `FreeWebSearch`/notifications/IPC, 9 new Jarvis MCP tools), tap-to-click + `Sm`/`Lg` + haptic + 3-min idle auto-pause on `DesktopMiniPreviewOverlay`, Pro `AppUpdateManager` checks (`vishxtr/antigem-pro`), resumable SHA-256 `LocalLlmRuntimeAdapter` downloader, IPC hardening (`MAX_LINE_CHARS`, peer UID check, `since_seq` cursor, `FileLeaseManager.renew()`), `NotificationAutoTriage`, opt-in `TelegramBridgeHelper`, `PermissionModeTileService`, and Control Hub trace/LLM status UI.
- **`v3.0.0-antipro.52`:** On-demand **`antipro-desktop`** MCP server (CLI-first, `DISPLAY=:0` on demand, AT-SPI2 tree first, `xdotool` click/type with `grab_focus()` fix, fallback `scrot`/`maim`), `desktop-gui-control` routing skill, and draggable in-app **`DesktopMiniPreviewOverlay`** floating window.
- **`v3.0.0-antipro.51`:** Wave 1–3 Agentic Supercharge — `TaintFirewall` (CaMeL + Goose `PermissionMode` + CSRF), `TemporalMemoryGraph` (+ fix-memory), `ProMcpBundleHelper` (`antipro-memory`, `antipro-code`, `antipro-docs`), `TaskDagStore` (`.beads/issues.jsonl`), `MacroReplayStore`, `SelfSkillGenerator`, `AgentTraceStore` (OTLP JSON), `SmartTurnScorer`, `LocalLlmRuntimeAdapter`, expanded `AntiProHarness` (18 checks), and Control Hub UI/UX cards.
- **`v3.0.0-antipro.50`:** Auto-registered `antipro-web-search` (`antipro_web_search` + `antipro_web_fetch` with direct DDG/Wikipedia/Jina fallbacks) into `~/.config/opencode/opencode.json` and disabled paid built-in `websearch` when unset.
- **`v3.0.0-antipro.49`:** Rust `distill_html_to_markdown`, 100% free parallel `FreeWebSearch`, `AgentLoopGuard`, and persistent harness baseline.

## Honest Known Limitations
- **Physical device check (Moto G54 5G):** Automated Rust/JUnit/Python tests, live VM GTK3 E2E tests, and release binary checks are run here; on-device verification is done after install.
- **Cold R8 `assembleRelease`:** Occasionally hits the 10m shell cap right after R8 finishes; re-running the Gradle task against the warm daemon completes packaging in ~20–60 s.
- **External models:** No heavy LLM/VAD/wake-word weights are bundled in the APK (kept lean at ~51.75 MB under GitHub's 100 MB limit); models live on demand under `~/.agents/models/`.

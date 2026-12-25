# AntiGem Pro (`ai.antipro`) — Master Roadmap & Tracker

> **Last updated:** 2026-12-25
> **Target device:** Moto G54 5G (12 GB RAM, `arm64-v8a`, 120 Hz LCD)
> **Package ID:** `ai.antipro` (10 ASCII chars, side-by-side with official `ai.antigem`)
> **Isolated Ports:** `BRIDGE_PORT=1242`, `HUB_PORT=1243`, `BROWSER_MCP_PORT=8770`
> **Signing Keystore:** `/home/antigravity/.android/debug.keystore`
> **Signing Cert SHA-256:** `2cb5dbe0134c99bfe94731e341eef29018a5f352696f04462ac8fced5cd7de78` *(must stay identical across all future builds so Android updates in-place with zero data loss)*
> **Latest Verified APK:** `app/build/outputs/apk/debug/antiGem-debug.apk` (`98M`)
> **Latest APK SHA-256:** `e6122baeb3d7ff2d698398a3338c4c4602d1534014d92e6da6dbab20951c2e25`
> **Rust Native Core:** `lib/arm64-v8a/libantipro_core.so` (`378,544` bytes stripped ELF — 6 JNI hot paths: `UiTreeDiff`, `BuildDigest`, `SensitiveScreenRedactor`, `SharedMemoryStore` scorer, `RepoOutlineMapper` code & recursive dir walker)
> **Latest Test Run:** `BUILD SUCCESSFUL in 3m 14s` — **29/29 Kotlin unit tests** + **6/6 Rust `cargo test` tests passing**
> **Permanent Workflow Rule:** Always proactively find real gaps and fix them automatically without waiting to be asked. Never hallucinate unverified features.

---

## 1. Completed & Verified in Current APK

### Core App Isolation & Build Stability
- [x] Side-by-side package ID `ai.antipro`, app name `AntiGem Pro`, `arm64` ABI target.
- [x] Isolated ports `1242` / `1243` / `8770` in `app/build.gradle.kts`.
- [x] Google Maven Central mirror ahead of Maven Central / Gradle Plugin Portal to bypass HTTP 429 rate limits.
- [x] CI workflow template `.github/workflows/antipro-ci.yml` supporting optional `ANTIPRO_DEBUG_KEYSTORE_BASE64` secret.
- [x] Merged 13 files from `vishxtr/antigem-agent-kit/patches/antigem-v209-upgrades.patch` (incl. `CommandPaletteSheet.kt`, `MarkdownBlockCache`, browser hibernation, coroutine delay/cancellation fix).

### Unified Brain, Sessions, Memory & Safety
- [x] `SharedSessionStore.kt` — links runs across all 5 coding agents (`agy`, `opencode`, `claude`, `codex`, `dsh`) under one logical session envelope (`~/.agents/sessions/sessions.json`, atomic writes).
- [x] `SharedMemoryStore.kt` — searchable, pinned cross-agent memory (`~/.agents/memory/memory.json`) + unified `~/.agents/RULES.md`, auto-injected on handoffs.
- [x] `QuotaWatcher.kt` — unified fallback priority order (`AGY → OPENCODE → CLAUDE → CODEX → DSH`), Ask-vs-Auto switch toggle, cooldown loop guard, `429`/`RESOURCE_EXHAUSTED` classifier.
- [x] `SettingsApprovalStore.kt` — one-time explicit security approval grants (`session` / `24h` / `always`) with revoke/revoke-all.
- [x] `SettingsProfiles.kt` — built-in one-tap presets (`coding_focus`, `voice_hands_free`, `battery_saver`).
- [x] `SettingsAuditLog.kt` — bounded ring buffer (last 50 changes) with timestamps, old/new values, `jarvis_settings_history`, `jarvis_rollback_settings`, and one-tap Undo in UI.
- [x] `ProSkillsBootstrap.kt` — auto-extracts bundled `assets/pro_skills/` into `~/.agents/skills/` on launch/upgrade and syncs across all 5 coding agents.
- [x] `JarvisTeams.kt` — full `TeamCore` CRUD, pause/resume, task control, and idempotent `omega-squad.json` blueprint deploy.

### High-Speed IPC & Custom Tools
- [x] `ProEventBus.kt` — sub-ms in-process `MutableSharedFlow` pub/sub bus replacing polling loops in `android_watch_wait`.
- [x] `FileLeaseManager.kt` — advisory TTL file/branch leases preventing parallel Team edit collisions (auto-released on handoff and TTL expiry).
- [x] `UnixIpcServer.kt` — app-private `AF_UNIX` JSONL socket (`<files>/run/antipro-ipc.sock`, `0600`) running alongside HTTP bridge.
- [x] `ProCliShimBootstrap.kt` — installs executable `~/.local/bin/antipro-ipc` helper for bash/Termux/CLI agents.
- [x] `BuildDigest.kt` — compresses build/test logs to failing/error lines + file:line pointers (~90% fewer tokens).
- [x] 11 custom MCP tools wired into `JarvisMcp.kt`:
  - `ipc_publish`, `ipc_wait_event`, `ipc_recent_events`, `ipc_lock_acquire`, `ipc_lock_release`, `ipc_lock_list`, `ipc_status`
  - `git_checkpoint_save`, `git_checkpoint_rollback`, `build_test_digest`, `app_diagnose_health`
- [x] 10 unified brain MCP tools wired into `JarvisMcp.kt`:
  - `jarvis_session_list`, `jarvis_session_attach`, `jarvis_memory_put`, `jarvis_memory_search`, `jarvis_rules_get`, `jarvis_rules_set`, `jarvis_quota_status`, `jarvis_set_fallback_order`, `jarvis_request_security_change`, `jarvis_apply_profile`
- [x] Existing Jarvis tools: 13 Teams tools, `jarvis_list_all_settings`, `jarvis_set_settings_batch`, `jarvis_settings_history`, `jarvis_rollback_settings`, `jarvis_handoff_to_agent`, `jarvis_sync_shared_skills`.

### Token-Saving Screen Engine & Voice
- [x] `ScreenWatcherState.kt` hooked into `AutomationAccessibilityService.onAccessibilityEvent` (0-token event ring buffer + emits on `ProEventBus`).
- [x] `SensitiveScreenRedactor.kt` — masks passwords (`isPassword`), OTPs, card digits, and bearer/API tokens before text leaves the phone.
- [x] `TokenSavingsTracker.kt` — tracks estimated tokens saved and no-screenshot %.
- [x] `UiMacroStore.kt` — reusable multi-step macro cache (`~/.agents/macros/macros.json`, with pure-Kotlin `saveRawJson`).
- [x] `UiTreeDiff.kt` — pure-Kotlin line-based diff normalizing volatile `[e#]` element IDs.
- [x] `DeviceSafetyPolicy.kt` — `TIER_0` / `TIER_1` (`UserConfirm.ask` prompt) / `TIER_2` block (protects `ai.antigem` and `ai.antipro`, sensitive banking/auth apps) enforced on both `android_adb_shell` and `android_batch`.
- [x] `AndroidAutomation.kt` — semantic short roles (`btn`, `in`, `tog`, `chk`, `img`, `txt`, `list`), `compact`, `diff`, `android_watch_status`, `android_watch_wait` (0-polling), `android_macro_save/run/list`, `android_token_savings`.
- [x] Silenced continuous voice cues (`AndroidSpeechTranscriber.kt` extended silence + brief safe mute/restore, `JarvisController.kt` silenced follow-up cues, `JarvisPreferences.kt` `earcons = false` default).

### UI/UX Upgrades
- [x] Floating Bolt button opening `ProCommandPaletteHost.kt` + `CommandPaletteSheet.kt`.
- [x] 3-tab `ControlHubSheet.kt`:
  - **Agents:** fallback priority reorder, Ask-vs-Auto switch toggle, shared session timeline, one-tap handoff, Teams buttons, **Live IPC Bus & File Leases** card with one-tap **Unlock All**.
  - **Memory:** one-tap 5/5 skills sync, editable `~/.agents/RULES.md`, pinned/searchable shared memory CRUD.
  - **Safety:** live Token-Savings meter, one-tap Profiles, active Security Approval Grants with Revoke/Revoke All, and Settings Audit Log with Undo Last.

---

## 2. Pending Roadmap — Approved-on-Demand Next Phases

### Phase A — GitHub Self-Backup, Auto-Sync & Restore (Implemented Core!)
- [x] **`GitHubConfigSync.kt`:** Secret-scrubbed export/restore of `antipro-state/` bundle (`RULES.md`, `memory.json`, `macros.json`, `config.json`, `manifest.json`) with atomic writes and optional `git` push/pull.
- [x] **MCP Tools:** `github_backup_now`, `github_restore_config`, `github_sync_status` + **Backup Now / Restore Setup** UI buttons in `ControlHubSheet`.
- [ ] **Auto-Fetch on Fresh Install / First Launch:** Requires connecting the GitHub plugin and pointing to a private config repo.
- [ ] **CI Auto-Build Integration:** Push branch + `.github/workflows/antipro-ci.yml` once GitHub plugin is connected.

### Phase B — Close Real Gaps (Reliability + Daily Flow)
- [x] **Unified Security Gatekeeper (`SecurityGatekeeper.kt`):** Wired into `JarvisMcp.requestSecurityChange(...)` checking `SettingsApprovalStore` scoped grants (`session` / `24h` / `always`).
- [x] **Persistent Zero-Token Watch Rules (`WatchRuleStore.kt`):** Hooked into `ScreenWatcherState` with `android_watch_rule_add/list/delete`.
- [ ] **Wire `QuotaWatcher` directly into all 5 CLI turn-error streams** (`agy`, `opencode`, `claude`, `codex`, `dsh`) so `429` / `RESOURCE_EXHAUSTED` automatically emits `QuotaEvent` on `ProEventBus`.
- [ ] **Inline Chat UI Overlays in `ChatScreen.kt`:** Live Agent + Quota Pill, Inline Quota-Exhausted Banner, Session Timeline strip, Changed Files Checkpoint Strip.
- [ ] **SQLite WAL IPC Persistence (`~/.agents/ipc/bus.db`):** Optional upgrade so event history survives app restarts cleanly.
- [ ] **Unified Custom Provider Vault (`EncryptedSharedPreferences`):** One encrypted UI pushing OpenAI/Anthropic/local providers to `opencode`, `claude`, `codex`, and `dsh`.

### Phase C — Dynamic Multi-Domain Capabilities (Video, Media, Coding, Debugging, Voice)
- [x] **Dynamic Workflow Engine (`WorkflowRunner.kt`):** Built-in coding, debugging, git, and `ffmpeg` 9:16 video workflows emitting `workflow.*` / `media.render.done` events on `ProEventBus`.
- [x] **`media_ffmpeg_run` MCP tool:** Safe `ffmpeg` wrapper with digested output and render-done event.
- [x] **`repo_outline_map` (`RepoOutlineMapper.kt`):** Symbol/file map (classes, functions, line numbers only) across Kotlin, Java, Python, TS/JS, Go, and Rust.
- [x] **`android_intent_shortcut` (`AndroidIntentShortcuts.kt`):** Zero-UI-tree shortcuts (`wifi`, `bluetooth`, `dnd`, `battery`, `display`, `sound`, `storage`, `apps`, `accessibility`, `developer`, `date`, `airplane`).
- [ ] **Parallel Swarm & `git worktree` Isolation:** `swarm_spawn_parallel`, `swarm_collect_results`, and per-agent worktrees.
- [ ] **Voice Lexicon Fixer & Tier B Offline Full-Duplex Voice:** `VoiceLexiconFixer` + optional downloadable `silero-vad` / `sherpa-onnx` pack with auto-fallback to Tier C (`AndroidSpeechTranscriber`).
- [ ] **Optional Rust Native Crate (`antipro_core`, `arm64-v8a`):** Requires installing `aarch64-linux-android` Rust target + NDK linker in build env.

---

## 3. Delivery & Known Environment Constraints
- **APK delivery:** `antiGem-debug.apk` is `98M` (chat attachment cap is `8 MB`). Connect **Google Drive** or **GitHub** on the Plugins page to download/publish.
- **Rust target:** This VM currently has `x86_64-unknown-linux-gnu` only (no `aarch64-linux-android`), so current hot paths use lean pure Kotlin until the Android Rust target is added.
- **Never commit secrets:** Keep API keys, tokens, and signing keystores out of plain git commits (use GitHub Actions Secrets for CI signing).
- **Gemini consumer app:** No public API/API key exists; use `agy` login or Google AI Studio API key when cloud Gemini API is needed.

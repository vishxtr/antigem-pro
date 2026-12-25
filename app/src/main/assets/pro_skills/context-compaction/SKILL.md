---
name: context-compaction
description: Keep long-running agent sessions fast and accurate with anchored summaries, lazy tool use, and batch settings updates.
---

# Context Compaction & Efficiency

1. **Anchored summaries:** Before compacting or handing off a task between agents, preserve:
   - User goal & hard constraints
   - Exact decisions already made
   - Files modified & key line numbers
   - Latest build/test status and exact error message
   - Open questions / next single action
2. **Batch operations:**
   - Use `jarvis_list_all_settings(only_writable=true)` instead of fetching keys one by one.
   - Use `jarvis_set_settings_batch` to apply multiple setting tweaks in one round-trip.
   - Use `android_batch` for predictable UI action sequences.
3. **Compact outputs:**
   - Prefer `android_get_ui_tree(compact=true)` and targeted `filter` queries over full raw dumps.
   - Never dump giant logs verbatim—summarize key errors and line numbers.
4. **Contradiction hygiene:**
   - Treat newer verified facts (build outputs, git diff, live settings) as overriding older notes.

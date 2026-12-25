---
name: fast-android-control
description: High-speed native Android control using action bursts (android_batch), compact UI trees, and hybrid vision fallback.
---

# Fast Android Control

Use these rules to control Android quickly with minimal latency and token cost:

1. **Always start with `compact=true`:**
   Call `android_get_ui_tree(compact=true)` to get concise `[id] Role "label" @x,y` lines instead of verbose bounds and redundant flags.
2. **Use `android_batch` for multi-step flows:**
   Combine predictable steps (`tap`, `type_text`, `scroll`, `swipe`, `global_action`, `press_key`, `launch_app`, `wait_for`, `sleep`) into **one** `android_batch` call instead of 1 LLM turn per tap.
   - Keep `return_tree=true` and `compact=true` so you immediately see the end state.
   - Always use `wait_for` after navigation/app launch instead of blind long sleeps.
3. **Prefer the hidden virtual screen (`vscreen`):**
   Keep background app workflows on `screen="virtual"` so the user's main screen stays usable.
4. **Hybrid vision fallback:**
   Only call `android_screenshot` when the accessibility tree is empty/unreadable (WebViews, games, canvas, unlabelled custom views) or after an action fails twice.
5. **Safety tiers:**
   - Instant (no prompt): read screen/info, navigation, media, timers, status checks.
   - Ask first: sending messages/emails, modifying system settings, installing/force-stopping apps.
   - Never touch: banking/payments, 2FA/Private Space secrets, destructive wipes.

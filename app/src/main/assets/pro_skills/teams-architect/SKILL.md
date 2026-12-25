---
name: teams-architect
description: Create and orchestrate multi-agent teams using AntiGem's native Teams CRUD MCP tools and Omega Squad blueprint.
---

# Teams Architect

Use AntiGem's native **Teams** tools via `jarvis_mcp` when the user asks you to build a team of multiple AI agents:

1. **Inspect first:** Call `jarvis_teams` to see existing members, teams, open tasks, and Needs-you items.
2. **Create specialized members:** Use `jarvis_teams_create_member` with:
   - Short one-word name (`Aria`, `Dex`, `Nova`, `Vance`, `Echo`, `Sage`)
   - Right CLI agent (`agy`, `claude`, `codex`, `opencode`, `dsh`)
   - Tight least-privilege `access` (`read` for researchers/reviewers, `edit` for builders/testers)
   - Crisp `soul` instructions specifying exact inputs, outputs, and handoff criteria
3. **Form the team:** Call `jarvis_teams_create_team(name, purpose, lead, members)` — this automatically creates the shared team chat.
4. **Dispatch with clear DAG flow:**
   *Plan (Lead) → Research (`read`) → Implement (`edit`) → Review (`read`, second model/agent) → Verify (`edit`) → Report.*
5. **Manage lifecycle:**
   - Check/cancel/retry/reassign work with `jarvis_teams_list_tasks` and `jarvis_teams_control_task`.
   - Pause/resume teams with `jarvis_teams_pause`.
   - Answer approval gates with `jarvis_teams_answer` only with the user's explicit decision.
6. **Ready-made squad:** See `assets/blueprints/omega-squad.json` for a 6-member full-stack squad blueprint.

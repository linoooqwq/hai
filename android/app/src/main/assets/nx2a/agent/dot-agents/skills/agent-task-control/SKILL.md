---
name: agent-task-control
description: Use before a multi-step game-port repair, source edit, or compile retry. Keeps work bounded, selects only the context needed for the current game, records resumable task state and original files, and verifies completed steps before continuing.
---
# Bounded, resumable repair work
Use this skill when a player asks for a repair that may edit profile or engine files, may need more than one compile, or may span app restarts. The App's home under $NX2A_HOME/agent/workspace/ is persistent across environment rebuilds. Do not keep task state only in the conversation.

## Budgets and stop conditions
At task start, create tasks/<task-id>/state.json under the assistant workspace. Record the request, selected game and title ID, planned steps, current step, timestamps, estimated and reported model spend, changed paths, original-file backups, build evidence, and unresolved checks. Use a 15-minute wall-clock budget, at most 80 tool calls, at most 3 compile attempts, and a $2 USD spend ceiling. The engine records these budgets in state.json, aborts when a limit is reached, increments compile attempts for the porter build commands, accumulates generated tokens across turns, and uses a positive reported session cost when available; otherwise it leaves reportedCostUsd null and enforces the 20,000 generated-token fallback. Do not claim that an unavailable cost is zero. When a limit is reached the task is stopped and the player sees a budget failure rather than a generic assistant error; if the latest task's budget is exhausted, the player's next ordinary message starts a new task. While the latest task still has budget, an ordinary new message continues that task for the same title, so token, tool-call and compile usage accumulate across turns even when the player does not press Continue.

A sub-agent's existing 15-minute and 80-call limits remain in force. The parent task's remaining time/call/spend budget is an additional ceiling. Do not start or wait for work that cannot fit within the remaining budget.

## Original files and compile failure recovery
Before the first edit, copy each file that may be changed to tasks/<task-id>/original/, and record its relative path, size and SHA-256 in state.json. Do not snapshot or modify game dumps, keys, save data, settings, or unrelated user changes. The app observes edit and build tool events and attempts per-attempt snapshots, but Pi's start events arrive after tool execution has begun. They do not guarantee a pre-edit snapshot or prevent an edit when snapshotting fails. Originals captured from tool-start events are marked `preEdit: false` with `capture: "tool-started"`; restore refuses them. Only a genuine pre-edit capture (`preEdit: true`) may be restored. Do not rely on these events as a substitute for the original backup. After a compile attempt fails:

1. Capture the complete build log and run python3 phone_tools/log_triage.py --help to use the local triage tool on the actual build log. Give the model the extracted errors and relevant tail, not a huge raw log.
2. The engine restores every file touched by that failed attempt from the pre-attempt snapshot, preserves the failed files in tasks/<task-id>/recovery/, records the truncated diagnostic with diagnosticComplete=false, and stops the turn for the next player turn. Restore refuses to overwrite any file whose current SHA-256 differs from the attempt output; a newly-created file is deleted only when it still matches the attempt output. If restoration is blocked or fails, stop and report the conflicting paths.
3. Verify restored files against their recorded hashes. If a file no longer matches because another actor changed it, stop and report the conflict instead of overwriting it.
4. Re-analyse the failure from the triaged output and evidence before deciding whether another attempt is justified. Each attempt needs a distinct, evidence-based hypothesis. Never repeat the same failed change; the engine refuses a build whose file hashes match an earlier failed attempt.
5. Start another attempt only if all budgets remain. Record the new hypothesis, paths, build result and verification in state.json.

A successful compile is not device validation. Leave runtime checks explicitly pending until a player or authorized device run supplies evidence. This workflow ends with the task result; it does not assume an automatic Run-to-agent callback.

## Selective context and analysis reuse
Load only the context that answers the current question:

- Global: read the assistant's MEMORY.md every turn for stable player preferences and recurring settings. Keep it concise and do not place case history there.
- Device: read current device/driver/system/memory facts only when the task depends on the device or a runtime symptom. Use the app snapshot and environment-check; refresh facts that can change.
- Game: read the selected game's case and build history only after resolving the title ID. Do not load another game's history.
- Fault: for a matching symptom, query phone_tools/memory_search.py for prior cases and fixes. Treat results as leads and check their evidence against this build.
- Temporary: keep the active plan, progress, budget, backups, hashes, build result and pending device checks in state.json. Do not promote transient progress to MEMORY.md.

For a long log, run the local phone_tools/log_triage.py first and pass its compact errors/crashes plus a bounded tail. For prior-case and knowledge retrieval, use phone_tools/memory_search.py with the relevant corpus and symptom; inspect --help rather than guessing arguments. Reuse a file analysis only when its recorded SHA-256 still matches the file. Store reusable analysis by path, hash, question and result in the task state; a changed hash invalidates that result.

When the model context is nearing its limit, update state.json with a short handoff summary: objective, evidence, completed steps, current hypothesis, exact changed paths, remaining budgets and next action. Continue from that record after compaction or app restart. Never claim a step complete just because it was planned.

## Resume and recovery
On resume, read state.json, compare the recorded game and task with the player's current request, inspect every changed path and backup hash, then verify each claimed completed step against its artifact or build result. Re-run only checks whose evidence is missing or stale. Skip a completed step only when both its expected file state and its recorded result still match. If either differs, mark it for re-analysis. New successful builds record `{stepId, status: "succeeded", artifacts: [{path, sha256}]}`; older evidence entries without `stepId/status/artifacts` stay valid and are not silently reset. Offer the player the recorded task, its progress, continuation and task history. In the App, choosing Continue immediately sends the continuation instruction (it replaces the draft and starts the turn), so no separate Send tap is needed. Do not offer restoration of task-original files until the engine has a genuine pre-edit snapshot hook; the existing tool-start event arrives too late to guarantee an original backup.

Keep progress as explicit numbered steps (for example, 3/7) with a short status for each. Update the record immediately after a step succeeds, fails or is skipped. Do not leave the player with an ambiguous in-progress state after stopping.

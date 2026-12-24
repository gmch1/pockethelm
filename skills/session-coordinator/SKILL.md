---
name: session-coordinator
description: Reuse and coordinate persistent Codex, DSH (DeepSeek Harness), or other coding-agent sessions when the user asks one AI to drive another, continue delegated work, or hand work across models. Keeps implementation and review follow-ups in the same native session. Does not start delegation for ordinary coding or review tasks.
---

# Persistent coding sessions

Use the user's current division of work. If they ask you to implement, test, or review directly, do it yourself; this skill is not authorization to delegate. Preserve the chosen provider, plan, model, and reasoning setting.

## Resolve before creating

Identify the environment alias, canonical workspace path **on that environment**, engine (for example `codex` or `dsh`), and workstream/role. These four fields identify a reusable session. The same role in two independent worktrees is separate. A model or quota-plan change alone does not create a new session identity.

Use `skills/session-coordinator/scripts/sessions.py` (also installed at `~/.codex/skills/session-coordinator/scripts/sessions.py`) to inspect recorded native sessions. The default index lives in `~/.local/state/agent-session-coordinator/sessions.json`, outside the repository; `--state` can override it for tests. It contains session pointers and observed model/plan names, never keys, tokens, full transcripts, or connection strings.

Start with `list --project <CANONICAL_PATH>` so a slightly different `--environment` or `--role` label does not hide an existing session, then use `get` for an exact four-tuple lookup:

```sh
python3 skills/session-coordinator/scripts/sessions.py list --project /workspace/app --engine dsh
python3 skills/session-coordinator/scripts/sessions.py get --environment 249 --project /workspace/app --engine dsh --role review
python3 skills/session-coordinator/scripts/sessions.py bind --environment 249 --project /workspace/app --engine dsh --role review --session EXISTING_ID --reason 'Adopt the existing review session after checking its task'
```

If no matching binding exists in the index, inspect the engine's existing session list and project task document first. Bind an existing matching workstream when identifiable. Do not pick the most recently used session blindly: it may belong to the user's own work or another controller. An ambiguous candidate is a reason to clarify ownership, not to start multiple replacements.

The optional `--model` and `--plan` record observed selections without changing the remote agent. The helper runs on the POSIX controller and uses `flock` to serialize local index updates. `get` returns exit code 3 for no binding; that result does not itself authorize remote creation.

## Continue one workstream

- Before sending, read that exact session's state and recent tail. Match its environment/workspace and check whether an earlier instruction is still executing. One controller sends at a time; do not race a human or another agent writing to the same session.
- Keep requirements, implementation, review corrections, and verification of the same task in the same session. Send a concise delta and the task-document path rather than repeating the whole project brief.
- **Codex**: use the installed app-server's `thread/resume` on the saved thread ID, then its normal turn API. Consult the project adapter code for its exact current schema; do not invent generic CLI flags or write the product's database.
- **DSH (DeepSeek Harness)**:
  - Do **not** force a `read-only` sandbox or override DSH permission presets unless the user explicitly asks for sandboxing; normal review or collaboration does not require wrapping DSH in extra sandbox flags.
  - Check whether `dsh-web.service` or another active DSH host already owns the target session. An active `dsh-web` session holds a write lock (`already owned by an active write handle`), so do not spawn a competing `dsh --profile headless` process against the same session.
  - Note that `dsh --profile headless` does **not** automatically inherit the `web` profile's default model or `@deepseek-ai/dsh-credentials-local` plugin. Before starting a standalone `headless` run, verify credentials and model configuration instead of blindly guessing flags; if the user already started or named a running DSH session, read its output and coordinate with that session rather than duplicating work.
  - For read-only status/output inspection without injecting a prompt, native DSH session logs are stored under `~/.dsh/sessions/--<path>--/<sessionId>/` (zstd-compressed JSONL).
- While running, use the engine's existing follow-up queue or steering operation as the user requested. A timeout, reconnect, model change, or review round is not a reason to create another thread. If submission has an unknown outcome, query the command receipt/history using its command ID before any retry.
- Do not start another agent to ask for status. Read status without injecting a prompt. Gather review findings once in the existing task document and send one focused follow-up.
- Prefer the existing model route during a workstream. When the user requests switching, check availability and verify the applied selection. Never silently replace the requested model or change subscription plans. Record observed model/plan metadata in the binding after verification.

## New sessions and cross-model work

Create a new session for a genuinely independent objective, an isolated worktree, or an unrecoverable/unsuitable old context. Record the reason. For a replacement, `bind --replace OLD_ID --reason '…'` checks the previous pointer atomically and retains its history. If creation/dispatch times out, reconcile the native session list/receipt first; do not retry creation blindly. Never delete old conversations to tidy a list.

Across engines, keep a separate native session pointer for each participant under the same task document. Pass a concise handoff: objective, constraints, current commit/diff, decisions, review IDs, validation evidence, and next action. Do not replay every tool log.

Conversation history and prompt/KV caching are different. Stable prefixes and continued sessions can improve reuse, but cache lifetime and hits are provider-specific; changing models does not transfer KV state. Report savings only from measured usage. Do not force all unrelated projects into one ever-growing conversation to chase a cache.

## Completion

Report task outcome and next action in normal language. Put native IDs, raw events, commands and intermediate logs in the private index or expandable diagnostics. The helper only stores pointers: it neither resumes a remote agent nor enforces a remote execution lock, and a successful bind does not prove the remote session is alive.

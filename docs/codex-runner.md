# Offline Codex runner

`CodexRunner` is an opt-in Java adapter. The worker starts its Claude sessions through `AgentRunner` as before.
`PhaseRequest` carries Claude tool lists, and `PhaseRunner` sends `SessionReport` to the Claude usage and credential checks.
The Codex adapter uses `CodexRunReport` for the facts that Codex supplies. It uses the shared process group launcher.

## CLI contract

The cloud CLI reports `0.172.0-alpha.2`. Its help and the source of both the alpha and stable `0.172.0` releases define this contract.
The requested documentation URLs returned HTTP 403 through the cloud proxy.
The tests use a fake executable and do not start Codex.

A fresh run uses this command with the prompt on standard input.

```text
codex exec --cd <workspace> --sandbox workspace-write --config 'approval_policy="never"' --config 'approvals_reviewer="user"' --ignore-user-config --ignore-rules --json -
```

A resume uses the same options in the same position. It replaces the final `-` with `resume <thread-uuid> -`.
The sandbox and directory options go before `resume`.
The approval options keep the approval policy set to `never` and prevent selection of automatic review by default.
The caller can supply a model and a reasoning effort in trusted settings.

The adapter reads the UUID in `thread.started` and the usage fields in `turn.completed`.
It preserves missing usage and missing counts as unknown. It preserves zero counts that the CLI supplies.
The pinned CLI can supply zero counts when it has no usage update.
The adapter reads `turn.failed` as a failed turn. An `error` event can precede a retry.
The adapter ignores other JSON objects that have a valid event type.

Sources
[CLI arguments](https://github.com/openai/codex/blob/rust-v0.172.0/codex-rs/exec/src/cli.rs),
[execution and resume](https://github.com/openai/codex/blob/rust-v0.172.0/codex-rs/exec/src/lib.rs),
[event schema](https://github.com/openai/codex/blob/rust-v0.172.0/codex-rs/exec/src/exec_events.rs),
[event output](https://github.com/openai/codex/blob/rust-v0.172.0/codex-rs/exec/src/event_processor_with_jsonl_output.rs).

## Session mapping

Supply an absolute executable path, a dedicated Codex home, and a private mapping directory.
Keep the Codex home and the mapping directory outside the worktree, in folders that the worker controls.
Use the same mapping directory and Codex home after a worker restart.

Each fresh session needs a new logical UUID. Give each independent review a different logical UUID.
When `thread.started` supplies its UUID, the adapter writes a file for the logical UUID.
The file binds the provider UUID to the canonical worktree path, the directory file key, and the canonical Codex home path.
The directory has mode `0700`. The file has mode `0600`.
A hard link publishes the complete file atomically and fails when the name exists.
Use a local POSIX file system that supports hard links and directory file keys.

Resume checks the mapping before launch. A new directory at the same path makes the mapping stale.
A change to the workspace path causes a workspace mismatch. A change to the Codex home path makes the mapping stale.
If Codex reports the pinned missing-thread diagnostic for the requested UUID, the adapter reports a stale mapping.
The adapter preserves the file on failure. The caller must choose a new logical UUID to start a new session.
The adapter uses the CLI to access the thread and does not read Codex session files.

## Run results and security

Success requires a matching thread UUID, a `turn.completed` event, and exit code zero.
The report distinguishes failed turns, abnormal exits, incomplete streams, malformed output, and mapping errors.
Cancellation and timeout stop the process group with TERM and then KILL if necessary.
The cleanup grace period can extend the time before the call returns. A descendant that leaves the group can outlive the call.

The adapter passes the prompt on standard input and starts the executable directly with an argument list.
The Codex process gets `PATH`, selected locale variables, and the dedicated home paths.
The adapter drains both output streams and discards their diagnostic text.
It checks the first 16 KiB of standard error for the missing-thread diagnostic.
It treats any JSONL line over 4 MiB as malformed and continues to drain the stream.
It does not log prompts, raw events, or credentials. Codex manages the credentials and its own session storage in the dedicated home.
Use a trusted executable and PATH. The Codex sandbox controls tool execution. It does not isolate the Codex process from its OS account.
Check the effective policy on the target host if it has managed Codex settings.

The adapter reports usage counts, with no estimate of cost, rate limits, or credential source.
It does not retain the assistant message or tool output. It stops duplicate runs of a logical UUID within one runner instance.
Use one runner per worker. The atomic store protects mapping files when more than one worker opens it.

## Mac validation and Sprint 2

Run `codex --version`, `codex exec --help`, and `codex exec resume --help` on the target Mac.
Run the offline tests on that Mac to check the macOS process group launcher and the mapping file system.
Under supervision, use a disposable Git worktree and a dedicated, approved Codex login.
Check a fresh turn and an explicit resume after a worker restart. Confirm the thread UUID and usage.
Check the sandbox, the approval policy, and the working directory on both calls.
Check a missing provider thread and confirm that the adapter does not start a fresh session.
Cancel a turn that starts a child process. Confirm that the child stops. Repeat with a short timeout.

In Sprint 2, add a provider choice at the worker entry point. Adapt the phase and report contracts for Codex.
Add assistant message handling for the review and risk checks. Keep billing and quota logic specific to each provider.
Define Codex tool permissions directly and keep each review in a new session.

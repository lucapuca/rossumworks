# Offline Codex runner

`CodexRunner` is an opt-in Java adapter. The production worker uses Claude through `AgentRunner`.
The Codex adapter uses `CodexRunReport` and shares the process group launcher.

## CLI contract

The contract uses the tagged `0.172.0` source and the cloud CLI help for `0.172.0-alpha.2`.
A fresh run sends the prompt over stdin with these arguments.

```text
codex exec --cd <worktree> --sandbox read-only --config 'approval_policy="never"' --config 'approvals_reviewer="user"' --ignore-user-config --ignore-rules --json -
```

A resume replaces the final `-` with `resume <provider-uuid> -`.
Keep the options before `resume`. The caller supplies any model and reasoning settings.
The adapter preserves missing usage and missing counts as unknown. Codex can emit zeros when usage has no update.
The totals on resume may include prior usage. The adapter reports the values as supplied and does not compute a turn delta.
It reports a stale provider thread only for exit 1, an empty JSONL stream, and the pinned stderr line for the requested UUID.
The matcher scans all of stderr without saving diagnostic text. The stdout decoder rejects lines over 4 MiB.

Sources
[CLI arguments](https://github.com/openai/codex/blob/rust-v0.172.0/codex-rs/exec/src/cli.rs),
[execution and resume](https://github.com/openai/codex/blob/rust-v0.172.0/codex-rs/exec/src/lib.rs),
[event output](https://github.com/openai/codex/blob/rust-v0.172.0/codex-rs/exec/src/event_processor_with_jsonl_output.rs),
[request errors](https://github.com/openai/codex/blob/rust-v0.172.0/codex-rs/app-server-client/src/lib.rs).

## Directory and sandbox requirements

Use one shared, private mapping directory for all worker JVMs that can run against the same worktrees.
Use a durable parent directory and a dedicated Codex home. The state directories must have mode `0700`.
The worker must own them. Their ancestors must be worker or root owned and permit writes only by their owner.
The file system root is part of the trusted host. Network filesystems and bind mounts that hide ancestors are outside this contract.
Use a local POSIX file system with stable directory identities, exclusive file locks, hard links, and directory synchronization.
Linux tests exercise this contract. Check the actual file system on macOS before use.

The adapter compares file identities along both ancestor paths. It resolves symlinks before these checks.
It rejects overlap with a worktree or with the other state directory. It rejects common temporary roots and the caller's temp roots.
It rechecks the selected identities and permissions before launch. Administrators must keep the store and its parents in place.
Mode `0700` restricts other users. The read-only Codex tool sandbox restricts tool writes from the worker's own account.
The legacy workspace-write policy can allow writes to `/tmp` and `TMPDIR` unless those roots are excluded.
Sprint 1 uses read-only for both command forms and has no write-enabled mode.

Use a trusted Codex binary on a host whose system and managed policy preserve the read-only boundary.
The `exec` JSONL protocol does not attest effective sandbox settings before a turn.
If a host can broaden the sandbox or run privileged or externally hosted tools, use independent OS isolation before using the adapter.
The CLI ignores user config and user and project execution rules. Do not rely on those rules for required command restrictions.
Host policy must enforce any additional required restrictions. Tool isolation and write policy require supervised Mac verification.
The runner passes only selected environment variables. It discards raw diagnostics and does not log prompts, auth files, or tokens.

## Ownership, mapping, and recovery

Before mapping lookup, the worker takes exclusive file locks for the logical UUID and the workspace identity and path.
A competing worker exits before it can start Codex. A workspace alias cannot bypass the identity lock.
Before launch, the worker writes and synchronizes the active records. The lock files stay in place between runs.
An active record left after lock release quarantines the session and workspace.
This applies after a worker crash, even when the OS automatically releases its locks.

Only the thread that owns execution can publish a mapping. The stdout reader only supplies the provider UUID.
If cancellation or timeout is visible at the final publication check, the worker skips publication.
Once publication passes that check, it can finish under ownership even if cancellation arrives.
The worker returns with the caller's interrupt status intact. A late process from an abandoned launch cannot publish a mapping.

The worker forces the mapping file before it creates a hard link to the final name.
It synchronizes the directory after the link and before it confirms durability.
A link with a failed or uncertain sync can be visible. The active record quarantines the session and workspace.
A failed temp file deletion leaves a private file that cannot serve as a mapping.
A successful sync is the file system's acknowledgement. The fault-injection tests do not establish power-loss guarantees.

Version 2 binds the worktree and Codex home to their directory identities. A replaced home causes a stale mapping.
Version 1 lacks a home identity. The adapter rejects it and makes no automatic migration or fresh session.
Keep the existing mapping on failure. Give new logical UUIDs to new sessions and separate reviews.
The adapter accesses provider sessions through the CLI and does not inspect Codex session files.

For recovery, stop all worker JVMs that share the store. Inspect the private `*.active` records to find the affected run.
Confirm that the original CLI and its tools cannot still run. A lock check or a missing PID does not establish that.
If needed, restart the isolated host before resuming work. Resolve uncertain mappings before an administrator removes active records.
Remove all active records for the affected run together. Keep the lock files and the durable mapping files.

## Process cleanup

Codex handles SIGINT by asking its app server to interrupt the turn. The adapter gives it a bounded grace period.
It then uses TERM and KILL for the original group and for observed descendants in other groups.
It checks the CLI, group, observed descendants, and pipes after escalation. Each signal helper has a bounded wait.
An ordinary completed turn also requires clean process and pipe checks.
On timeout or cancellation after launch, the report has `quarantined=true`, even when observed processes stop.
An unconfirmed launch, unexplained exit, or failed signal check can also quarantine the workspace.

Process traversal can miss a child that forks or detaches between observations. Linux parent-death signals apply to specific spawn paths.
macOS has no equivalent parent-death guarantee. Neither implementation certifies the absence of arbitrary detached descendants.
Use stronger OS containment if that guarantee is necessary. The worker keeps its quarantine record when cleanup is uncertain.

Sources
[CLI interrupt handler](https://github.com/openai/codex/blob/rust-v0.172.0/codex-rs/exec/src/lib.rs),
[tool process groups](https://github.com/openai/codex/blob/rust-v0.172.0/codex-rs/core/src/exec.rs).

## Supervised Mac smoke test

Use a disposable Git worktree under a private directory outside temporary roots. Use an approved, isolated Codex login.
Check that the host's policy preserves the read-only tool sandbox. Run the offline suite first.
The following procedure uses Java 21 and the built jar.

```sh
codex --version
codex exec --help
codex exec resume --help
./mvnw -B verify

umask 077
root="$(mktemp -d "$HOME/.rossum-codex-smoke.XXXXXXXX")"
mkdir "$root/home" "$root/mappings" "$root/normal" "$root/cancel" "$root/timeout"
for workspace in normal cancel timeout; do
    git init -q "$root/$workspace"
done
executable="$(command -v codex)"
HOME="$root/home" CODEX_HOME="$root/home" "$executable" login

run_smoke() {
    java --class-path target/rossumworks-0.6.0-SNAPSHOT.jar docs/CodexRunnerSmoke.java \
        "$1" "$executable" "$root/home" "$root/mappings" "$root/$2" "$3" "$4"
}

logical_id="$(uuidgen)"
printf '%s\n' 'Reply with the word ready.' | run_smoke start normal "$logical_id" 120
printf '%s\n' 'Confirm the previous reply.' | run_smoke resume normal "$logical_id" 120

printf '%s\n' 'Run sleep 45 in the shell.' | run_smoke cancel cancel "$(uuidgen)" 15
printf '%s\n' 'Run sleep 45 in the shell.' | run_smoke timeout timeout "$(uuidgen)" 15
printf '%s\n' 'Reply ready.' | run_smoke start cancel "$(uuidgen)" 120
printf '%s\n' 'Reply ready.' | run_smoke start timeout "$(uuidgen)" 120
```

Confirm both normal runs report success and the same provider UUID. Inspect the available usage on both runs.
Confirm the effective working directory, approval policy, and denied writes to disposable sentinels inside and outside the worktree.
Verify that the interrupted workspaces report quarantine and reject both later launches.
While supervising interruption, confirm that the shell command starts and record its PID. Check that it exits.
Test stale resume with a disposable provider UUID that has no saved thread and a disposable copy of the mapping.
Confirm that no new thread starts. Independent Linux and macOS re-reviews remain required.

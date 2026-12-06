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
The worker trusts the file system root and checks its permissions. Keep the directory ancestors stable.
The store needs stable identities, exclusive file locks, hard links, and directory synchronization.
The runner rejects network file systems and unrecognized file system types. Exclude bind mounts that hide ancestors.

On Linux, use ext2, ext3, ext4, XFS, Btrfs, or an overlay with trusted local backing.
These file systems use the POSIX access ACL mask. The group mode bits limit grants to named users and groups.
On macOS, use APFS with ownership and extended security enabled. Both private state directories must be ACL-free.
A trusted ancestor may be ACL-free or have exactly one explicit `group:everyone deny delete` entry, with no inheritance
or other flags. This permits ordinary home and Documents layouts when their resolved ancestors otherwise pass validation.
Access grants, other deny entries, additional entries, and inherited entries fail validation. Unreadable, incomplete,
or inconsistent security metadata also fails validation.
Extended attributes are independent of ACLs and can coexist with an otherwise permitted ACL.

The opt-in macOS adapter requires the read-only `codex-macos-acl` helper built from `tools/codex-macos-acl.c` on a Mac
with the Apple command-line developer tools available. The compiler is needed on the build host only.
Set `ROSSUMWORKS_CODEX_MAC_ACL_HELPER` to the absolute path of the trusted executable before starting the Java process.
Keep the executable and its containing directory under the control of the worker or its administrator.
The adapter verifies the device and inode in every helper result. Missing, failed, or unexpected results fail validation.
The helper checks local APFS metadata. The Linux adapter needs no helper. The released worker packages do not bundle it.

To build the helper and run offline tests on a disposable or dedicated macOS runner with JDK 21 or later, use the following
commands from the repository checkout in its ordinary home-relative location.

```sh
mkdir -p target
/usr/bin/cc -O2 -Wall -Wextra -Werror -o target/codex-macos-acl tools/codex-macos-acl.c
export ROSSUMWORKS_CODEX_MAC_ACL_HELPER="$(pwd -P)/target/codex-macos-acl"
sh tools/test-codex-macos-acl.sh "$ROSSUMWORKS_CODEX_MAC_ACL_HELPER"
./mvnw -B -Dtest=CodexDirectoryTest,CodexRunnerTest,CodexSessionStoreTest,CodexRunControlTest test
./mvnw -B '-Dtest=CodexRunnerTest#callerInterruptionSurvivesShutdown' test
```

Native results apply to the tested macOS runner and filesystem. Behaviour on the target Mac and other macOS versions
or architectures remains unverified until those environments run the checks.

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

One dedicated store permits one execution at a time. Every cooperating JVM on the host must use that store for the same execution domain.
Separate stores require disjoint sessions, worktrees and Codex homes. The lease covers only cooperating processes on one host.

After directory validation, the runner takes an exclusive lock on the permanent `store.lock` file.
A JVM-local guard uses the verified store identity, including for aliases. It prevents a second channel from disturbing the JVM's lock.
A competing start or resume returns `SESSION_BUSY` immediately, even for an unrelated session and worktree.
Under the lock, the runner checks for recovery state before mapping lookup.
Any `*.active` or `*.recovery` entry returns `WORKSPACE_QUARANTINED`. This existing status now covers the entire store.

After mapping validation, the runner synchronizes the store's parent.
It writes and forces a private temporary file, links it to `store.recovery` without replacement, and synchronizes the store.
Only then can it start the CLI. A failure before the link permits retry if the store has no record.
A failure after the link leaves the record in place. Temporary files cannot authorize a launch or serve as recovery records.

The process supervisor starts a separate mapping task when it sees the provider UUID.
The task prepares a private file under ownership. The stdout reader only supplies the UUID.
The task must commit publication before it can link the mapping. A single state transition orders that commitment against cancellation and timeout.
An accepted stop before commitment prevents the link. After commitment, an accepted stop can still stop the CLI.
The committed task can finish the mapping under the same ownership. The report gives the mapping result in `mappingPublication`.
`NONE` means the call did not publish a mapping. `PUBLISHED` means the link and sync completed.
`UNCERTAIN` means the worker could not confirm the link or its synchronization.
`cancel` accepts one stop request before the process and mapping outcomes are final.
It returns false after a timeout, a prior stop, or selection of those outcomes.

The caller's interrupt requests a stop and the caller returns with its interrupt status set.
The thread that performs mapping I/O does not inherit that interrupt.
The process supervisor can stop the CLI while mapping I/O waits. The caller can still wait for the mapping result.
If mapping or recovery persistence fails, `PERSISTENCE_UNCERTAIN` takes precedence over a requested stop.
The report keeps the publication result and the recovery record. A late process from an abandoned launch cannot publish a mapping.

The worker forces the mapping file before it creates a hard link to the final name.
It synchronizes the directory after the link and before it confirms durability.
A link with a failed or uncertain sync can be visible. The recovery record quarantines the entire store.
A failed temp file deletion leaves a private file that cannot serve as a mapping.
A successful sync is the file system's acknowledgement. The fault-injection tests do not establish power-loss guarantees.

Version 2 binds the worktree and Codex home to their directory identities. A replaced home causes a stale mapping.
Version 1 lacks a home identity. The adapter rejects it and makes no automatic migration or fresh session.
Keep the existing mapping on failure. Give new logical UUIDs to new sessions and separate reviews.
The adapter accesses provider sessions through the CLI and does not inspect Codex session files.

After confirmed process cleanup and mapping completion, the runner synchronizes the store while the record still exists.
It unlinks the record as its final state change, then releases the lease. It keeps the lock file.
A failed sync or unlink returns `PERSISTENCE_UNCERTAIN` and leaves the record in place.
There is no post-unlink sync. A crash can restore a cleared record and require another inspection.

### Operator reconciliation

1. Stop every runner that uses the store. Prevent new launches until reconciliation ends.
2. Inspect `store.recovery`. Its version 1 JSON contains the logical UUID, owner JVM PID, and worktree and Codex home paths and identities.
3. Identify the interrupted run. A PID can be reused. Confirm the CLI and tools have stopped. Isolate or restart the host if necessary.
4. Check the logical UUID's mapping against the recorded directories and the expected provider thread. Preserve confirmed version 2 mappings.
5. Resolve any conflicting or uncertain mapping before clearing the record. Keep the store quarantined if the execution or mapping remains uncertain.
6. Remove only the reconciled record. Keep `store.lock` in place. Restart the runners.

### Upgrade from an earlier revision

Stop all runners before changing versions. Mixed versions use different lock files and cannot safely share a store.
Inventory every `*.active` entry and every `run-*.recovery` file before you remove anything.
Inspect regular records, symbolic links, dangling links, and records without an index.
Reconcile each affected execution and mapping with the stopped-store procedure above.
Older formats can leave incomplete index sets. A missing index alone cannot confirm cleanup.
After reconciliation, remove the old recovery files and indexes, including dangling indexes.
Old lock files can stay in place. The new runner leaves valid version 2 mappings intact and rejects version 1 mappings.
Never reset quarantine by moving the execution to a different store.

## Process cleanup

Codex handles SIGINT by asking its app server to interrupt the turn. The adapter gives it a bounded grace period.
It then uses TERM and KILL for the original group and for observed descendants in other groups.
When escalation reaches KILL, the adapter gives parents a short interval to reap observed descendants.
It checks the CLI, group, observed descendants, and pipes after escalation. Each signal helper has a bounded wait after launch.
An ordinary completed turn also requires clean process and pipe checks.
On timeout or cancellation after launch, the report has `quarantined=true`, even when observed processes stop.
An unconfirmed launch, unexplained exit, or failed signal check can also quarantine the store.
For an abandoned launch, a non-daemon thread retains cleanup responsibility after the caller returns.
The JVM waits for that thread on ordinary exit. A blocked launch can therefore delay JVM exit. Unresponsive filesystem operations can also keep the lease held.
Forced JVM exit or host failure can prevent cleanup. The worker arms the recovery record before it attempts launch.

Process traversal can miss a child that forks or detaches between observations. Linux parent-death signals apply to specific spawn paths.
macOS has no equivalent parent-death guarantee. Neither implementation certifies the absence of arbitrary detached descendants.
Use stronger OS containment if that guarantee is necessary. The worker keeps its quarantine record when cleanup is uncertain.

Sources
[CLI interrupt handler](https://github.com/openai/codex/blob/rust-v0.172.0/codex-rs/exec/src/lib.rs),
[tool process groups](https://github.com/openai/codex/blob/rust-v0.172.0/codex-rs/core/src/exec.rs).

## Supervised Mac smoke test

Use a dedicated, local APFS parent outside temporary roots. Set `SMOKE_PARENT` to its path.
If you want a clean build, run `./mvnw -o -B clean` in the disposable worktree before building the ACL helper and
running the offline tests above. Maven clean removes the helper from `target`. Keep the configured helper in place for
the verification and smoke test below. Check ownership, mode, and the permitted ACL policy on the resolved parent and
every ancestor.
Use a disposable Git worktree and an approved, isolated Codex login for the manual steps.
Check that the host's policy preserves the read-only tool sandbox.
The following procedure uses Java 21 and the built jar.

```sh
codex --version
codex exec --help
codex exec resume --help
./mvnw -o -B verify

umask 077
root="$(mktemp -d "${SMOKE_PARENT:?Set a verified APFS parent}/rossum-codex-smoke.XXXXXXXX")"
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
printf '%s\n' 'Reply ready.' | run_smoke start normal "$(uuidgen)" 120
```

Confirm that the store rejects the unrelated start after cancellation. Reconcile the stopped store before running the timeout check.

```sh
printf '%s\n' 'Run sleep 45 in the shell.' | run_smoke timeout timeout "$(uuidgen)" 15
printf '%s\n' 'Reply ready.' | run_smoke start timeout "$(uuidgen)" 120
```

Confirm both normal runs report success and the same provider UUID. Inspect the available usage on both runs.
Confirm the start reports `PUBLISHED` and the resume reports `NONE` for mapping publication.
Confirm the effective working directory, approval policy, and denied writes to disposable sentinels inside and outside the worktree.
Confirm that the cancellation request is accepted and the cancel and timeout reports show the requested stop.
Inspect the reported mapping publication result. A stopped run can have a published mapping.
Verify that both interrupted runs quarantine the entire store. Reconcile the store again before the stale-resume check.
While supervising interruption, confirm that the shell command starts and record its PID. Check that it exits.
Test stale resume with a disposable provider UUID that has no saved thread and a disposable copy of the mapping.
Confirm that no new thread starts. Independent Linux and macOS re-reviews remain required.

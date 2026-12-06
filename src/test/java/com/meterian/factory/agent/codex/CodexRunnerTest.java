package com.meterian.factory.agent.codex;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.meterian.factory.agent.codex.CodexRunReport.MappingPublication;
import com.meterian.factory.agent.codex.CodexRunReport.Status;
import com.meterian.factory.agent.codex.CodexRunner.ReasoningEffort;
import com.meterian.factory.agent.codex.CodexRunner.Settings;
import com.meterian.factory.agent.codex.CodexSessionStore.Stage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class CodexRunnerTest {

    private static final Duration LIMIT = Duration.ofSeconds(10);
    private static final UUID THREAD = UUID.fromString("91fffa30-726a-45ff-bbd9-f3fb7767a333");
    private static final UUID OTHER_THREAD = UUID.fromString("be5df826-a258-4f47-9447-746f1dc86d9c");
    private static final String COMPLETED = "{\"type\":\"turn.completed\"}\n";
    private static final String SUCCESS = """
            {"type":"thread.started","thread_id":"%s"}
            {"type":"turn.started"}
            {"type":"item.completed","item":{"id":"item_0","type":"agent_message","text":"Done"}}
            {"type":"turn.completed","usage":{"input_tokens":101,"cached_input_tokens":20,\
            "cache_write_input_tokens":12,"output_tokens":33,"reasoning_output_tokens":7}}
            """.formatted(THREAD);

    @TempDir(factory = CodexTestDirectory.class)
    Path temporary;

    private Path workspace;
    private Path mappings;
    private Path home;
    private Settings settings;
    private CodexRunner runner;

    @BeforeEach
    void prepareRunner() throws Exception {
        workspace = Files.createDirectory(temporary.resolve("work tree")).toRealPath();
        home = privateDirectory(temporary.resolve("codex home"));
        mappings = temporary.resolve("mappings");
        Path executable = temporary.resolve("fake codex");
        try (InputStream script = getClass().getResourceAsStream("/codex/fake-codex.sh")) {
            Files.copy(script, executable);
        }
        Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString("rwx------"));
        settings = new Settings(executable, home, Optional.of("example-model"), Optional.of(ReasoningEffort.HIGH));
        runner = newRunner();
    }

    @Test
    void runsInTheWorkspaceAndKeepsUnrelatedCredentialsOutOfTheChild() throws Exception {
        String prompt = "First line: 'single' \"double\"\n$(touch injected); & | \u00e9\nLast line";
        fixture("events.jsonl", SUCCESS);

        CodexRunReport report = runner.start(UUID.randomUUID(), workspace, prompt, LIMIT);

        assertThat(report.status()).isEqualTo(Status.SUCCESS);
        assertThat(report.threadId()).contains(THREAD);
        assertThat(report.exitCode()).isEqualTo(OptionalInt.of(0));
        assertThat(report.usage()).contains(new CodexRunReport.Usage(OptionalLong.of(101), OptionalLong.of(20),
                OptionalLong.of(12), OptionalLong.of(33), OptionalLong.of(7)));
        assertThat(Files.readAllLines(workspace.resolve("arguments"))).containsExactly(
                "exec", "--cd", workspace.toString(), "--sandbox", "read-only", "--config",
                "approval_policy=\"never\"", "--config", "approvals_reviewer=\"user\"",
                "--ignore-user-config", "--ignore-rules", "--json",
                "--model=example-model", "--config", "model_reasoning_effort=\"high\"", "-");
        assertThat(Files.readString(workspace.resolve("prompt"))).isEqualTo(prompt);
        assertThat(workspace.resolve("injected")).doesNotExist();
        assertThat(Files.readString(workspace.resolve("working-directory")).strip()).isEqualTo(workspace.toString());
        assertThat(Files.readAllLines(workspace.resolve("environment")))
                .contains("HOME=" + home, "CODEX_HOME=" + home, "PATH=/usr/bin:/bin", "LC_ALL=C")
                .noneMatch(variable -> variable.contains("secret") || variable.contains("/other/"));
    }

    @Test
    void resumesTheMappedThreadAfterReload() throws Exception {
        UUID logicalId = UUID.randomUUID();
        fixture("events.jsonl", SUCCESS);
        assertThat(start(logicalId).status()).isEqualTo(Status.SUCCESS);

        CodexRunReport report = newRunner().resume(logicalId, workspace, "continue", LIMIT);

        assertThat(report.status()).isEqualTo(Status.SUCCESS);
        assertThat(report.threadId()).contains(THREAD);
        assertThat(Files.readAllLines(workspace.resolve("arguments")))
                .endsWith("resume", THREAD.toString(), "-").doesNotContain("--last");
        assertThat(Files.readString(workspace.resolve("prompt"))).isEqualTo("continue");
    }

    @Test
    void rejectsMissingInvalidAndCrossWorkspaceMappingsBeforeLaunching() throws Exception {
        UUID missing = UUID.randomUUID();
        UUID invalid = UUID.randomUUID();
        Files.writeString(mappings.resolve(invalid + ".json"), "{\"threadId\":\"--last\"}");
        assertThat(resume(missing).status()).isEqualTo(Status.MISSING_MAPPING);
        assertThat(resume(invalid).status()).isEqualTo(Status.INVALID_MAPPING);
        assertThat(workspace.resolve("arguments")).doesNotExist();

        fixture("events.jsonl", SUCCESS);
        assertThat(start(missing).status()).isEqualTo(Status.SUCCESS);
        Path otherWorkspace = Files.createDirectory(temporary.resolve("other worktree"));
        assertThat(runner.resume(missing, otherWorkspace, "continue", LIMIT).status())
                .isEqualTo(Status.WORKSPACE_MISMATCH);
        assertThat(otherWorkspace.resolve("arguments")).doesNotExist();
    }

    @Test
    void rejectsAWorkspaceRecreatedAtTheSamePath() throws Exception {
        UUID logicalId = UUID.randomUUID();
        fixture("events.jsonl", SUCCESS);
        assertThat(start(logicalId).status()).isEqualTo(Status.SUCCESS);
        Files.move(workspace, workspace.resolveSibling("previous worktree"));
        Files.createDirectory(workspace);

        assertThat(resume(logicalId).status()).isEqualTo(Status.STALE_MAPPING);
        assertThat(workspace.resolve("arguments")).doesNotExist();
    }

    @Test
    void reportsAStaleProviderThreadWithoutStartingFresh() throws Exception {
        UUID logicalId = UUID.randomUUID();
        fixture("events.jsonl", SUCCESS);
        assertThat(start(logicalId).status()).isEqualTo(Status.SUCCESS);
        Path mapping = mappings.resolve(logicalId + ".json");
        String saved = Files.readString(mapping);
        fixture("stale-thread", THREAD.toString());

        CodexRunReport report = resume(logicalId);

        assertThat(report.status()).isEqualTo(Status.STALE_MAPPING);
        assertThat(report.exitCode()).isEqualTo(OptionalInt.of(1));
        assertThat(Files.readAllLines(workspace.resolve("arguments"))).endsWith("resume", THREAD.toString(), "-");
        assertThat(Files.readString(mapping)).isEqualTo(saved);
        assertThat(start(logicalId).status()).isEqualTo(Status.MAPPING_CONFLICT);
    }

    @Test
    void rejectsAResumeThatReportsADifferentThread() throws Exception {
        UUID logicalId = UUID.randomUUID();
        fixture("events.jsonl", SUCCESS);
        assertThat(start(logicalId).status()).isEqualTo(Status.SUCCESS);
        fixture("events.jsonl", threadEvent(OTHER_THREAD) + COMPLETED);

        assertThat(resume(logicalId).status()).isEqualTo(Status.MALFORMED_OUTPUT);
        assertThat(Files.readString(mappings.resolve(logicalId + ".json"))).contains(THREAD.toString());
    }

    @Test
    void reportsAnOrdinaryResumeFailureAsAProcessExit() throws Exception {
        UUID logicalId = UUID.randomUUID();
        fixture("events.jsonl", SUCCESS);
        assertThat(start(logicalId).status()).isEqualTo(Status.SUCCESS);
        fixture("events.jsonl", "");
        fixture("exit-code", "2");

        assertThat(resume(logicalId).status()).isEqualTo(Status.PROCESS_EXIT);
    }

    @Test
    void givesIndependentReviewsSeparateThreads() throws Exception {
        UUID firstReview = UUID.randomUUID();
        UUID secondReview = UUID.randomUUID();
        fixture("events.jsonl", threadEvent(THREAD) + COMPLETED);
        assertThat(start(firstReview).threadId()).contains(THREAD);
        fixture("events.jsonl", threadEvent(OTHER_THREAD) + COMPLETED);
        assertThat(start(secondReview).threadId()).contains(OTHER_THREAD);

        assertThat(Files.readString(mappings.resolve(firstReview + ".json"))).contains(THREAD.toString());
        assertThat(Files.readString(mappings.resolve(secondReview + ".json"))).contains(OTHER_THREAD.toString());
    }

    @Test
    void ignoresAnUnknownEventAndKeepsMissingUsageUnknown() throws Exception {
        fixture("events.jsonl", threadEvent(THREAD) + """
                {"type":"item.future","details":{"value":42}}
                {"type":"turn.completed"}
                """);

        CodexRunReport report = start(UUID.randomUUID());
        assertThat(report.status()).isEqualTo(Status.SUCCESS);
        assertThat(report.usage()).isEmpty();
    }

    @Test
    void keepsMissingCountersUnknownAndPreservesReportedZero() throws Exception {
        fixture("events.jsonl", threadEvent(THREAD) + """
                {"type":"turn.completed","usage":{"input_tokens":0}}
                """);

        CodexRunReport report = start(UUID.randomUUID());
        assertThat(report.status()).isEqualTo(Status.SUCCESS);
        assertThat(report.usage()).contains(new CodexRunReport.Usage(OptionalLong.of(0), OptionalLong.empty(),
                OptionalLong.empty(), OptionalLong.empty(), OptionalLong.empty()));
    }

    @Test
    void reportsAFailedTurnEvenWhenTheCliExitsWithAnError() throws Exception {
        UUID logicalId = UUID.randomUUID();
        fixture("events.jsonl", threadEvent(THREAD) + """
                {"type":"error","message":"Do not expose this text"}
                {"type":"turn.failed","error":{"message":"Do not expose this text"}}
                """);
        fixture("exit-code", "1");

        CodexRunReport report = start(logicalId);

        assertThat(report.status()).isEqualTo(Status.TURN_FAILED);
        assertThat(report.toString()).doesNotContain("Do not expose this text");
        assertThat(mappings.resolve(logicalId + ".json")).isRegularFile();
    }

    @Test
    void permitsAReportedErrorThatCodexRecoversFrom() throws Exception {
        fixture("events.jsonl", threadEvent(THREAD) + """
                {"type":"error","message":"retrying"}
                """ + COMPLETED);

        assertThat(start(UUID.randomUUID()).status()).isEqualTo(Status.SUCCESS);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"type\":\"turn.started\"}", "{\"type\":\"future.event\"}", ""})
    void zeroExitWithoutACompletedTurnIsIncomplete(String finalEvent) throws Exception {
        fixture("events.jsonl", threadEvent(THREAD) + finalEvent);

        assertThat(start(UUID.randomUUID()).status()).isEqualTo(Status.INCOMPLETE_OUTPUT);
    }

    @Test
    void aCompletedTurnWithoutAThreadIdIsIncomplete() throws Exception {
        fixture("events.jsonl", COMPLETED);

        assertThat(start(UUID.randomUUID()).status()).isEqualTo(Status.INCOMPLETE_OUTPUT);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"type\":\"turn.completed\"",
            "{\"type\":\"thread.started\",\"thread_id\":\"--last\"}",
            "{\"type\":\"turn.completed\",\"usage\":{\"input_tokens\":-1}}",
            "{\"type\":\"turn.completed\",\"usage\":{\"input_tokens\":\"10\"}}",
            "{\"type\":\"turn.failed\",\"error\":{}}",
            "{\"type\":\"turn.completed\"} {\"type\":\"turn.completed\"}"
    })
    void reportsMalformedOutput(String event) throws Exception {
        fixture("events.jsonl", event + "\n");

        assertThat(start(UUID.randomUUID()).status()).isEqualTo(Status.MALFORMED_OUTPUT);
    }

    @Test
    void reportsANonzeroExitAfterACompletedTurn() throws Exception {
        fixture("events.jsonl", SUCCESS);
        fixture("exit-code", "3");

        CodexRunReport report = start(UUID.randomUUID());

        assertThat(report.status()).isEqualTo(Status.PROCESS_EXIT);
        assertThat(report.exitCode()).isEqualTo(OptionalInt.of(3));
    }

    @Test
    void cancelsTheProcessGroupAfterSavingTheThreadId() throws Exception {
        UUID logicalId = UUID.randomUUID();
        fixture("events.jsonl", threadEvent(THREAD));
        fixture("block", "");
        CompletableFuture<CodexRunReport> run = CompletableFuture.supplyAsync(() -> start(logicalId));
        await(() -> Files.isRegularFile(mappings.resolve(logicalId + ".json"))
                && Files.isRegularFile(workspace.resolve("child.pid")));

        assertThat(start(logicalId).status()).isEqualTo(Status.SESSION_BUSY);
        assertThat(runner.cancel(logicalId)).isTrue();
        CodexRunReport report = run.get(10, TimeUnit.SECONDS);
        assertThat(report.status()).isEqualTo(Status.CANCELLED);
        assertThat(report.quarantined()).isTrue();
        assertThat(start(UUID.randomUUID()).status()).isEqualTo(Status.WORKSPACE_QUARANTINED);
        assertChildStopped();
        assertThat(Files.readString(mappings.resolve(logicalId + ".json"))).contains(THREAD.toString());
        assertThat(runner.cancel(logicalId)).isFalse();
    }

    @Test
    void timesOutAndEndsTheProcessGroup() throws Exception {
        fixture("events.jsonl", threadEvent(THREAD));
        fixture("block", "");

        CodexRunReport report = runner.start(UUID.randomUUID(), workspace, "prompt", Duration.ofSeconds(2));

        assertThat(report.status()).isEqualTo(Status.TIMED_OUT);
        assertThat(report.quarantined()).isTrue();
        assertChildStopped();
    }

    @Test
    void endsAChildThatKeepsThePipesOpenAfterTheProcessExits() throws Exception {
        fixture("events.jsonl", SUCCESS);
        fixture("orphan", "");

        assertThat(start(UUID.randomUUID()).quarantined()).isTrue();
        assertChildStopped();
    }

    @Test
    void drainsLargeStdoutAndStderrWhileWritingALargePrompt() throws Exception {
        String event = "{\"type\":\"future.event\",\"payload\":\"" + "x".repeat(8192) + "\"}\n";
        fixture("events.jsonl", threadEvent(THREAD) + event.repeat(600) + COMPLETED);
        fixture("large-stderr", "");
        fixture("pipe-pressure", "");
        String prompt = "prompt\n".repeat(300_000);

        CodexRunReport report = runner.start(UUID.randomUUID(), workspace, prompt, LIMIT);

        assertThat(report.status()).isEqualTo(Status.SUCCESS);
        assertThat(Files.readString(workspace.resolve("prompt"))).isEqualTo(prompt);
    }

    @Test
    void boundsTheSizeOfOneJsonLineAndStillDrainsThePipe() throws Exception {
        fixture("events.jsonl", "{\"type\":\"future.event\",\"payload\":\"" + "x".repeat(5 * 1024 * 1024) + "\"}\n"
                + threadEvent(THREAD) + COMPLETED);

        CodexRunReport report = start(UUID.randomUUID());

        assertThat(report.status()).isEqualTo(Status.MALFORMED_OUTPUT);
        assertThat(report.threadId()).contains(THREAD);
    }


    @ParameterizedTest
    @ValueSource(strings = {"start", "resume"})
    void competingStartsAndResumesAcrossJvmsLoseBeforeLaunch(String mode) throws Exception {
        UUID id = UUID.randomUUID();
        Path current = Files.createDirectory(workspace.resolveSibling(mode));
        Files.writeString(current.resolve("events.jsonl"), SUCCESS);
        if (mode.equals("resume")) {
            assertThat(runner.start(id, current, "seed", LIMIT).status()).isEqualTo(Status.SUCCESS);
        }
        Files.writeString(current.resolve("block"), "");
        Path alias = Files.createSymbolicLink(temporary.resolve(mode + "-alias"), current);
        Process first = worker(mode, id, current, mappings);
        try {
            await(() -> Files.isRegularFile(current.resolve("child.pid")));
            String owner = Files.readString(current.resolve("cli.pid"));
            Path storeAlias = temporary.resolve("store-alias");
            Files.createSymbolicLink(storeAlias, mappings);
            assertThat(workerStatus(worker(mode, id, alias, storeAlias))).isEqualTo("SESSION_BUSY");
            assertThat(Files.readString(current.resolve("cli.pid"))).isEqualTo(owner);
        } finally {
            stopTestWorker(first, current);
        }
    }

    @Test
    void oneStoreExcludesCompetingJvmsWhileADisjointStoreCanRun() throws Exception {
        UUID logicalId = UUID.randomUUID();
        fixture("events.jsonl", SUCCESS);
        fixture("block", "");
        Process first = worker("start", logicalId, workspace, mappings);
        try {
            await(() -> Files.isRegularFile(workspace.resolve("child.pid")));
            assertOtherWorkersDoNotLaunch(logicalId, Status.SESSION_BUSY);
            Path separateWorkspace = Files.createDirectory(temporary.resolve("disjoint-worktree"));
            Files.writeString(separateWorkspace.resolve("events.jsonl"), SUCCESS);
            Settings separateSettings = new Settings(settings.executable(), privateDirectory(temporary.resolve("disjoint-home")),
                    Optional.empty(), Optional.empty());
            var separateRunner = new CodexRunner(separateSettings, temporary.resolve("disjoint-store"));
            assertThat(separateRunner.start(UUID.randomUUID(), separateWorkspace, "prompt", LIMIT).status())
                    .isEqualTo(Status.SUCCESS);
        } finally {
            stopTestWorker(first, workspace);
        }
    }

    @Test
    void anAbruptWorkerDeathQuarantinesTheEntireStore() throws Exception {
        UUID id = UUID.randomUUID();
        fixture("events.jsonl", threadEvent(THREAD));
        fixture("block", "");
        Process worker = worker("start", id, workspace, mappings);
        try {
            await(() -> Files.isRegularFile(workspace.resolve("child.pid")));
            worker.destroyForcibly();
            assertThat(worker.waitFor(5, TimeUnit.SECONDS)).isTrue();

            assertThat(workerStatus(worker("start", UUID.randomUUID(), workspace, mappings)))
                    .isEqualTo("WORKSPACE_QUARANTINED");
            assertOtherWorkersDoNotLaunch(id, Status.WORKSPACE_QUARANTINED);
            Path previous = workspace.resolveSibling("previous");
            Files.move(workspace, previous);
            Files.createDirectory(workspace);
            try {
                assertThat(start(UUID.randomUUID()).status()).isEqualTo(Status.WORKSPACE_QUARANTINED);
            } finally {
                Files.delete(workspace);
                Files.move(previous, workspace);
            }
        } finally {
            stopTestWorker(worker, workspace);
        }
    }

    @Test
    void cancellationBeforeTheLinkPreventsPublicationAndFencesRetries() throws Exception {
        CountDownLatch readyToLink = new CountDownLatch(1);
        CountDownLatch letPublisherContinue = new CountDownLatch(1);
        runner = new CodexRunner(settings, mappings, System.getenv(), stage -> {
            if (stage == CodexSessionStore.Stage.BEFORE_LINK) {
                readyToLink.countDown();
                awaitRelease(letPublisherContinue);
            }
        }, Path.of("/bin/kill"));
        UUID id = UUID.randomUUID();
        fixture("events.jsonl", SUCCESS);
        CompletableFuture<CodexRunReport> run = CompletableFuture.supplyAsync(() -> start(id));
        try {
            assertThat(readyToLink.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(runner.cancel(id)).isTrue();
            assertThat(workerStatus(worker("start", id, workspace, mappings))).isEqualTo("SESSION_BUSY");
        } finally {
            letPublisherContinue.countDown();
        }

        CodexRunReport report = run.get(10, TimeUnit.SECONDS);
        assertThat(report.status()).isEqualTo(Status.CANCELLED);
        assertThat(report.mappingPublication()).isEqualTo(MappingPublication.NONE);
        assertThat(mappings.resolve(id + ".json")).doesNotExist();
        assertThat(start(id).status()).isEqualTo(Status.WORKSPACE_QUARANTINED);
    }

    @Test
    void cancellationAfterCommitmentStopsTheCliAndPreservesPublicationAndOwnership() throws Exception {
        CountDownLatch committed = new CountDownLatch(1);
        CountDownLatch allowLink = new CountDownLatch(1);
        runner = new CodexRunner(settings, mappings, System.getenv(), stage -> {
            if (stage == Stage.LINK) {
                committed.countDown();
                awaitRelease(allowLink);
            }
        }, Path.of("/bin/kill"));
        UUID logicalId = UUID.randomUUID();
        fixture("events.jsonl", threadEvent(THREAD));
        fixture("block", "");
        CompletableFuture<CodexRunReport> run = CompletableFuture.supplyAsync(
                () -> runner.start(logicalId, workspace, "prompt", Duration.ofSeconds(30)));
        try {
            assertThat(committed.await(5, TimeUnit.SECONDS)).isTrue();
            await(() -> Files.isRegularFile(workspace.resolve("child.pid")));
            assertThat(runner.cancel(logicalId)).isTrue();
            assertThat(runner.cancel(logicalId)).isFalse();
            await(() -> Files.isRegularFile(workspace.resolve("child-stopped")));
            assertThat(run).isNotDone();
            assertThat(mappings.resolve(logicalId + ".json")).doesNotExist();
            Path alias = Files.createSymbolicLink(temporary.resolve("busy-store"), mappings);
            var localContender = new CodexRunner(settings, alias);
            assertThat(localContender.start(UUID.randomUUID(), workspace, "contender", LIMIT).status())
                    .isEqualTo(Status.SESSION_BUSY);
            assertOtherWorkersDoNotLaunch(logicalId, Status.SESSION_BUSY);
        } finally {
            allowLink.countDown();
        }
        CodexRunReport report = run.get(10, TimeUnit.SECONDS);
        assertThat(report.status()).isEqualTo(Status.CANCELLED);
        assertThat(report.mappingPublication()).isEqualTo(MappingPublication.PUBLISHED);
        assertThat(report.quarantined()).isTrue();
        assertThat(Files.readString(mappings.resolve(logicalId + ".json"))).contains(THREAD.toString());
        assertOtherWorkersDoNotLaunch(logicalId, Status.WORKSPACE_QUARANTINED);
    }

    @ParameterizedTest
    @EnumSource(value = Stage.class, names = {"BEFORE_LINK", "LINK"})
    void timeoutStopsTheCliWhileMappingIoWaits(Stage pause) throws Exception {
        CountDownLatch waiting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        runner = new CodexRunner(settings, mappings, System.getenv(), stage -> {
            if (stage == pause) {
                waiting.countDown();
                awaitRelease(release);
            }
        }, Path.of("/bin/kill"));
        UUID id = UUID.randomUUID();
        fixture("events.jsonl", threadEvent(THREAD));
        fixture("block", "");
        var run = CompletableFuture.supplyAsync(() -> runner.start(id, workspace, "prompt", Duration.ofSeconds(3)));
        try {
            assertThat(waiting.await(5, TimeUnit.SECONDS)).isTrue();
            await(() -> Files.isRegularFile(workspace.resolve("child-stopped")));
            assertThat(run).isNotDone();
            assertThat(mappings.resolve(id + ".json")).doesNotExist();
        } finally {
            release.countDown();
        }
        CodexRunReport report = run.get(10, TimeUnit.SECONDS);
        assertThat(report.status()).isEqualTo(Status.TIMED_OUT);
        boolean committed = pause == Stage.LINK;
        assertThat(report.mappingPublication()).isEqualTo(committed ? MappingPublication.PUBLISHED : MappingPublication.NONE);
        assertThat(Files.exists(mappings.resolve(id + ".json"))).isEqualTo(committed);
        assertThat(mappings.resolve("store.recovery")).isRegularFile();
    }

    @Test
    void establishesRecoveryBeforeLaunchAndClearsOnlyTheRecordAfterCompletion() throws Exception {
        UUID id = UUID.randomUUID();
        Path record = mappings.resolve("store.recovery");
        runner = new CodexRunner(settings, mappings, System.getenv(), stage -> { }, Path.of("/bin/kill"), builder -> {
            String contents = Files.readString(record);
            if (!contents.contains(id.toString()) || !contents.contains(workspace.toString())) {
                throw new IOException("Missing recovery identity.");
            }
            return builder.start();
        });
        fixture("events.jsonl", SUCCESS);
        assertThat(start(id).status()).isEqualTo(Status.SUCCESS);
        assertThat(record).doesNotExist();
        Path lock = mappings.resolve("store.lock");
        var originalLock = Files.readAttributes(lock, BasicFileAttributes.class).fileKey();
        assertThat(workerStatus(worker("resume", id, workspace, mappings))).isEqualTo("SUCCESS");
        assertThat(Files.readAttributes(lock, BasicFileAttributes.class).fileKey())
                .isEqualTo(originalLock);
        try (var files = Files.list(mappings)) {
            assertThat(files.map(path -> path.getFileName().toString())).containsExactlyInAnyOrder("store.lock", id + ".json");
        }
    }

    @Test
    void anUnconfirmedStartRetainsTheRecoveryRecord() throws Exception {
        runner = new CodexRunner(settings, mappings, System.getenv(), stage -> { }, Path.of("/bin/kill"), builder -> {
            throw new IOException("No confirmed process handle.");
        });
        CodexRunReport report = start(UUID.randomUUID());
        assertThat(report.status()).isEqualTo(Status.LAUNCH_FAILED);
        assertThat(report.quarantined()).isTrue();
        assertThat(newRunner().start(UUID.randomUUID(), workspace, "retry", LIMIT).status())
                .isEqualTo(Status.WORKSPACE_QUARANTINED);
    }

    @Test
    void cancellationDuringLaunchFencesRetriesAndDiscardsTheLateProcess() throws Exception {
        CountDownLatch launching = new CountDownLatch(1);
        CountDownLatch allowStart = new CountDownLatch(1);
        AtomicReference<Process> lateProcess = new AtomicReference<>();
        runner = new CodexRunner(settings, mappings, System.getenv(), stage -> { }, Path.of("/bin/kill"), builder -> {
            launching.countDown();
            try {
                if (!allowStart.await(5, TimeUnit.SECONDS)) {
                    throw new IOException("The test did not release the launcher.");
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IOException(exception);
            }
            Process process = builder.start();
            lateProcess.set(process);
            return process;
        });
        UUID id = UUID.randomUUID();
        fixture("events.jsonl", SUCCESS);
        CompletableFuture<CodexRunReport> run = CompletableFuture.supplyAsync(() -> start(id));
        try {
            assertThat(launching.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(runner.cancel(id)).isTrue();
            CodexRunReport report = run.get(2, TimeUnit.SECONDS);
            assertThat(report.status()).isEqualTo(Status.CANCELLED);
            assertThat(report.quarantined()).isTrue();
            assertThat(newRunner().start(UUID.randomUUID(), workspace, "retry", LIMIT).status())
                    .isEqualTo(Status.WORKSPACE_QUARANTINED);
        } finally {
            allowStart.countDown();
        }
        await(() -> lateProcess.get() != null && !lateProcess.get().isAlive());
        assertThat(mappings.resolve(id + ".json")).doesNotExist();
    }

    @Test
    void aShortLivedJvmDiscardsALateProcessBeforeExiting() throws Exception {
        UUID logicalId = UUID.randomUUID();
        fixture("late-launch-block", "");
        Process first = worker("late-launch", logicalId, workspace, mappings);
        try {
            assertThat(workerStatus(first)).isEqualTo("CANCELLED");
            assertThat(Files.readString(workspace.resolve("late-stopped"))).isEqualTo("stopped");
            long pid = Long.parseLong(Files.readString(workspace.resolve("cli.pid")).strip());
            assertThat(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)).isFalse();
            assertThat(mappings.resolve(logicalId + ".json")).doesNotExist();
            assertOtherWorkersDoNotLaunch(logicalId, Status.WORKSPACE_QUARANTINED);
        } finally {
            stopTestWorker(first, workspace);
        }
    }

    @Test
    void callerInterruptionSurvivesShutdown() throws Exception {
        UUID id = UUID.randomUUID();
        fixture("events.jsonl", threadEvent(THREAD));
        fixture("block", "");
        CompletableFuture<CodexRunReport> result = new CompletableFuture<>();
        Thread caller = Thread.ofVirtual().start(() -> {
            CodexRunReport report = start(id);
            if (Thread.currentThread().isInterrupted()) {
                result.complete(report);
            } else {
                result.completeExceptionally(new AssertionError("The caller lost its interrupt status."));
            }
        });
        await(() -> Files.isRegularFile(workspace.resolve("child.pid")));

        caller.interrupt();

        CodexRunReport report = result.get(10, TimeUnit.SECONDS);
        assertThat(report.status()).isEqualTo(Status.CANCELLED);
        assertThat(report.quarantined()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void callerInterruptionDuringMappingIOStopsTheCliBeforePersistenceReturns(boolean fail) throws Exception {
        CountDownLatch preparing = new CountDownLatch(1);
        CountDownLatch allowForce = new CountDownLatch(1);
        runner = new CodexRunner(settings, mappings, System.getenv(), stage -> {
            if (stage == Stage.FORCE_CONTENTS) {
                preparing.countDown();
                awaitRelease(allowForce);
                if (fail) {
                    throw new IOException("Injected failure during mapping preparation.");
                }
            }
        }, Path.of("/bin/kill"));
        UUID logicalId = UUID.randomUUID();
        fixture("events.jsonl", threadEvent(THREAD));
        fixture("block", "");
        CompletableFuture<CodexRunReport> result = new CompletableFuture<>();
        Thread caller = Thread.ofVirtual().start(() -> {
            CodexRunReport report = runner.start(logicalId, workspace, "prompt", Duration.ofSeconds(30));
            if (Thread.currentThread().isInterrupted()) {
                result.complete(report);
            } else {
                result.completeExceptionally(new AssertionError("The caller lost its interrupt status."));
            }
        });
        try {
            assertThat(preparing.await(5, TimeUnit.SECONDS)).isTrue();
            await(() -> Files.isRegularFile(workspace.resolve("child.pid")));
            caller.interrupt();
            await(() -> Files.isRegularFile(workspace.resolve("child-stopped")));
            assertThat(result).isNotDone();
            assertThat(mappings.resolve(logicalId + ".json")).doesNotExist();
        } finally {
            allowForce.countDown();
        }
        CodexRunReport report = result.get(10, TimeUnit.SECONDS);
        assertThat(report.status()).isEqualTo(fail ? Status.PERSISTENCE_UNCERTAIN : Status.CANCELLED);
        assertThat(report.mappingPublication()).isEqualTo(MappingPublication.NONE);
        assertThat(report.quarantined()).isTrue();
        assertOtherWorkersDoNotLaunch(logicalId, Status.WORKSPACE_QUARANTINED);
    }

    @Test
    void refusesRetriesAfterPublicationWithUncertainDurability() throws Exception {
        runner = new CodexRunner(settings, mappings, System.getenv(), stage -> {
            if (stage == CodexSessionStore.Stage.SYNC_DIRECTORY) {
                throw new IOException("Injected directory sync failure.");
            }
        }, Path.of("/bin/kill"));
        UUID id = UUID.randomUUID();
        fixture("events.jsonl", SUCCESS);

        CodexRunReport report = start(id);

        assertThat(report.status()).isEqualTo(Status.PERSISTENCE_UNCERTAIN);
        assertThat(report.mappingPublication()).isEqualTo(MappingPublication.UNCERTAIN);
        assertThat(report.quarantined()).isTrue();
        assertThat(mappings.resolve(id + ".json")).isRegularFile();
        assertThat(newRunner().resume(id, workspace, "continue", LIMIT).status()).isEqualTo(Status.WORKSPACE_QUARANTINED);
    }

    @Test
    void aFailureForcingRecoveryContentsPreventsLaunchAndPermitsRetry() throws Exception {
        runner = failingPersistence(Stage.FORCE_RECOVERY_CONTENTS);
        UUID logicalId = UUID.randomUUID();
        fixture("events.jsonl", SUCCESS);

        CodexRunReport report = start(logicalId);

        assertThat(report.status()).isEqualTo(Status.IO_FAILED);
        assertThat(report.quarantined()).isFalse();
        assertThat(workspace.resolve("cli.pid")).doesNotExist();
        assertThat(workerStatus(worker("start", logicalId, workspace, mappings))).isEqualTo("SUCCESS");
        assertThat(workerStatus(worker("resume", logicalId, workspace, mappings))).isEqualTo("SUCCESS");
        assertThat(workerStatus(worker("start", UUID.randomUUID(), workspace, mappings))).isEqualTo("SUCCESS");
    }

    @ParameterizedTest
    @ValueSource(strings = {"regular-index", "dangling-index", "orphan-record", "linked-record"})
    void legacyRecoveryRequiresStoppedStoreReconciliation(String state) throws Exception {
        Path index = mappings.resolve("workspace-unused.active");
        Path record = mappings.resolve("run-" + UUID.randomUUID() + ".recovery");
        if (state.equals("regular-index")) {
            Files.writeString(index, "legacy");
        }
        if (state.equals("orphan-record") || state.equals("linked-record")) {
            Files.writeString(record, "legacy");
        }
        if (state.equals("dangling-index") || state.equals("linked-record")) {
            Files.createSymbolicLink(index, record.getFileName());
        }
        assertThat(start(UUID.randomUUID()).status()).isEqualTo(Status.WORKSPACE_QUARANTINED);
        assertThat(workspace.resolve("cli.pid")).doesNotExist();
        assertThat(mappings.resolve("store.recovery")).doesNotExist();
    }

    @ParameterizedTest
    @EnumSource(value = Stage.class, names = {"SYNC_RECOVERY_RECORD", "CLEAR_RECOVERY_RECORD"})
    void aRecoveryFailureBlocksTheStoreUntilTheOperatorRemovesTheRecord(Stage stage) throws Exception {
        runner = failingPersistence(stage);
        UUID logicalId = UUID.randomUUID();
        fixture("events.jsonl", SUCCESS);

        CodexRunReport report = start(logicalId);

        boolean reachedCli = stage == Stage.CLEAR_RECOVERY_RECORD;
        assertThat(report.status()).isEqualTo(Status.PERSISTENCE_UNCERTAIN);
        assertThat(report.quarantined()).isTrue();
        assertThat(report.mappingPublication())
                .isEqualTo(reachedCli ? MappingPublication.PUBLISHED : MappingPublication.NONE);
        assertThat(Files.exists(workspace.resolve("cli.pid"))).isEqualTo(reachedCli);
        assertOtherWorkersDoNotLaunch(logicalId, Status.WORKSPACE_QUARANTINED);
        Path record = mappings.resolve("store.recovery");
        assertThat(Files.readString(record)).contains(logicalId.toString(), workspace.toString(), home.toString());
        Files.delete(record);

        assertThat(workerStatus(worker(reachedCli ? "resume" : "start", logicalId, workspace, mappings)))
                .isEqualTo("SUCCESS");
        assertThat(workerStatus(worker("start", UUID.randomUUID(), workspace, mappings))).isEqualTo("SUCCESS");
    }

    @Test
    void cancelsADetachedTermResistantChildAndQuarantinesTheWorkspace() throws Exception {
        UUID id = UUID.randomUUID();
        fixture("events.jsonl", threadEvent(THREAD));
        fixture("detached", "");
        CompletableFuture<CodexRunReport> run = CompletableFuture.supplyAsync(() -> start(id));
        await(() -> Files.isRegularFile(workspace.resolve("child.pid")));
        long pid = Long.parseLong(Files.readString(workspace.resolve("child.pid")).strip());
        try {
            assertThat(runner.cancel(id)).isTrue();
            assertThat(run.get(10, TimeUnit.SECONDS).quarantined()).isTrue();
            await(() -> ProcessHandle.of(pid).map(handle -> !handle.isAlive()).orElse(true));
        } finally {
            ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"exit 2", "while :; do :; done"})
    void aFailedOrStalledSignalHelperCannotReportACleanExit(String script) throws Exception {
        Path helper = Files.writeString(temporary.resolve("signal"), "#!/bin/sh\n" + script + "\n");
        Files.setPosixFilePermissions(helper, PosixFilePermissions.fromString("rwx------"));
        runner = new CodexRunner(settings, mappings, System.getenv(), stage -> { }, helper);
        fixture("events.jsonl", SUCCESS);

        CodexRunReport report = start(UUID.randomUUID());

        assertThat(report.status()).isEqualTo(Status.UNSAFE_CLEANUP);
        assertThat(report.quarantined()).isTrue();
    }

    @Test
    void rejectsAHomeReplacedAtTheSamePathBeforeOrAfterRunnerRestart() throws Exception {
        UUID id = UUID.randomUUID();
        fixture("events.jsonl", SUCCESS);
        assertThat(start(id).status()).isEqualTo(Status.SUCCESS);
        Files.move(home, home.resolveSibling("previous home"));
        privateDirectory(home);
        Files.delete(workspace.resolve("cli.pid"));

        assertThat(resume(id).status()).isEqualTo(Status.UNSAFE_DIRECTORY);
        assertThat(newRunner().resume(id, workspace, "continue", LIMIT).status()).isEqualTo(Status.STALE_MAPPING);
        assertThat(workspace.resolve("cli.pid")).doesNotExist();
    }

    @Test
    void rejectsUnsafeDirectoriesAndAcceptsAliasesToTheSameVerifiedIdentity() throws Exception {
        UUID id = UUID.randomUUID();
        fixture("events.jsonl", SUCCESS);
        assertThat(start(id).status()).isEqualTo(Status.SUCCESS);
        Path alias = Files.createSymbolicLink(temporary.resolve("workspace-alias"), workspace);
        assertThat(runner.resume(id, alias, "continue", LIMIT).status()).isEqualTo(Status.SUCCESS);
        assertThat(runner.start(UUID.randomUUID(), home, "test", LIMIT).status()).isEqualTo(Status.UNSAFE_DIRECTORY);
        assertThat(runner.start(UUID.randomUUID(), temporary, "test", LIMIT).status()).isEqualTo(Status.UNSAFE_DIRECTORY);

        Path homeAlias = Files.createSymbolicLink(temporary.resolve("home-alias"), home);
        var aliasSettings = new Settings(settings.executable(), homeAlias, settings.model(), settings.reasoningEffort());
        assertThat(new CodexRunner(aliasSettings, mappings).resume(id, alias, "continue", LIMIT).status())
                .isEqualTo(Status.SUCCESS);
        assertThatThrownBy(() -> new CodexRunner(aliasSettings, home.resolve("mappings")))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> new CodexRunner(settings, mappings, Map.of("TMPDIR", temporary.toString())))
                .isInstanceOf(IOException.class);
        Files.setPosixFilePermissions(home, PosixFilePermissions.fromString("rwxr-xr-x"));
        assertThat(resume(id).status()).isEqualTo(Status.UNSAFE_DIRECTORY);
    }

    @Test
    void rejectsStateUnderTheSystemTemporaryDirectory() throws Exception {
        Path privateTemporary = Files.createTempDirectory(Path.of("/tmp"), "codex-state-");
        try {
            var temporarySettings = new Settings(settings.executable(), privateTemporary,
                    settings.model(), settings.reasoningEffort());
            assertThatThrownBy(() -> new CodexRunner(temporarySettings, mappings)).isInstanceOf(IOException.class);
            assertThatThrownBy(() -> new CodexRunner(settings, privateTemporary.resolve("store")))
                    .isInstanceOf(IOException.class);
            assertThat(privateTemporary.resolve("store")).doesNotExist();
        } finally {
            Files.delete(privateTemporary);
        }
    }

    @Test
    void rejectsVersionOneWithoutFallingBackToAFreshSession() throws Exception {
        UUID id = UUID.randomUUID();
        fixture("events.jsonl", SUCCESS);
        assertThat(start(id).status()).isEqualTo(Status.SUCCESS);
        Path mapping = mappings.resolve(id + ".json");
        Files.writeString(mapping, Files.readString(mapping).replace("\"version\":2", "\"version\":1"));
        Files.delete(workspace.resolve("cli.pid"));

        assertThat(resume(id).status()).isEqualTo(Status.INVALID_MAPPING);
        assertThat(workspace.resolve("cli.pid")).doesNotExist();
    }

    @Test
    void distinguishesTheExactStaleDiagnosticFromLookalikesAndScansAllOfStderr() throws Exception {
        UUID id = UUID.randomUUID();
        fixture("events.jsonl", SUCCESS);
        assertThat(start(id).status()).isEqualTo(Status.SUCCESS);
        fixture("large-stderr", "");
        fixture("stale-thread", THREAD.toString());
        assertThat(resume(id).status()).isEqualTo(Status.STALE_MAPPING);

        fixture("stale-thread", OTHER_THREAD.toString());
        assertThat(resume(id).status()).isEqualTo(Status.PROCESS_EXIT);
    }

    @Test
    void aDiagnosticEmbeddedInOtherTextDoesNotMeanTheThreadIsStale() throws Exception {
        UUID id = UUID.randomUUID();
        fixture("events.jsonl", SUCCESS);
        assertThat(start(id).status()).isEqualTo(Status.SUCCESS);
        fixture("events.jsonl", "");
        fixture("other-stderr", "warning: Error: thread/resume: thread/resume failed: no rollout found for thread id "
                + THREAD + " (code -32600)\n");
        fixture("exit-code", "1");
        assertThat(resume(id).status()).isEqualTo(Status.PROCESS_EXIT);
    }

    private Process worker(String mode, UUID id, Path directory, Path store) throws IOException {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        return new ProcessBuilder(java, "-cp", System.getProperty("surefire.test.class.path",
                System.getProperty("java.class.path")), CodexTestWorker.class.getName(), mode,
                settings.executable().toString(), home.toString(), store.toString(), id.toString(), directory.toString())
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
    }

    private void assertOtherWorkersDoNotLaunch(UUID logicalId, Status status) throws Exception {
        Path separateWorkspace = Files.createTempDirectory(temporary, "separate-worktree-");
        Path alias = Files.createSymbolicLink(separateWorkspace.resolve("workspace-alias"), workspace);
        Path cliPid = workspace.resolve("cli.pid");
        String original = Files.exists(cliPid) ? Files.readString(cliPid) : null;

        assertThat(workerStatus(worker("start", logicalId, separateWorkspace, mappings))).isEqualTo(status.name());
        assertThat(workerStatus(worker("start", UUID.randomUUID(), separateWorkspace, mappings))).isEqualTo(status.name());
        assertThat(separateWorkspace.resolve("cli.pid")).doesNotExist();
        assertThat(workerStatus(worker("start", UUID.randomUUID(), alias, mappings))).isEqualTo(status.name());
        if (original == null) {
            assertThat(cliPid).doesNotExist();
        } else {
            assertThat(Files.readString(cliPid)).isEqualTo(original);
        }
    }

    private CodexRunner failingPersistence(Stage failure) throws IOException {
        return new CodexRunner(settings, mappings, System.getenv(), stage -> {
            if (stage == failure) {
                throw new IOException("Injected persistence failure.");
            }
        }, Path.of("/bin/kill"));
    }

    private static void awaitRelease(CountDownLatch release) throws IOException {
        try {
            if (!release.await(20, TimeUnit.SECONDS)) {
                throw new IOException("The test did not release the publisher.");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException(exception);
        }
    }

    private static String workerStatus(Process worker) throws Exception {
        assertThat(worker.waitFor(10, TimeUnit.SECONDS)).isTrue();
        assertThat(worker.exitValue()).isZero();
        return new String(worker.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).strip();
    }

    private static void stopTestWorker(Process worker, Path directory) throws Exception {
        worker.destroyForcibly();
        for (String name : List.of("cli.pid", "child.pid")) {
            Path pidFile = directory.resolve(name);
            if (Files.exists(pidFile)) {
                long pid = Long.parseLong(Files.readString(pidFile).strip());
                ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly);
            }
        }
    }

    private static Path privateDirectory(Path path) throws IOException {
        return Files.createDirectory(path, PosixFilePermissions.asFileAttribute(
                PosixFilePermissions.fromString("rwx------"))).toRealPath();
    }

    private CodexRunner newRunner() throws Exception {
        return new CodexRunner(settings, mappings, Map.ofEntries(
                Map.entry("PATH", "/usr/bin:/bin"), Map.entry("LC_ALL", "C"),
                Map.entry("HOME", "/other/home"), Map.entry("CODEX_HOME", "/other/codex"),
                Map.entry("GH_TOKEN", "secret"), Map.entry("GITHUB_TOKEN", "secret"),
                Map.entry("ANTHROPIC_API_KEY", "secret"), Map.entry("OPENAI_API_KEY", "secret"),
                Map.entry("SSH_AUTH_SOCK", "/other/socket"), Map.entry("CUSTOM_PASSWORD", "secret")));
    }

    private CodexRunReport start(UUID logicalId) {
        return runner.start(logicalId, workspace, "prompt", LIMIT);
    }

    private CodexRunReport resume(UUID logicalId) {
        return runner.resume(logicalId, workspace, "continue", LIMIT);
    }

    private void fixture(String name, String content) throws Exception {
        Files.writeString(workspace.resolve(name), content);
    }

    private static String threadEvent(UUID threadId) {
        return "{\"type\":\"thread.started\",\"thread_id\":\"" + threadId + "\"}\n";
    }

    private void assertChildStopped() throws Exception {
        assertThat(Files.readString(workspace.resolve("child-stopped"))).isEqualTo("stopped");
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + LIMIT.toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }
}

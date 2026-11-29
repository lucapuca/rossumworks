package com.meterian.factory.agent.codex;

import static org.assertj.core.api.Assertions.assertThat;

import com.meterian.factory.agent.codex.CodexRunReport.Status;
import com.meterian.factory.agent.codex.CodexRunner.ReasoningEffort;
import com.meterian.factory.agent.codex.CodexRunner.Settings;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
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

    @TempDir
    Path temporary;

    private Path workspace;
    private Path mappings;
    private Path home;
    private Settings settings;
    private CodexRunner runner;

    @BeforeEach
    void prepareRunner() throws Exception {
        workspace = Files.createDirectory(temporary.resolve("work tree")).toRealPath();
        home = Files.createDirectory(temporary.resolve("codex home")).toRealPath();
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
                "exec", "--cd", workspace.toString(), "--sandbox", "workspace-write", "--config",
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
        assertThat(run.get(10, TimeUnit.SECONDS).status()).isEqualTo(Status.CANCELLED);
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
        assertChildStopped();
    }

    @Test
    void endsAChildThatKeepsThePipesOpenAfterTheProcessExits() throws Exception {
        fixture("events.jsonl", SUCCESS);
        fixture("orphan", "");

        assertThat(start(UUID.randomUUID()).status()).isEqualTo(Status.SUCCESS);
        assertChildStopped();
    }

    @Test
    void drainsLargeStdoutAndStderrWhileWritingALargePrompt() throws Exception {
        String event = "{\"type\":\"future.event\",\"payload\":\"" + "x".repeat(8192) + "\"}\n";
        fixture("events.jsonl", threadEvent(THREAD) + event.repeat(600) + COMPLETED);
        fixture("large-stderr", "");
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

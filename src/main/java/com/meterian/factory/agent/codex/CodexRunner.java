package com.meterian.factory.agent.codex;

import com.meterian.factory.agent.codex.CodexRunReport.Status;
import com.meterian.factory.agent.codex.CodexSessionStore.InvalidMappingException;
import com.meterian.factory.agent.codex.CodexSessionStore.Mapping;
import com.meterian.factory.agent.codex.CodexSessionStore.Workspace;
import com.meterian.factory.process.ProcessGroup;
import com.meterian.factory.process.ProcessGroupLauncher;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Runs Codex outside the worker workflow. All settings and paths come from the caller. */
public final class CodexRunner {

    private static final int STDERR_PREFIX_BYTES = 16 * 1024;
    private static final Executor VIRTUAL_THREADS = Thread.ofVirtual()::start;

    private final CodexSessionStore store;
    private final CodexCommand command;
    private final ProcessGroupLauncher launcher = ProcessGroupLauncher.createForThisSystem();
    private final Map<UUID, CompletableFuture<Void>> cancellations = new ConcurrentHashMap<>();

    public CodexRunner(Settings settings, Path mappingDirectory) throws IOException {
        this(settings, mappingDirectory, System.getenv());
    }

    CodexRunner(Settings settings, Path mappingDirectory, Map<String, String> parentEnvironment) throws IOException {
        Path codexHome = settings.codexHome().toRealPath();
        if (!Files.isDirectory(codexHome)) {
            throw new IOException("The Codex home must be a directory.");
        }
        store = new CodexSessionStore(mappingDirectory);
        if (overlaps(store.directory(), codexHome)) {
            throw new IOException("The Codex home and mapping directory must be separate.");
        }
        command = new CodexCommand(settings, codexHome, parentEnvironment);
    }

    /** Starts a session with a new logical ID. The caller gives each review a new ID. */
    public CodexRunReport start(UUID logicalId, Path workingDirectory, String prompt, Duration timeout) {
        return run(logicalId, workingDirectory, prompt, timeout, false);
    }

    /** Resumes the thread that the worker recorded for this logical ID and workspace. */
    public CodexRunReport resume(UUID logicalId, Path workingDirectory, String prompt, Duration timeout) {
        return run(logicalId, workingDirectory, prompt, timeout, true);
    }

    /** Requests a stop for a run that is active in this runner. */
    public boolean cancel(UUID logicalId) {
        CompletableFuture<Void> cancellation = cancellations.get(logicalId);
        return cancellation != null && cancellation.complete(null);
    }

    private CodexRunReport run(UUID logicalId, Path workingDirectory, String prompt, Duration timeout, boolean resume) {
        Objects.requireNonNull(prompt);
        long timeoutNanos = timeout.toNanos();
        if (timeoutNanos <= 0) {
            throw new IllegalArgumentException("The Codex timeout must be positive.");
        }
        long deadline = System.nanoTime() + timeoutNanos;
        CompletableFuture<Void> cancellation = new CompletableFuture<>();
        if (cancellations.putIfAbsent(logicalId, cancellation) != null) {
            return CodexRunReport.withoutProcess(Status.SESSION_BUSY);
        }
        try {
            Workspace workspace = Workspace.of(workingDirectory);
            if (overlaps(workspace.path(), store.directory()) || overlaps(workspace.path(), command.codexHome())) {
                return CodexRunReport.withoutProcess(Status.WORKSPACE_MISMATCH);
            }
            Optional<Mapping> saved = store.find(logicalId);
            if (saved.isPresent() != resume) {
                return CodexRunReport.withoutProcess(resume ? Status.MISSING_MAPPING : Status.MAPPING_CONFLICT);
            }
            Optional<Status> contextFailure = saved.flatMap(mapping -> mapping.verify(workspace, command.codexHome()));
            if (contextFailure.isPresent()) {
                return CodexRunReport.withoutProcess(contextFailure.orElseThrow());
            }
            Optional<UUID> threadId = saved.map(Mapping::threadId);
            CodexEvents events = new CodexEvents(threadId,
                    id -> resume ? Optional.empty() : remember(logicalId, new Mapping(workspace, command.codexHome(), id)));
            return execute(workspace.path(), prompt, threadId, events, deadline, cancellation);
        } catch (InvalidMappingException exception) {
            return CodexRunReport.withoutProcess(Status.INVALID_MAPPING);
        } catch (IOException exception) {
            return CodexRunReport.withoutProcess(Status.IO_FAILED);
        } finally {
            cancellations.remove(logicalId, cancellation);
        }
    }

    private Optional<Status> remember(UUID logicalId, Mapping mapping) {
        try {
            return store.remember(logicalId, mapping) ? Optional.empty() : Optional.of(Status.MAPPING_CONFLICT);
        } catch (IOException exception) {
            return Optional.of(Status.IO_FAILED);
        }
    }

    private CodexRunReport execute(Path workspace, String prompt, Optional<UUID> threadId, CodexEvents events,
                                   long deadline, CompletableFuture<Void> cancellation) {
        if (wasCancelled(cancellation)) {
            return CodexRunReport.withoutProcess(Status.CANCELLED);
        }
        if (deadline - System.nanoTime() <= 0) {
            return CodexRunReport.withoutProcess(Status.TIMED_OUT);
        }
        if (!command.hasExecutable()) {
            return CodexRunReport.withoutProcess(Status.LAUNCH_FAILED);
        }
        Process process;
        try {
            process = launcher.prepare(command.arguments(workspace, threadId), command.environment())
                    .directory(workspace.toFile())
                    .start();
        } catch (IOException exception) {
            return CodexRunReport.withoutProcess(Status.LAUNCH_FAILED);
        }

        CompletableFuture<Process> exit = process.onExit();
        CompletableFuture<Void> shutdown = new CompletableFuture<>();
        CompletableFuture<Void> cleanup = CompletableFuture.anyOf(exit, shutdown)
                .thenRunAsync(() -> terminate(process), VIRTUAL_THREADS);
        CompletableFuture<Void> output = startTask(() -> {
            events.read(process.getInputStream());
            return null;
        });
        CompletableFuture<Boolean> missingThread = startTask(() -> readStandardError(process, threadId));
        CompletableFuture<Void> input = startTask(() -> {
            try (OutputStream stream = process.getOutputStream()) {
                stream.write(prompt.getBytes(StandardCharsets.UTF_8));
            }
            return null;
        });
        CompletableFuture<Void> finished = CompletableFuture.allOf(exit, output, missingThread, input);

        Status stopped = null;
        try {
            CompletableFuture.anyOf(cancellation, finished).get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException exception) {
            stopped = Status.TIMED_OUT;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            stopped = Status.CANCELLED;
        } catch (ExecutionException exception) {
            // Determine the outcome from the exit code and the events also when a pipe fails.
        } finally {
            shutdown.complete(null);
            cleanup.join();
        }

        if (wasCancelled(cancellation)) {
            stopped = Status.CANCELLED;
        }
        if (stopped != null) {
            return new CodexRunReport(stopped, events.threadId(), events.usage(), OptionalInt.empty());
        }
        int exitCode = exit.join().exitValue();
        Status status = events.failure().orElseGet(() -> {
            if (exitCode != 0) {
                boolean stale = events.threadId().isEmpty() && !missingThread.isCompletedExceptionally()
                        && missingThread.join();
                return stale ? Status.STALE_MAPPING : Status.PROCESS_EXIT;
            }
            if (finished.isCompletedExceptionally()) {
                return Status.IO_FAILED;
            }
            return events.completed() ? Status.SUCCESS : Status.INCOMPLETE_OUTPUT;
        });
        return new CodexRunReport(status, events.threadId(), events.usage(), OptionalInt.of(exitCode));
    }

    private static boolean readStandardError(Process process, Optional<UUID> requestedThread) throws IOException {
        try (InputStream stream = process.getErrorStream()) {
            byte[] prefix = stream.readNBytes(STDERR_PREFIX_BYTES);
            stream.transferTo(OutputStream.nullOutputStream());
            return requestedThread.isPresent()
                    && new String(prefix, StandardCharsets.UTF_8).contains(
                            "no rollout found for thread id " + requestedThread.orElseThrow());
        }
    }

    private static void terminate(Process process) {
        ProcessGroup.terminate(process.pid(), Map.of());
        if (process.isAlive()) {
            process.toHandle().destroyForcibly();
        }
    }

    private static <Result> CompletableFuture<Result> startTask(Callable<Result> task) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return task.call();
            } catch (Exception exception) {
                throw new CompletionException(exception);
            }
        }, VIRTUAL_THREADS);
    }

    private static boolean wasCancelled(CompletableFuture<Void> cancellation) {
        return cancellation.isDone() || Thread.currentThread().isInterrupted();
    }

    private static boolean overlaps(Path first, Path second) {
        return first.startsWith(second) || second.startsWith(first);
    }

    public record Settings(Path executable, Path codexHome, Optional<String> model,
                           Optional<ReasoningEffort> reasoningEffort) {

        public Settings {
            executable = executable.toAbsolutePath().normalize();
            codexHome = codexHome.toAbsolutePath().normalize();
            Objects.requireNonNull(reasoningEffort);
            if (model.filter(String::isBlank).isPresent()) {
                throw new IllegalArgumentException("The Codex model must have a name.");
            }
        }
    }

    public enum ReasoningEffort {
        NONE, MINIMAL, LOW, MEDIUM, HIGH, XHIGH
    }
}

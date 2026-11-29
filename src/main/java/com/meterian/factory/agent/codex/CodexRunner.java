package com.meterian.factory.agent.codex;

import com.meterian.factory.agent.codex.CodexRunReport.Status;
import com.meterian.factory.agent.codex.CodexSessionStore.InvalidMappingException;
import com.meterian.factory.agent.codex.CodexSessionStore.Mapping;
import com.meterian.factory.agent.codex.CodexSessionStore.PersistenceHook;
import com.meterian.factory.process.ProcessGroupLauncher;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Runs Codex outside the worker workflow. All settings and paths come from the caller. */
public final class CodexRunner {

    private final CodexSessionStore store;
    private final CodexCommand command;
    private final CodexDirectory home;
    private final Path configuredHome;
    private final Path signalProgram;
    private final ProcessStarter starter;
    private final Map<String, String> temporaryEnvironment;
    private final ProcessGroupLauncher launcher = ProcessGroupLauncher.createForThisSystem();
    private final Map<UUID, CompletableFuture<Void>> cancellations = new ConcurrentHashMap<>();

    public CodexRunner(Settings settings, Path mappingDirectory) throws IOException {
        this(settings, mappingDirectory, System.getenv());
    }

    CodexRunner(Settings settings, Path mappingDirectory, Map<String, String> parentEnvironment) throws IOException {
        this(settings, mappingDirectory, parentEnvironment, stage -> { }, Path.of("/bin/kill"));
    }

    CodexRunner(Settings settings, Path mappingDirectory, Map<String, String> parentEnvironment,
                PersistenceHook hook, Path signalProgram) throws IOException {
        this(settings, mappingDirectory, parentEnvironment, hook, signalProgram, ProcessBuilder::start);
    }

    CodexRunner(Settings settings, Path mappingDirectory, Map<String, String> parentEnvironment,
                PersistenceHook hook, Path signalProgram, ProcessStarter starter) throws IOException {
        String operatingSystem = System.getProperty("os.name");
        if (!operatingSystem.equals("Linux") && !operatingSystem.equals("Mac OS X")) {
            throw new IOException("The Codex runner supports Linux and macOS.");
        }
        this.signalProgram = signalProgram;
        this.starter = starter;
        temporaryEnvironment = Map.copyOf(parentEnvironment);
        configuredHome = settings.codexHome();
        home = CodexDirectory.readPrivate(configuredHome);
        home.rejectTemporaryPlacement(temporaryEnvironment);
        if (Files.notExists(mappingDirectory)) {
            CodexDirectory.read(mappingDirectory.toAbsolutePath().getParent())
                    .rejectTemporaryPlacement(temporaryEnvironment);
        }
        store = new CodexSessionStore(mappingDirectory, hook);
        store.directory().rejectTemporaryPlacement(temporaryEnvironment);
        if (store.directory().overlaps(home)) {
            throw new IOException("The Codex home and mapping directory overlap.");
        }
        command = new CodexCommand(settings, home.path(), parentEnvironment);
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
        try (CodexOwnership ownership = new CodexOwnership(store.directory())) {
            CodexDirectory workspace = CodexDirectory.read(workingDirectory);
            if (!verifyDirectories(workspace, workingDirectory)) {
                return CodexRunReport.withoutProcess(Status.UNSAFE_DIRECTORY);
            }
            Status unavailable = ownership.acquire(logicalId, workspace);
            if (unavailable != null) {
                return CodexRunReport.withoutProcess(unavailable);
            }
            Optional<Mapping> saved = store.find(logicalId);
            if (saved.isPresent() != resume) {
                return CodexRunReport.withoutProcess(resume ? Status.MISSING_MAPPING : Status.MAPPING_CONFLICT);
            }
            Optional<Status> contextFailure = saved.flatMap(mapping -> mapping.verify(workspace, home));
            if (contextFailure.isPresent()) {
                return CodexRunReport.withoutProcess(contextFailure.orElseThrow());
            }
            Optional<UUID> threadId = saved.map(Mapping::threadId);
            return execute(logicalId, workspace, workingDirectory, prompt, threadId, deadline, cancellation, ownership);
        } catch (InvalidMappingException exception) {
            return CodexRunReport.withoutProcess(Status.INVALID_MAPPING);
        } catch (IOException exception) {
            return CodexRunReport.withoutProcess(Status.IO_FAILED);
        } finally {
            cancellations.remove(logicalId, cancellation);
        }
    }

    private CodexRunReport execute(UUID logicalId, CodexDirectory workspace, Path workingDirectory, String prompt,
                                   Optional<UUID> threadId, long deadline, CompletableFuture<Void> cancellation,
                                   CodexOwnership ownership) {
        Status stop = beforeLaunch(deadline, cancellation);
        if (stop != null) {
            return CodexRunReport.withoutProcess(stop);
        }
        try {
            ownership.arm(logicalId, workspace);
        } catch (IOException exception) {
            return CodexRunReport.withoutProcess(Status.PERSISTENCE_UNCERTAIN);
        }
        if (!verifyDirectories(workspace, workingDirectory)) {
            return CodexRunReport.withoutProcess(Status.WORKSPACE_QUARANTINED);
        }
        stop = beforeLaunch(deadline, cancellation);
        if (stop != null) {
            return release(ownership, CodexRunReport.withoutProcess(stop));
        }

        ProcessBuilder builder = launcher.prepare(command.arguments(workspace.path(), threadId), command.environment())
                .directory(workspace.path().toFile());
        CompletableFuture<Process> launch = CodexProcess.task(() -> {
            if (cancellation.isDone() || deadline - System.nanoTime() <= 0) {
                return null;
            }
            if (!verifyDirectories(workspace, workingDirectory)) {
                throw new UnsafeDirectoryException();
            }
            return starter.start(builder);
        });
        CodexRunReport report;
        try {
            CompletableFuture.anyOf(cancellation, launch).get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            if (!launch.isDone()) {
                return abandonLaunch(launch, Status.CANCELLED);
            }
            Process process = launch.get();
            if (process == null) {
                return release(ownership, CodexRunReport.withoutProcess(
                        cancellation.isDone() ? Status.CANCELLED : Status.TIMED_OUT));
            }
            report = new CodexProcess(process, signalProgram).run(prompt, threadId, deadline, cancellation,
                    id -> remember(logicalId, new Mapping(workspace, home, id), deadline, cancellation));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return abandonLaunch(launch, Status.CANCELLED);
        } catch (TimeoutException exception) {
            return abandonLaunch(launch, Status.TIMED_OUT);
        } catch (ExecutionException exception) {
            if (exception.getCause() instanceof UnsafeDirectoryException) {
                return CodexRunReport.withoutProcess(Status.WORKSPACE_QUARANTINED);
            }
            return release(ownership, CodexRunReport.withoutProcess(Status.LAUNCH_FAILED));
        }
        if (report.quarantined()) {
            return report;
        }
        if (!verifyDirectories(workspace, workingDirectory)) {
            return new CodexRunReport(Status.UNSAFE_DIRECTORY, report.threadId(), report.usage(), report.exitCode(), true);
        }
        return release(ownership, report);
    }

    private CodexRunReport abandonLaunch(CompletableFuture<Process> launch, Status reason) {
        launch.thenAcceptAsync(process -> {
            if (process != null) {
                new CodexProcess(process, signalProgram).discard();
            }
        }, Thread.ofVirtual()::start);
        return new CodexRunReport(reason, Optional.empty(), Optional.empty(), OptionalInt.empty(), true);
    }

    @FunctionalInterface
    interface ProcessStarter {
        Process start(ProcessBuilder builder) throws IOException;
    }

    private static final class UnsafeDirectoryException extends IOException {
    }

    private Status beforeLaunch(long deadline, CompletableFuture<Void> cancellation) {
        if (cancelled(cancellation)) {
            return Status.CANCELLED;
        }
        if (deadline - System.nanoTime() <= 0) {
            return Status.TIMED_OUT;
        }
        return command.hasExecutable() ? null : Status.LAUNCH_FAILED;
    }

    private Optional<Status> remember(UUID logicalId, Mapping mapping, long deadline,
                                      CompletableFuture<Void> cancellation) {
        try {
            store.revalidate();
            return switch (store.remember(logicalId, mapping,
                    () -> cancelled(cancellation) || deadline - System.nanoTime() <= 0)) {
                case EXISTS -> Optional.of(Status.MAPPING_CONFLICT);
                case UNCERTAIN -> Optional.of(Status.PERSISTENCE_UNCERTAIN);
                case SKIPPED, DURABLE -> Optional.empty();
            };
        } catch (IOException exception) {
            return Optional.of(Status.PERSISTENCE_UNCERTAIN);
        }
    }

    private boolean verifyDirectories(CodexDirectory workspace, Path requestedWorkspace) {
        try {
            store.revalidate();
            return home.sameDirectory(CodexDirectory.readPrivate(configuredHome))
                    && workspace.sameDirectory(CodexDirectory.read(requestedWorkspace))
                    && !workspace.overlaps(store.directory()) && !workspace.overlaps(home);
        } catch (IOException exception) {
            return false;
        }
    }

    private static CodexRunReport release(CodexOwnership ownership, CodexRunReport report) {
        boolean interrupted = Thread.interrupted();
        try {
            ownership.clear();
            return report;
        } catch (IOException exception) {
            return new CodexRunReport(Status.PERSISTENCE_UNCERTAIN, report.threadId(), report.usage(),
                    report.exitCode(), true);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static boolean cancelled(CompletableFuture<Void> cancellation) {
        return cancellation.isDone() || Thread.currentThread().isInterrupted();
    }

    public record Settings(Path executable, Path codexHome, Optional<String> model,
                           Optional<ReasoningEffort> reasoningEffort) {

        public Settings {
            executable = executable.toAbsolutePath().normalize();
            codexHome = codexHome.toAbsolutePath();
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

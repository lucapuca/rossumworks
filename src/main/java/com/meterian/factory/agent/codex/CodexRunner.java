package com.meterian.factory.agent.codex;

import com.meterian.factory.agent.codex.CodexRunReport.Status;
import com.meterian.factory.agent.codex.CodexSessionStore.InvalidMappingException;
import com.meterian.factory.agent.codex.CodexSessionStore.Mapping;
import com.meterian.factory.agent.codex.CodexSessionStore.PersistenceHook;
import com.meterian.factory.agent.codex.CodexSessionStore.Publication;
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
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/** Runs Codex outside the worker workflow. All settings and paths come from the caller. */
public final class CodexRunner {

    private final CodexSessionStore store;
    private final CodexCommand command;
    private final CodexDirectory home;
    private final Path configuredHome;
    private final Path signalProgram;
    private final ProcessStarter starter;
    private final PersistenceHook hook;
    private final Map<String, String> temporaryEnvironment;
    private final ProcessGroupLauncher launcher = ProcessGroupLauncher.createForThisSystem();
    private final AtomicReference<ActiveRun> activeRun = new AtomicReference<>();

    private record ActiveRun(UUID logicalId, CodexRunControl control) { }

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
        this.hook = hook;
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

    /** Requests a process stop. A request after publication commitment cannot prevent the mapping. */
    public boolean cancel(UUID logicalId) {
        ActiveRun run = activeRun.get();
        return run != null && run.logicalId().equals(logicalId) && run.control().cancel();
    }

    private CodexRunReport run(UUID logicalId, Path workingDirectory, String prompt, Duration timeout, boolean resume) {
        Objects.requireNonNull(prompt);
        long timeoutNanos = timeout.toNanos();
        if (timeoutNanos <= 0) {
            throw new IllegalArgumentException("The Codex timeout must be positive.");
        }
        CodexRunControl control = new CodexRunControl(System.nanoTime() + timeoutNanos, System::nanoTime);
        var run = new ActiveRun(Objects.requireNonNull(logicalId), control);
        if (!activeRun.compareAndSet(null, run)) {
            return CodexRunReport.withoutProcess(Status.SESSION_BUSY);
        }
        try {
            if (Thread.currentThread().isInterrupted()) {
                control.cancel();
            }
            var result = CompletableFuture.supplyAsync(
                    () -> runOwned(logicalId, workingDirectory, prompt, resume, control),
                    Thread.ofPlatform().daemon(false).name("codex-run")::start);
            return awaitResult(result, control);
        } finally {
            activeRun.set(null);
        }
    }

    private static CodexRunReport awaitResult(CompletableFuture<CodexRunReport> result, CodexRunControl control) {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    return result.get();
                } catch (InterruptedException exception) {
                    interrupted = true;
                    control.cancel();
                }
            }
        } catch (ExecutionException exception) {
            throw new CompletionException(exception.getCause());
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private CodexRunReport runOwned(UUID logicalId, Path workingDirectory, String prompt, boolean resume,
                                    CodexRunControl control) {
        try (CodexOwnership ownership = new CodexOwnership(store.directory(), hook)) {
            CodexDirectory workspace = CodexDirectory.read(workingDirectory);
            if (!verifyDirectories(workspace, workingDirectory)) {
                return withoutProcess(control, Status.UNSAFE_DIRECTORY);
            }
            Status unavailable = ownership.acquire();
            if (unavailable != null) {
                return withoutProcess(control, unavailable);
            }
            Optional<Mapping> saved = store.find(logicalId);
            if (saved.isPresent() != resume) {
                return withoutProcess(control, resume ? Status.MISSING_MAPPING : Status.MAPPING_CONFLICT);
            }
            Optional<Status> contextFailure = saved.flatMap(mapping -> mapping.verify(workspace, home));
            if (contextFailure.isPresent()) {
                return withoutProcess(control, contextFailure.orElseThrow());
            }
            Optional<UUID> threadId = saved.map(Mapping::threadId);
            return execute(logicalId, workspace, workingDirectory, prompt, threadId, control, ownership);
        } catch (InvalidMappingException exception) {
            return withoutProcess(control, Status.INVALID_MAPPING);
        } catch (IOException exception) {
            return withoutProcess(control, Status.IO_FAILED);
        }
    }

    private CodexRunReport execute(UUID logicalId, CodexDirectory workspace, Path workingDirectory, String prompt,
                                   Optional<UUID> threadId, CodexRunControl control, CodexOwnership ownership) {
        if (control.stopRequested() != null || !command.hasExecutable()) {
            return withoutProcess(control, Status.LAUNCH_FAILED);
        }
        try {
            ownership.arm(logicalId, workspace, home);
        } catch (IOException exception) {
            return withoutProcess(control, ownership.armed() ? Status.PERSISTENCE_UNCERTAIN : Status.IO_FAILED);
        }
        if (!verifyDirectories(workspace, workingDirectory)) {
            return withoutProcess(control, Status.WORKSPACE_QUARANTINED);
        }
        if (control.stopRequested() != null || !command.hasExecutable()) {
            return release(ownership, withoutProcess(control, Status.LAUNCH_FAILED));
        }

        ProcessBuilder builder = launcher.prepare(command.arguments(workspace.path(), threadId), command.environment())
                .directory(workspace.path().toFile());
        try (Launch launch = new Launch(() -> {
            if (control.stopRequested() != null) {
                return null;
            }
            if (!verifyDirectories(workspace, workingDirectory)) {
                throw new UnsafeDirectoryException();
            }
            return control.stopRequested() == null ? starter.start(builder) : null;
        }, signalProgram)) {
            Process process = launch.await(control);
            if (process == null) {
                return release(ownership, withoutProcess(control, Status.LAUNCH_FAILED));
            }
            var supervisor = new CodexProcess(process, signalProgram);
            if (control.stopRequested() != null) {
                supervisor.discard();
                return abandonedLaunch(control.finish());
            }
            var publication = new CodexPublication(store, logicalId, workspace, home, control);
            CodexRunReport report;
            Publication outcome;
            try {
                report = supervisor.run(prompt, threadId, control, publication);
            } finally {
                outcome = publication.await();
            }
            return finishExecution(ownership, workspace, workingDirectory, control, report, outcome);
        } catch (InterruptedException exception) {
            control.cancel();
            Thread.currentThread().interrupt();
            return abandonedLaunch(control.finish());
        } catch (TimeoutException | CancellationException exception) {
            return abandonedLaunch(control.finish());
        } catch (ExecutionException exception) {
            if (exception.getCause() instanceof UnsafeDirectoryException) {
                return withoutProcess(control, Status.WORKSPACE_QUARANTINED);
            }
            Status stop = control.finish();
            return abandonedLaunch(stop == null ? Status.LAUNCH_FAILED : stop);
        }
    }

    private CodexRunReport finishExecution(CodexOwnership ownership, CodexDirectory workspace, Path workingDirectory,
                                           CodexRunControl control, CodexRunReport report, Publication publication) {
        boolean directoriesChanged = !report.quarantined() && !verifyDirectories(workspace, workingDirectory);
        Status stop = control.finish();
        Status publicationFailure = CodexPublication.failure(publication);
        Status status = publicationFailure;
        if (publicationFailure == null) {
            status = directoriesChanged ? Status.UNSAFE_DIRECTORY : report.status();
            if (stop != null) {
                status = stop;
            }
        }
        boolean quarantined = report.quarantined() || stop != null || directoriesChanged || publicationFailure != null;
        CodexRunReport result = new CodexRunReport(status, report.threadId(), report.usage(), report.exitCode(),
                quarantined, CodexPublication.describe(publication));
        return quarantined ? result : release(ownership, result);
    }

    private static CodexRunReport abandonedLaunch(Status reason) {
        return new CodexRunReport(Objects.requireNonNull(reason), Optional.empty(), Optional.empty(),
                OptionalInt.empty(), true);
    }

    private static CodexRunReport withoutProcess(CodexRunControl control, Status status) {
        Status stop = control.finish();
        if (stop != null && status != Status.WORKSPACE_QUARANTINED && status != Status.PERSISTENCE_UNCERTAIN) {
            status = stop;
        }
        return CodexRunReport.withoutProcess(status);
    }

    @FunctionalInterface
    interface ProcessStarter {
        Process start(ProcessBuilder builder) throws IOException;
    }

    private static final class UnsafeDirectoryException extends IOException {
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
        try {
            ownership.clear();
            return report;
        } catch (IOException exception) {
            return new CodexRunReport(Status.PERSISTENCE_UNCERTAIN, report.threadId(), report.usage(),
                    report.exitCode(), true, report.mappingPublication());
        }
    }

    private static final class Launch implements AutoCloseable {

        private final CompletableFuture<Process> started = new CompletableFuture<>();
        private final CompletableFuture<Boolean> claimed = new CompletableFuture<>();

        Launch(Callable<Process> starter, Path signalProgram) {
            Thread.ofPlatform().daemon(false).name("codex-launch").start(() -> {
                Process process;
                try {
                    process = starter.call();
                } catch (Throwable exception) {
                    started.completeExceptionally(exception);
                    return;
                }
                started.complete(process);
                if (process != null && !claimed.join()) {
                    new CodexProcess(process, signalProgram).discard();
                }
            });
        }

        Process await(CodexRunControl control) throws InterruptedException, ExecutionException, TimeoutException {
            CompletableFuture.anyOf(control.cancellation(), started).get(control.remainingNanos(), TimeUnit.NANOSECONDS);
            if (!started.isDone()) {
                throw new CancellationException("The Codex launch was abandoned.");
            }
            Process process = started.get();
            claimed.complete(true);
            return process;
        }

        @Override
        public void close() {
            claimed.complete(false);
        }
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

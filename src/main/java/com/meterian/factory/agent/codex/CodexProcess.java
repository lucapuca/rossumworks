package com.meterian.factory.agent.codex;

import com.meterian.factory.agent.codex.CodexRunReport.Status;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

final class CodexProcess {

    private static final long POLL_MILLISECONDS = 15;
    private static final Duration PIPE_GRACE = Duration.ofMillis(300);
    private static final Duration INTERRUPT_GRACE = Duration.ofMillis(600);
    private static final Duration TERMINATE_GRACE = Duration.ofMillis(400);
    private static final Duration KILL_GRACE = Duration.ofMillis(750);
    private static final Duration SIGNAL_LIMIT = Duration.ofMillis(250);

    private final Path signalProgram;
    private final Process process;
    private final Set<ProcessHandle> descendants = new HashSet<>();
    private boolean interrupted;

    CodexProcess(Process process, Path signalProgram) {
        this.process = process;
        this.signalProgram = signalProgram;
    }

    CodexRunReport run(String prompt, Optional<UUID> expected, long deadline, CompletableFuture<Void> cancellation,
                       Function<UUID, Optional<Status>> publish) {
        CodexEvents events = new CodexEvents(expected);
        CompletableFuture<Void> stdout = task(() -> {
            events.read(process.getInputStream());
            return null;
        });
        CompletableFuture<Boolean> stale = task(() -> matchMissingThread(process.getErrorStream(), expected));
        CompletableFuture<Void> stdin = task(() -> {
            try (OutputStream input = process.getOutputStream()) {
                input.write(prompt.getBytes(StandardCharsets.UTF_8));
            }
            return null;
        });
        CompletableFuture<Void> pipes = CompletableFuture.allOf(stdout, stale, stdin);
        boolean published = expected.isPresent();
        Status stop = null;
        long drainDeadline = 0;
        try {
            do {
                trackDescendants();
                interrupted |= Thread.interrupted();
                if (interrupted || cancellation.isDone()) {
                    stop = Status.CANCELLED;
                    break;
                }
                if (deadline - System.nanoTime() <= 0) {
                    stop = Status.TIMED_OUT;
                    break;
                }
                if (!published && events.threadId().isPresent()) {
                    Optional<Status> publicationFailure = publish.apply(events.threadId().orElseThrow());
                    published = true;
                    if (publicationFailure.isPresent()) {
                        stop = publicationFailure.orElseThrow();
                        break;
                    }
                    continue;
                }
                if (!process.isAlive()) {
                    // Check for the final event after seeing pipe completion.
                    if (pipes.isDone() && (published || events.threadId().isEmpty())) {
                        break;
                    }
                    if (drainDeadline == 0) {
                        drainDeadline = System.nanoTime() + PIPE_GRACE.toNanos();
                    } else if (drainDeadline - System.nanoTime() <= 0) {
                        stop = Status.UNSAFE_CLEANUP;
                        break;
                    }
                }
                pause();
            } while (true);

            if (stop == null && (interrupted || cancellation.isDone() || Thread.currentThread().isInterrupted())) {
                stop = Status.CANCELLED;
            }
            if (stop != null) {
                stopProcesses(true, pipes);
                return report(stop, events, OptionalInt.empty(), true);
            }

            int exitCode = process.exitValue();
            boolean knownStale = exitCode == 1 && !events.hasOutput()
                    && !stale.isCompletedExceptionally() && stale.join();
            Status outcome = events.failure().orElseGet(() -> {
                if (exitCode != 0) {
                    return knownStale ? Status.STALE_MAPPING : Status.PROCESS_EXIT;
                }
                if (pipes.isCompletedExceptionally()) {
                    return Status.IO_FAILED;
                }
                return events.completed() ? Status.SUCCESS : Status.INCOMPLETE_OUTPUT;
            });
            boolean stillRunning = !confirmedStopped(pipes);
            if (stillRunning) {
                stopProcesses(false, pipes);
            }
            boolean quarantined = stillRunning || !(knownStale || events.hasTerminal() && exitCode < 128
                    && !pipes.isCompletedExceptionally());
            if (quarantined && outcome == Status.SUCCESS) {
                outcome = Status.UNSAFE_CLEANUP;
            }
            return report(outcome, events, OptionalInt.of(exitCode), quarantined);
        } catch (RuntimeException exception) {
            stopProcesses(true, pipes);
            return report(Status.UNSAFE_CLEANUP, events, OptionalInt.empty(), true);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    void discard() {
        CompletableFuture<Void> output = task(() -> {
            try (InputStream stdout = process.getInputStream()) {
                stdout.transferTo(OutputStream.nullOutputStream());
            }
            return null;
        });
        CompletableFuture<Boolean> errors = task(() -> matchMissingThread(process.getErrorStream(), Optional.empty()));
        CompletableFuture<Void> input = task(() -> {
            process.getOutputStream().close();
            return null;
        });
        stopProcesses(true, CompletableFuture.allOf(output, errors, input));
    }

    private void stopProcesses(boolean interrupt, CompletableFuture<Void> pipes) {
        if (interrupt && process.isAlive()) {
            signal("-INT", process.pid());
            if (waitForStop(pipes, INTERRUPT_GRACE)) {
                return;
            }
        }
        trackDescendants();
        signal("-TERM", -process.pid());
        descendants.forEach(ProcessHandle::destroy);
        if (process.isAlive()) {
            process.toHandle().destroy();
        }
        if (waitForStop(pipes, TERMINATE_GRACE)) {
            return;
        }
        trackDescendants();
        signal("-KILL", -process.pid());
        descendants.forEach(ProcessHandle::destroyForcibly);
        if (process.isAlive()) {
            process.toHandle().destroyForcibly();
        }
        waitForStop(pipes, KILL_GRACE);
    }

    private boolean waitForStop(CompletableFuture<Void> pipes, Duration grace) {
        long deadline = System.nanoTime() + grace.toNanos();
        do {
            trackDescendants();
            if (confirmedStopped(pipes)) {
                return true;
            }
            pause();
        } while (deadline - System.nanoTime() > 0);
        return false;
    }

    private boolean confirmedStopped(CompletableFuture<Void> pipes) {
        return !process.isAlive() && descendants.stream().noneMatch(ProcessHandle::isAlive) && pipes.isDone()
                && signal("-0", -process.pid()) == Signal.ABSENT;
    }

    private void trackDescendants() {
        descendants.removeIf(handle -> !handle.isAlive());
        for (ProcessHandle known : Set.copyOf(descendants)) {
            known.descendants().forEach(descendants::add);
        }
        process.descendants().forEach(descendants::add);
    }

    private Signal signal(String name, long target) {
        Process helper;
        try {
            ProcessBuilder builder = new ProcessBuilder(signalProgram.toString(), name, "--", Long.toString(target));
            builder.environment().clear();
            builder.environment().put("LC_ALL", "C");
            builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            helper = builder.start();
        } catch (IOException exception) {
            return Signal.UNKNOWN;
        }
        try {
            CompletableFuture<Boolean> absent = task(() -> {
                try (InputStream error = helper.getErrorStream()) {
                    return new String(error.readNBytes(512), StandardCharsets.US_ASCII).contains("No such process");
                }
            });
            long deadline = System.nanoTime() + SIGNAL_LIMIT.toNanos();
            int exitCode = helper.onExit().get(SIGNAL_LIMIT.toNanos(), TimeUnit.NANOSECONDS).exitValue();
            if (exitCode == 0) {
                return Signal.DELIVERED;
            }
            return exitCode == 1 && absent.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
                    ? Signal.ABSENT : Signal.UNKNOWN;
        } catch (InterruptedException exception) {
            interrupted = true;
            return Signal.UNKNOWN;
        } catch (ExecutionException | TimeoutException exception) {
            return Signal.UNKNOWN;
        } finally {
            if (helper.isAlive()) {
                helper.toHandle().destroyForcibly();
            }
        }
    }

    private void pause() {
        try {
            Thread.sleep(POLL_MILLISECONDS);
        } catch (InterruptedException exception) {
            interrupted = true;
        }
    }

    private static CodexRunReport report(Status status, CodexEvents events, OptionalInt exitCode, boolean quarantined) {
        return new CodexRunReport(status, events.threadId(), events.usage(), exitCode, quarantined);
    }

    static <Result> CompletableFuture<Result> task(Callable<Result> operation) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return operation.call();
            } catch (Exception exception) {
                throw new CompletionException(exception);
            }
        }, Thread.ofVirtual()::start);
    }

    static boolean matchMissingThread(InputStream stream, Optional<UUID> requestedThread) throws IOException {
        try (InputStream input = new BufferedInputStream(stream)) {
            if (requestedThread.isEmpty()) {
                input.transferTo(OutputStream.nullOutputStream());
                return false;
            }
            byte[] diagnostic = ("Error: thread/resume: thread/resume failed: no rollout found for thread id "
                    + requestedThread.orElseThrow() + " (code -32600)").getBytes(StandardCharsets.US_ASCII);
            int index = 0;
            boolean matched = false;
            int next;
            while ((next = input.read()) != -1) {
                if (next == '\n') {
                    matched |= index == diagnostic.length;
                    index = 0;
                } else if (index >= 0) {
                    index = index < diagnostic.length && next == diagnostic[index] ? index + 1 : -1;
                }
            }
            return matched || index == diagnostic.length;
        }
    }

    private enum Signal { DELIVERED, ABSENT, UNKNOWN }
}

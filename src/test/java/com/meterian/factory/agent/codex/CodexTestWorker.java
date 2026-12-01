package com.meterian.factory.agent.codex;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class CodexTestWorker {

    public static void main(String[] arguments) throws Exception {
        var settings = new CodexRunner.Settings(Path.of(arguments[1]), Path.of(arguments[2]),
                Optional.empty(), Optional.empty());
        Path store = Path.of(arguments[3]);
        UUID logicalId = UUID.fromString(arguments[4]);
        Path workspace = Path.of(arguments[5]);
        if (arguments[0].equals("late-launch")) {
            runLateLaunch(settings, store, logicalId, workspace);
            return;
        }
        var runner = new CodexRunner(settings, store);
        Duration timeout = Duration.ofSeconds(30);
        CodexRunReport report = arguments[0].equals("resume")
                ? runner.resume(logicalId, workspace, "test", timeout)
                : runner.start(logicalId, workspace, "test", timeout);
        System.out.println(report.status());
    }

    private static void runLateLaunch(CodexRunner.Settings settings, Path store, UUID logicalId, Path workspace)
            throws Exception {
        CountDownLatch launchPending = new CountDownLatch(1);
        CompletableFuture<Void> allowStart = new CompletableFuture<>();
        var runner = new CodexRunner(settings, store, System.getenv(), stage -> { }, Path.of("/bin/kill"), builder -> {
            launchPending.countDown();
            allowStart.join();
            Process process = builder.start();
            try {
                String ready = new String(process.getInputStream().readNBytes(6), StandardCharsets.US_ASCII);
                if (!ready.equals("ready\n")) {
                    throw new IOException("The late fixture did not start.");
                }
                return process;
            } catch (IOException exception) {
                process.destroyForcibly();
                throw exception;
            }
        });
        var result = CompletableFuture.supplyAsync(
                () -> runner.start(logicalId, workspace, "test", Duration.ofSeconds(30)), Thread.ofVirtual()::start);
        try {
            if (!launchPending.await(5, TimeUnit.SECONDS) || !runner.cancel(logicalId)) {
                throw new IllegalStateException("Cannot cancel the pending launch.");
            }
            System.out.println(result.get(5, TimeUnit.SECONDS).status());
        } finally {
            allowStart.complete(null);
        }
    }
}

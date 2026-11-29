package com.meterian.factory.agent.codex;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

public final class CodexTestWorker {

    public static void main(String[] arguments) throws Exception {
        var settings = new CodexRunner.Settings(Path.of(arguments[1]), Path.of(arguments[2]),
                Optional.empty(), Optional.empty());
        var runner = new CodexRunner(settings, Path.of(arguments[3]));
        UUID logicalId = UUID.fromString(arguments[4]);
        Path workspace = Path.of(arguments[5]);
        Duration timeout = Duration.ofSeconds(30);
        CodexRunReport report = arguments[0].equals("resume")
                ? runner.resume(logicalId, workspace, "test", timeout)
                : runner.start(logicalId, workspace, "test", timeout);
        System.out.println(report.status());
    }
}

import com.meterian.factory.agent.codex.CodexRunReport;
import com.meterian.factory.agent.codex.CodexRunner;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

class CodexRunnerSmoke {
    public static void main(String[] arguments) throws Exception {
        if (arguments.length != 7) {
            throw new IllegalArgumentException("Use: mode executable home store worktree logical-uuid seconds");
        }
        String mode = arguments[0];
        var settings = new CodexRunner.Settings(Path.of(arguments[1]), Path.of(arguments[2]),
                Optional.empty(), Optional.empty());
        var runner = new CodexRunner(settings, Path.of(arguments[3]));
        Path worktree = Path.of(arguments[4]);
        UUID logicalId = UUID.fromString(arguments[5]);
        long seconds = Long.parseLong(arguments[6]);
        String prompt = new String(System.in.readAllBytes(), StandardCharsets.UTF_8);
        var cancellation = new AtomicReference<Boolean>();
        CodexRunReport report;
        try (var timer = Executors.newSingleThreadScheduledExecutor()) {
            if (mode.equals("cancel")) {
                timer.schedule(() -> cancellation.set(runner.cancel(logicalId)), seconds, TimeUnit.SECONDS);
            }
            Duration timeout = Duration.ofSeconds(mode.equals("timeout") ? seconds : 120);
            report = switch (mode) {
                case "start", "cancel", "timeout" -> runner.start(logicalId, worktree, prompt, timeout);
                case "resume" -> runner.resume(logicalId, worktree, prompt, timeout);
                default -> throw new IllegalArgumentException("Unknown smoke test mode.");
            };
            timer.shutdownNow();
        }
        if (mode.equals("cancel")) {
            System.out.println("Cancellation accepted " + Boolean.TRUE.equals(cancellation.get()));
        }
        System.out.println(report);
    }
}

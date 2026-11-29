package com.meterian.factory.process;

import java.io.IOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/** Ends all processes of a process group: TERM first, then KILL after a grace time. */
public final class ProcessGroup {

    private static final System.Logger LOGGER = System.getLogger(ProcessGroup.class.getName());
    private static final Duration GRACE = Duration.ofSeconds(2);
    private static final long POLL_MILLISECONDS = 50;

    private ProcessGroup() {
    }

    public static void terminate(long groupId) {
        Map<String, String> environment = new HashMap<>(System.getenv());
        ChildEnvironment.removeAnthropicCredentials(environment);
        terminate(groupId, environment);
    }

    /** Gives only the specified environment to the signal command. */
    public static void terminate(long groupId, Map<String, String> environment) {
        signal("-TERM", groupId, environment);
        waitUntilEmpty(groupId, environment);
        if (isAlive(groupId, environment)) {
            signal("-KILL", groupId, environment);
        }
    }

    private static void waitUntilEmpty(long groupId, Map<String, String> environment) {
        long deadline = System.nanoTime() + GRACE.toNanos();
        while (isAlive(groupId, environment) && System.nanoTime() < deadline) {
            try {
                Thread.sleep(POLL_MILLISECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static boolean isAlive(long groupId, Map<String, String> environment) {
        return signal("-0", groupId, environment);
    }

    private static boolean signal(String signal, long groupId, Map<String, String> environment) {
        try {
            ProcessBuilder builder = new ProcessBuilder("kill", signal, "--", "-" + groupId)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD);
            builder.environment().clear();
            builder.environment().putAll(environment);
            Process signaller = builder.start();
            return signaller.waitFor() == 0;
        } catch (IOException exception) {
            LOGGER.log(System.Logger.Level.WARNING, "The signal to the process group failed.", exception);
            return false;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}

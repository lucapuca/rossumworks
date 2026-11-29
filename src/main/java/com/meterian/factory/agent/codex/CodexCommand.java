package com.meterian.factory.agent.codex;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

final class CodexCommand {

    private static final List<String> INHERITED_VARIABLES = List.of("PATH", "LANG", "LC_ALL", "LC_CTYPE");

    private final CodexRunner.Settings settings;
    private final Path codexHome;
    private final Map<String, String> environment;

    CodexCommand(CodexRunner.Settings settings, Path codexHome, Map<String, String> parentEnvironment) {
        this.settings = settings;
        this.codexHome = codexHome;
        Map<String, String> selected = new HashMap<>();
        for (String name : INHERITED_VARIABLES) {
            if (parentEnvironment.containsKey(name)) {
                selected.put(name, parentEnvironment.get(name));
            }
        }
        selected.put("HOME", codexHome.toString());
        selected.put("CODEX_HOME", codexHome.toString());
        environment = Map.copyOf(selected);
    }

    List<String> arguments(Path workspace, Optional<UUID> threadId) {
        List<String> arguments = new ArrayList<>(List.of(settings.executable().toString(), "exec",
                "--cd", workspace.toString(), "--sandbox", "workspace-write",
                "--config", "approval_policy=\"never\"", "--config", "approvals_reviewer=\"user\"",
                "--ignore-user-config", "--ignore-rules", "--json"));
        settings.model().ifPresent(model -> arguments.add("--model=" + model));
        settings.reasoningEffort().ifPresent(effort -> arguments.addAll(List.of("--config",
                "model_reasoning_effort=\"" + effort.name().toLowerCase(Locale.ROOT) + "\"")));
        threadId.ifPresent(id -> arguments.addAll(List.of("resume", id.toString())));
        arguments.add("-");
        return arguments;
    }

    Map<String, String> environment() {
        return environment;
    }

    boolean hasExecutable() {
        Path executable = settings.executable();
        return Files.isRegularFile(executable) && Files.isExecutable(executable);
    }

    Path codexHome() {
        return codexHome;
    }
}

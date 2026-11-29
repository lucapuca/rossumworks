package com.meterian.factory.agent.codex;

import static org.assertj.core.api.Assertions.assertThat;

import com.meterian.factory.agent.codex.CodexSessionStore.Mapping;
import com.meterian.factory.agent.codex.CodexSessionStore.Workspace;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CodexSessionStoreTest {

    @TempDir
    Path temporary;

    @Test
    void concurrentWritersPublishSeparateMappingsAndOnlyOneMappingForTheSameId() throws Exception {
        Path directory = temporary.resolve("sessions");
        CodexSessionStore firstStore = new CodexSessionStore(directory);
        CodexSessionStore secondStore = new CodexSessionStore(directory);
        Workspace workspace = Workspace.of(Files.createDirectory(temporary.resolve("workspace")));
        Path home = Files.createDirectory(temporary.resolve("codex"));
        Mapping first = new Mapping(workspace, home, UUID.randomUUID());
        Mapping second = new Mapping(workspace, home, UUID.randomUUID());
        UUID firstId = UUID.randomUUID();
        UUID secondId = UUID.randomUUID();
        UUID contestedId = UUID.randomUUID();
        CountDownLatch start = new CountDownLatch(1);

        try (var writers = Executors.newVirtualThreadPerTaskExecutor()) {
            var firstWriter = writers.submit(() -> {
                start.await();
                assertThat(firstStore.remember(firstId, first)).isTrue();
                return firstStore.remember(contestedId, first);
            });
            var secondWriter = writers.submit(() -> {
                start.await();
                assertThat(secondStore.remember(secondId, second)).isTrue();
                return secondStore.remember(contestedId, second);
            });
            start.countDown();
            boolean firstWon = firstWriter.get(5, TimeUnit.SECONDS);
            boolean secondWon = secondWriter.get(5, TimeUnit.SECONDS);

            assertThat(firstWon).isNotEqualTo(secondWon);
            assertThat(firstStore.find(contestedId)).contains(firstWon ? first : second);
            assertThat(secondStore.find(firstId)).contains(first);
            assertThat(firstStore.find(secondId)).contains(second);
            try (var files = Files.list(directory)) {
                assertThat(files.count()).isEqualTo(3);
            }
        }
    }
}

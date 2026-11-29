package com.meterian.factory.agent.codex;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.meterian.factory.agent.codex.CodexSessionStore.Mapping;
import com.meterian.factory.agent.codex.CodexSessionStore.Publication;
import com.meterian.factory.agent.codex.CodexSessionStore.Stage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CodexSessionStoreTest {

    @TempDir(factory = CodexTestDirectory.class)
    Path temporary;

    @Test
    void concurrentWritersPublishSeparateMappingsAndOnlyOneMappingForTheSameId() throws Exception {
        Path directory = temporary.resolve("sessions");
        CodexSessionStore firstStore = new CodexSessionStore(directory);
        CodexSessionStore secondStore = new CodexSessionStore(directory);
        CodexDirectory workspace = CodexDirectory.read(Files.createDirectory(temporary.resolve("workspace")));
        CodexDirectory home = CodexDirectory.read(Files.createDirectory(temporary.resolve("codex")));
        Mapping first = new Mapping(workspace, home, UUID.randomUUID());
        Mapping second = new Mapping(workspace, home, UUID.randomUUID());
        UUID firstId = UUID.randomUUID();
        UUID secondId = UUID.randomUUID();
        UUID contestedId = UUID.randomUUID();
        CountDownLatch start = new CountDownLatch(1);

        try (var writers = Executors.newVirtualThreadPerTaskExecutor()) {
            var firstWriter = writers.submit(() -> {
                start.await();
                assertThat(firstStore.remember(firstId, first, () -> false)).isEqualTo(Publication.DURABLE);
                return firstStore.remember(contestedId, first, () -> false) == Publication.DURABLE;
            });
            var secondWriter = writers.submit(() -> {
                start.await();
                assertThat(secondStore.remember(secondId, second, () -> false)).isEqualTo(Publication.DURABLE);
                return secondStore.remember(contestedId, second, () -> false) == Publication.DURABLE;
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
    @Test
    void failsBeforePublishingWhenTheFileCannotBeForced() throws Exception {
        CodexSessionStore store = storeFailingAt(Stage.FORCE_CONTENTS);
        UUID logicalId = UUID.randomUUID();

        assertThatThrownBy(() -> store.remember(logicalId, mapping(), () -> false)).isInstanceOf(IOException.class);
        assertThat(store.find(logicalId)).isEmpty();
    }

    @Test
    void aLinkFailureDoesNotClaimPublicationOrDurability() throws Exception {
        CodexSessionStore store = storeFailingAt(Stage.LINK);
        UUID logicalId = UUID.randomUUID();

        assertThat(store.remember(logicalId, mapping(), () -> false)).isEqualTo(Publication.UNCERTAIN);
        assertThat(store.find(logicalId)).isEmpty();
    }

    @Test
    void reportsUncertainDurabilityWhenDirectorySyncFailsAfterPublication() throws Exception {
        CodexSessionStore store = storeFailingAt(Stage.SYNC_DIRECTORY);
        UUID logicalId = UUID.randomUUID();
        Mapping mapping = mapping();

        assertThat(store.remember(logicalId, mapping, () -> false)).isEqualTo(Publication.UNCERTAIN);
        assertThat(store.find(logicalId)).contains(mapping);
        assertThat(store.remember(logicalId, mapping, () -> false)).isEqualTo(Publication.EXISTS);
    }

    @Test
    void aPrivateTemporaryFileDoesNotUndoAConfirmedMapping() throws Exception {
        CodexSessionStore store = storeFailingAt(Stage.CLEANUP);
        UUID logicalId = UUID.randomUUID();
        Mapping mapping = mapping();

        assertThat(store.remember(logicalId, mapping, () -> false)).isEqualTo(Publication.DURABLE);
        assertThat(store.find(logicalId)).contains(mapping);
        try (var files = Files.list(store.directory().path())) {
            assertThat(files.map(path -> path.getFileName().toString()).anyMatch(name -> name.endsWith(".tmp")))
                    .isTrue();
        }
    }

    private CodexSessionStore storeFailingAt(Stage failure) throws IOException {
        return new CodexSessionStore(temporary.resolve("sessions"), stage -> {
            if (stage == failure) {
                throw new IOException("Injected failure");
            }
        });
    }

    private Mapping mapping() throws IOException {
        return new Mapping(CodexDirectory.read(Files.createDirectory(temporary.resolve("workspace"))),
                CodexDirectory.read(Files.createDirectory(temporary.resolve("codex"))), UUID.randomUUID());
    }

}

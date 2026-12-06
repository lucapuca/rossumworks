package com.meterian.factory.agent.codex;

import com.meterian.factory.agent.codex.CodexRunReport.MappingPublication;
import com.meterian.factory.agent.codex.CodexRunReport.Status;
import com.meterian.factory.agent.codex.CodexSessionStore.Mapping;
import com.meterian.factory.agent.codex.CodexSessionStore.Publication;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

final class CodexPublication {

    private final CodexSessionStore store;
    private final UUID logicalId;
    private final CodexDirectory workspace;
    private final CodexDirectory home;
    private final CodexRunControl control;
    private CompletableFuture<Publication> result = CompletableFuture.completedFuture(Publication.SKIPPED);

    CodexPublication(CodexSessionStore store, UUID logicalId, CodexDirectory workspace, CodexDirectory home,
                     CodexRunControl control) {
        this.store = store;
        this.logicalId = logicalId;
        this.workspace = workspace;
        this.home = home;
        this.control = control;
    }

    void start(UUID threadId) {
        result = CodexProcess.task(() -> {
            try {
                store.revalidate();
                return store.remember(logicalId, new Mapping(workspace, home, threadId), control::commitPublication);
            } catch (IOException | RuntimeException exception) {
                return control.publicationCommitted() ? Publication.UNCERTAIN : Publication.PREPARATION_FAILED;
            }
        });
    }

    Status failureIfDone() {
        return failure(result.getNow(Publication.SKIPPED));
    }

    Publication await() {
        return result.join();
    }

    static Status failure(Publication publication) {
        return switch (publication) {
            case EXISTS -> Status.MAPPING_CONFLICT;
            case UNCERTAIN, PREPARATION_FAILED -> Status.PERSISTENCE_UNCERTAIN;
            case SKIPPED, DURABLE -> null;
        };
    }

    static MappingPublication describe(Publication publication) {
        return switch (publication) {
            case DURABLE -> MappingPublication.PUBLISHED;
            case UNCERTAIN -> MappingPublication.UNCERTAIN;
            case SKIPPED, EXISTS, PREPARATION_FAILED -> MappingPublication.NONE;
        };
    }
}

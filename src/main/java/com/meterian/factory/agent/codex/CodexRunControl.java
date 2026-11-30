package com.meterian.factory.agent.codex;

import com.meterian.factory.agent.codex.CodexRunReport.Status;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongSupplier;

final class CodexRunControl {

    private final long deadline;
    private final LongSupplier nanoTime;
    private final CompletableFuture<Void> cancellation = new CompletableFuture<>();
    private Phase phase = Phase.OPEN;
    private Status stop;

    CodexRunControl(long deadline, LongSupplier nanoTime) {
        this.deadline = deadline;
        this.nanoTime = nanoTime;
    }

    synchronized boolean cancel() {
        if (phase == Phase.FINISHED || stopRequested() != null) {
            return false;
        }
        stop = Status.CANCELLED;
        cancellation.complete(null);
        return true;
    }

    synchronized Status stopRequested() {
        if (phase != Phase.FINISHED && stop == null && remainingNanos() <= 0) {
            stop = Status.TIMED_OUT;
        }
        return stop;
    }

    synchronized boolean commitPublication() {
        if (phase != Phase.OPEN || stopRequested() != null) {
            return false;
        }
        phase = Phase.PUBLICATION_COMMITTED;
        return true;
    }

    synchronized boolean publicationCommitted() {
        return phase == Phase.PUBLICATION_COMMITTED;
    }

    synchronized Status finish() {
        Status result = stopRequested();
        phase = Phase.FINISHED;
        return result;
    }

    CompletableFuture<Void> cancellation() {
        return cancellation;
    }

    long remainingNanos() {
        return deadline - nanoTime.getAsLong();
    }

    private enum Phase { OPEN, PUBLICATION_COMMITTED, FINISHED }
}

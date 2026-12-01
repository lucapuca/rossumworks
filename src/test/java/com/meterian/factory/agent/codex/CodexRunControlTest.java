package com.meterian.factory.agent.codex;

import static org.assertj.core.api.Assertions.assertThat;

import com.meterian.factory.agent.codex.CodexRunReport.Status;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class CodexRunControlTest {

    @Test
    void deadlineBeforeCommitmentPreventsPublication() {
        var clock = new AtomicLong();
        var control = new CodexRunControl(10, clock::get);
        clock.set(10);

        assertThat(control.commitPublication()).isFalse();
        assertThat(control.cancel()).isFalse();
        assertThat(control.finish()).isEqualTo(Status.TIMED_OUT);
    }

    @Test
    void deadlineAfterCommitmentStopsTheTurnWithoutRevokingPublication() {
        var clock = new AtomicLong();
        var control = new CodexRunControl(10, clock::get);
        assertThat(control.commitPublication()).isTrue();
        clock.set(10);

        assertThat(control.stopRequested()).isEqualTo(Status.TIMED_OUT);
        assertThat(control.publicationCommitted()).isTrue();
        assertThat(control.finish()).isEqualTo(Status.TIMED_OUT);
        assertThat(control.cancel()).isFalse();
    }

    @Test
    void aFinishedTurnRejectsCancellationAndKeepsItsOutcomePastTheDeadline() {
        var clock = new AtomicLong();
        var control = new CodexRunControl(10, clock::get);
        assertThat(control.finish()).isNull();
        clock.set(10);

        assertThat(control.stopRequested()).isNull();
        assertThat(control.cancel()).isFalse();
        assertThat(control.commitPublication()).isFalse();
    }
}

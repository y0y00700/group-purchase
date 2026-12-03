package com.example.grouppurchase.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/** 020 C: a full Outbox round continues at once; anything else waits for the unchanged poll delay. */
class OutboxWorkerDrainTests {
    private static int drain(List<Integer> processed, AtomicBoolean stopping) {
        var rounds = new ArrayDeque<>(processed);
        return OutboxConfiguration.OutboxWorker.drainRounds(() -> rounds.isEmpty() ? 0 : rounds.poll(), 50, stopping::get);
    }

    @Test void fullRoundsContinueUntilAPartialRound() {
        assertThat(drain(List.of(50, 50, 50, 7, 50), new AtomicBoolean())).isEqualTo(4);
    }

    @Test void emptyOrPartialFirstRoundRunsOnce() {
        assertThat(drain(List.of(0), new AtomicBoolean())).isEqualTo(1);
        assertThat(drain(List.of(49, 50), new AtomicBoolean())).isEqualTo(1);
    }

    @Test void shutdownStopsContinuationEvenAfterAFullRound() {
        assertThat(drain(List.of(50, 50, 50), new AtomicBoolean(true))).isEqualTo(1);
    }

    @Test void interruptionStopsContinuation() {
        Thread.currentThread().interrupt();
        try {
            assertThat(drain(List.of(50, 50), new AtomicBoolean())).isEqualTo(1);
        } finally {
            Thread.interrupted();
        }
    }
}

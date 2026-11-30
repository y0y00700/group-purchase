package com.example.grouppurchase.saga.domain;

import java.time.Duration;
import java.time.Instant;

/** Business decisions only. Database time and PG facts are supplied by the caller. */
public final class SagaPolicy {
    private SagaPolicy() { }
    public static Instant deadline(Instant openedAt, Instant finalDeadline) {
        Instant window = openedAt.plus(Duration.ofHours(168));
        return window.isBefore(finalDeadline) ? window : finalDeadline;
    }
    public static boolean validApproval(Instant approvedAt, Instant deadline, boolean cancelled, String purchaseStatus) {
        return approvedAt.isBefore(deadline) && !cancelled
                && !purchaseStatus.equals("EXPIRED") && !purchaseStatus.equals("CONFIRMED");
    }
    public static void capacity(int base, int paid, int reserved, int requested) {
        if (paid + requested > base) throw new SagaRejected("PAYMENT_QUANTITY_EXCEEDED");
        if (paid + reserved + requested > base) throw new SagaRejected("PAYMENT_CAPACITY_RESERVED");
    }
    public static final class SagaRejected extends RuntimeException {
        public SagaRejected(String code) { super(code); }
        public int status() { return getMessage().equals("PAYMENT_PROCESSING_DISABLED") ? 503 : 409; }
    }
}

package com.example.payment.application;

import com.example.payment.domain.PaymentCommand;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

public interface PaymentStore {
    record Candidate(UUID businessId, UUID paymentAttemptId, String kind) { }
    record Claim(UUID businessId, UUID paymentAttemptId, UUID claimId, String kind, String key,
            String action, long amount, String currency, UUID approvalOperationId, long retryCount) { }
    record Outcome(String result, UUID operationId, Instant completedAt, String errorCode,
            boolean suspended, boolean transientFailure, String observation) {
        public static Outcome unknown(String code, boolean suspend, boolean retry, String observation) {
            return new Outcome("UNKNOWN",null,null,code,suspend,retry,observation);
        }
    }
    void accept(PaymentCommand command);
    List<Candidate> due();
    Optional<Claim> claim(Candidate candidate, Duration lease);
    boolean save(Claim claim, Outcome outcome);
}

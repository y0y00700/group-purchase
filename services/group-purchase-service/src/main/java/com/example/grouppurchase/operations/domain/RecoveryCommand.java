package com.example.grouppurchase.operations.domain;

import java.time.Instant;
import java.util.*;

/** Values accepted at the operator boundary. Identity and time are recorded by the server. */
public record RecoveryCommand(Action action, Target target, long expectedVersion, String reasonCode,
                              String reason, Evidence evidence) {
    public enum Action { REPROCESS_SOURCE, TERMINATE_SOURCE, RESUME_OUTBOX, RESUME_DLT, RESUME_PAYMENT, RESUME_SAGA, RESUME_NOTIFICATION }
    public record Target(String kind, UUID id, String consumerGroup, String consumerRole, String topic,
                         String topicId, Integer partition, Long offset, Long holdVersion, String paymentKind) { }
    public record Evidence(String kind, String sourceSha256, String producerReference, String producerSha256,
                           String reconciliationReference, String reconciliationSha256,
                           boolean invalidConfirmed, boolean noOmittedEffects, Instant checkedAt) { }
    public boolean source() { return action==Action.REPROCESS_SOURCE || action==Action.TERMINATE_SOURCE; }
    public void validate(String service) {
        if(action==null || target==null || target.id()==null || expectedVersion<1 || reasonCode==null
                || !reasonCode.matches("[A-Z][A-Z0-9_]{0,79}") || reason==null || reason.isBlank() || reason.length()>1000)
            throw new Problem(Problem.Kind.INVALID_INPUT,"INVALID_REQUEST");
        String kind=switch(action) {
            case REPROCESS_SOURCE,TERMINATE_SOURCE -> "SOURCE";
            case RESUME_OUTBOX -> "OUTBOX"; case RESUME_DLT -> "DLT"; case RESUME_PAYMENT -> "PAYMENT";
            case RESUME_SAGA -> "SAGA"; case RESUME_NOTIFICATION -> "NOTIFICATION";
        };
        if(!kind.equals(target.kind()) || (kind.equals("OUTBOX") && service.equals("notification"))
                || (kind.equals("PAYMENT") && !service.equals("payment"))
                || (kind.equals("SAGA") && !service.equals("group-purchase"))
                || (kind.equals("NOTIFICATION") && !service.equals("notification"))) throw new Problem(Problem.Kind.INVALID_INPUT,"INVALID_TARGET_KIND");
        if(kind.equals("PAYMENT") && !Set.of("APPROVAL","REFUND").contains(Objects.toString(target.paymentKind(),""))) throw new Problem(Problem.Kind.INVALID_INPUT,"INVALID_PAYMENT_KIND");
        if(source() && (target.consumerGroup()==null || target.consumerRole()==null || target.topic()==null || target.topicId()==null
                || target.partition()==null || target.partition()<0 || target.offset()==null || target.offset()<0
                || target.offset()==Long.MAX_VALUE || target.holdVersion()==null || target.holdVersion()!=expectedVersion)) throw new Problem(Problem.Kind.INVALID_INPUT,"INVALID_SOURCE_TARGET");
        if(evidence!=null) {
            if(!Set.of("CONTROLLED_TEST_RECORD","PRODUCER_INVALID_RECORD","CAUSE_FIXED").contains(Objects.toString(evidence.kind(),""))
                    || !digest(evidence.sourceSha256()) || !digest(evidence.producerSha256()) || !digest(evidence.reconciliationSha256())
                    || !reference(evidence.producerReference()) || !reference(evidence.reconciliationReference()) || evidence.checkedAt()==null)
                throw new Problem(Problem.Kind.INVALID_INPUT,"INVALID_EVIDENCE");
        }
        if(source() && evidence==null) throw new Problem(Problem.Kind.INVALID_INPUT,"EVIDENCE_REQUIRED");
    }
    /** Termination requires both source provenance and a separate reconciliation assertion. */
    public void requireTerminationEvidence(String actualDigest, boolean unresolvedBusiness, boolean alreadyProcessed) {
        if(evidence==null || !Set.of("CONTROLLED_TEST_RECORD","PRODUCER_INVALID_RECORD").contains(evidence.kind())
                || !evidence.invalidConfirmed() || !evidence.noOmittedEffects() || !actualDigest.equals(evidence.sourceSha256())
                || unresolvedBusiness || alreadyProcessed) throw new Problem(Problem.Kind.CONFLICT,"TERMINATION_NOT_PROVEN");
    }
    private static boolean digest(String s) { return s!=null && s.matches("[0-9a-f]{64}"); }
    private static boolean reference(String s) { return s!=null && !s.isBlank() && s.length()<=512; }
    public static final class Problem extends RuntimeException {
        public enum Kind { INVALID_INPUT, NOT_FOUND, CONFLICT, DEPENDENCY_UNAVAILABLE }
        public final Kind kind; public final String code;
        public Problem(Kind kind,String code) { super(code,null,false,false);this.kind=kind;this.code=code; }
    }
}

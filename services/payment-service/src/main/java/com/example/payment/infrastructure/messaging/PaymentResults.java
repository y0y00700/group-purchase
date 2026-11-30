package com.example.payment.infrastructure.messaging;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** The 015 business payload contract, in addition to the unchanged 011 common envelope. */
public final class PaymentResults {
    private PaymentResults() { }
    public static void validate(JsonNode envelope) {
        boolean refund=envelope.path("messageType").asString().equals("PaymentRefundResultReported");
        JsonNode p=envelope.path("payload"); String result=text(p,"result");
        if(!(refund?Set.of("UNKNOWN","REFUNDED"):Set.of("UNKNOWN","APPROVED","DECLINED","STOPPED_BEFORE_APPROVAL")).contains(result)) invalid();
        boolean stopped=result.equals("STOPPED_BEFORE_APPROVAL"),success=result.equals(refund?"REFUNDED":"APPROVED");
        if(!stopped || !p.path("amount").isNull()) {
            if(!p.path("amount").isIntegralNumber() || !p.path("amount").canConvertToLong() || p.path("amount").longValue()<1 || !"KRW".equals(text(p,"currency"))) invalid();
        } else nil(p,"currency");
        if(refund) uuid(p,"approvalOperationId");
        else if(stopped && p.path("amount").isNull()) {
            nil(p,"approvalDeadline");
        } else time(p,"approvalDeadline");
        if(success || result.equals("DECLINED")) uuid(p,"pgOperationId"); else nil(p,"pgOperationId");
        if(success)time(p,refund?"refundedAt":"approvedAt"); else nil(p,refund?"refundedAt":"approvedAt");
        if(success || stopped)nil(p,"failureCode");
        else if(result.equals("DECLINED")) { if(!"APPROVAL_DECLINED".equals(text(p,"failureCode")))invalid(); }
        else if(!p.path("failureCode").isNull() && !Set.of("PG_TIMEOUT","PG_TRANSPORT","PG_UNAVAILABLE","PG_HTTP_CONTRACT","PG_RESPONSE_MISMATCH","PG_RETRYABLE_FAILURE").contains(text(p,"failureCode")))invalid();
        else if(!p.has("failureCode"))invalid();
    }
    private static String text(JsonNode n,String f) { if(!n.path(f).isString())invalid(); return n.path(f).asString(); }
    private static void time(JsonNode n,String f) {
        String value=text(n,f); if(!value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\\.[0-9]{6}Z"))invalid(); Instant.parse(value);
    }
    private static void uuid(JsonNode n,String f) { String value=text(n,f); if(!UUID.fromString(value).toString().equals(value))invalid(); }
    private static void nil(JsonNode n,String f) { if(!n.has(f) || !n.path(f).isNull())invalid(); }
    private static void invalid() { throw new IllegalArgumentException("Invalid payment result payload"); }
}

package com.example.grouppurchase.saga.interfaces;

import com.example.grouppurchase.inbox.application.*;
import com.example.grouppurchase.saga.application.Payments;

public record PaymentResultHandler(String messageType, Payments payments) implements IncomingMessageHandler {
    @Override public String topic() { return "gp.payment.results.v1"; }
    @Override public void handle(IncomingMessage message) {
        try { payments.result(message); }
        catch(com.example.grouppurchase.saga.domain.PaymentFact.Conflict e) { throw new MessageRejected(e.getMessage()); }
        catch(com.example.grouppurchase.application.RequestFailure.Failure e) { throw new MessageRejected("RESULT_CONTEXT_MISSING"); }
    }
}

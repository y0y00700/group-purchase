package com.example.payment.interfaces;

import com.example.payment.application.PaymentStore;
import com.example.payment.application.inbox.*;
import com.example.payment.domain.PaymentCommand;
import java.math.*;
import java.time.Instant;
import java.time.format.DateTimeFormatterBuilder;

public final class PaymentCommandHandler implements IncomingMessageHandler {
    private final String type;
    private final PaymentStore store;
    public PaymentCommandHandler(String type, PaymentStore store) { this.type=type; this.store=store; }
    public String messageType() { return type; }
    public String topic() { return "gp.payment.commands.v1"; }
    public void handle(IncomingMessage m) {
        try {
            var p=m.payload(); Long amount=null; String currency=null; Instant deadline=null; String reason=null;
            if (!type.equals("PaymentApprovalStopRequested")) {
                Object value=p.get("amount");
                if (!(value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long || value instanceof BigInteger))
                    throw new PaymentCommand.Conflict("INVALID_AMOUNT");
                amount=new BigInteger(value.toString()).longValueExact(); currency=string(p.get("currency"));
            }
            if (type.equals("PaymentApprovalRequested")) {
                String text=string(p.get("approvalDeadline")); deadline=Instant.parse(text);
                if (!new DateTimeFormatterBuilder().appendInstant(6).toFormatter().format(deadline).equals(text))
                    throw new PaymentCommand.Conflict("INVALID_DEADLINE");
            } else reason=string(p.get("reasonCode"));
            store.accept(new PaymentCommand(m.messageId(),type,m.businessId(),m.groupPurchaseId(),m.participationId(),m.refundId(),
                    m.correlationId(),amount,currency,deadline,reason));
        } catch (PaymentCommand.Conflict e) { throw new MessageRejected(e.code()); }
        catch (IllegalArgumentException | ArithmeticException | java.time.DateTimeException e) { throw new MessageRejected("INVALID_PAYMENT_PAYLOAD"); }
    }
    private String string(Object value) {
        if (!(value instanceof String text)) throw new PaymentCommand.Conflict("INVALID_PAYMENT_PAYLOAD");
        return text;
    }
}

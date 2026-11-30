package com.example.payment.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Canonical business inputs. No transport or database dependency. */
public record PaymentCommand(UUID messageId, String type, UUID paymentAttemptId, UUID groupPurchaseId,
        UUID participationId, UUID refundId, UUID correlationId, Long amount, String currency,
        Instant approvalDeadline, String reasonCode) {
    public PaymentCommand {
        Objects.requireNonNull(messageId); Objects.requireNonNull(paymentAttemptId);
        Objects.requireNonNull(groupPurchaseId); Objects.requireNonNull(participationId); Objects.requireNonNull(correlationId);
        if (!Set.of("PaymentApprovalRequested","PaymentApprovalStopRequested","PaymentRefundRequested").contains(type))
            throw new Conflict("INVALID_COMMAND");
        if (!type.equals("PaymentApprovalStopRequested") && (amount == null || amount <= 0 || !"KRW".equals(currency)))
            throw new Conflict("INVALID_AMOUNT_CURRENCY");
        if (type.equals("PaymentApprovalRequested") && (approvalDeadline == null || approvalDeadline.getNano()%1000 != 0))
            throw new Conflict("INVALID_DEADLINE");
        if (type.equals("PaymentRefundRequested") && refundId == null) throw new Conflict("REFUND_ID_REQUIRED");
        if (!type.equals("PaymentRefundRequested") && refundId != null) throw new Conflict("UNEXPECTED_REFUND_ID");
        if (!type.equals("PaymentApprovalRequested") && !Set.of("BUYER_CANCELLED","ROUND_CLOSED","PURCHASE_CONFIRMED","PURCHASE_EXPIRED").contains(reasonCode==null?"":reasonCode))
            throw new Conflict("INVALID_REASON");
    }
    public void match(UUID group, UUID participation, Long existingAmount, String existingCurrency,
            Instant existingDeadline, UUID existingRefund) {
        if (!groupPurchaseId.equals(group) || !participationId.equals(participation)) throw new Conflict("CONTEXT_CONFLICT");
        if (!type.equals("PaymentApprovalStopRequested") && existingAmount != null
                && (!amount.equals(existingAmount) || !currency.equals(existingCurrency))) throw new Conflict("AMOUNT_CONFLICT");
        if (type.equals("PaymentApprovalRequested") && existingDeadline != null && !approvalDeadline.equals(existingDeadline))
            throw new Conflict("DEADLINE_CONFLICT");
        if (type.equals("PaymentRefundRequested") && existingRefund != null && !refundId.equals(existingRefund))
            throw new Conflict("FULL_REFUND_CONFLICT");
    }
    public static final class Conflict extends RuntimeException {
        private final String code;
        public Conflict(String code) { super(code); this.code=code; }
        public String code() { return code; }
    }
}

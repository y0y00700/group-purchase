package com.example.payment.application;

public interface PgGateway {
    PaymentStore.Outcome execute(PaymentStore.Claim claim);
}

package com.example.payment.infrastructure.messaging;

import com.example.payment.infrastructure.outbox.JdbcOutbox.Claim;

public interface OutboxTransport extends AutoCloseable {
    record Ack(int partition, long offset) { }
    Ack send(Claim message) throws Exception;
    @Override default void close() { }
}

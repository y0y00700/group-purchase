package com.example.payment.application.inbox;

/** Called only inside the owning business transaction. True means first committed effect candidate. */
public interface InboxStore {
    boolean register(String role, IncomingRecord record, IncomingMessage message);
}

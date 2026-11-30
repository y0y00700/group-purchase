package com.example.grouppurchase.saga.application;

import com.example.grouppurchase.inbox.application.IncomingMessage;
import java.util.*;

public interface SagaStore {
    // Participation commands already hold the purchase lock and join the same transaction.
    int recruitmentRemaining(UUID purchase);
    void applied(UUID purchase, UUID participation, int quantity);
    void lockRound(UUID purchase);
    void cancel(UUID purchase, UUID participation);
    Receipt request(UUID buyer, UUID participation, String key);
    Map<String,Object> attemptDetail(UUID buyer, UUID attempt);
    Map<String,Object> participationDetail(UUID buyer, UUID participation);
    void result(IncomingMessage message);
    void recover();
    record Receipt(UUID paymentAttemptId, String body, String location) { }
}

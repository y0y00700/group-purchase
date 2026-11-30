package com.example.grouppurchase.saga.application;

import com.example.grouppurchase.inbox.application.IncomingMessage;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

@Service
public class Payments {
    private final SagaStore store;
    public Payments(SagaStore store) { this.store=store; }
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public SagaStore.Receipt request(UUID buyer, UUID participation, String key) { return store.request(buyer,participation,key); }
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Map<String,Object> detail(UUID buyer,UUID attempt) { return store.attemptDetail(buyer,attempt); }
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Map<String,Object> participation(UUID buyer,UUID participation) { return store.participationDetail(buyer,participation); }
    @Transactional(propagation=Propagation.MANDATORY)
    public void result(IncomingMessage message) { store.result(message); }
}

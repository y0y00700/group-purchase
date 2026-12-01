package com.example.notification.application;

import java.time.Duration;
import java.util.function.BooleanSupplier;

public final class RunNotifications {
    private final NotificationStore store;
    private final Receiver receiver;
    private final java.util.function.BiConsumer<NotificationStore.Claim,NotificationStore.Outcome> recorded;
    public RunNotifications(NotificationStore store,Receiver receiver) { this(store,receiver,(c,o)->{}); }
    public RunNotifications(NotificationStore store,Receiver receiver,java.util.function.BiConsumer<NotificationStore.Claim,NotificationStore.Outcome> recorded) {
        this.store=store; this.receiver=receiver;this.recorded=recorded;
    }
    public boolean one(long roundEnd,BooleanSupplier stopping) {
        if(stopping.getAsBoolean() || System.nanoTime()>=roundEnd) return false;
        var optional=store.claim(); if(optional.isEmpty()) return false; var c=optional.orElseThrow();
        long end=Math.min(roundEnd,System.nanoTime()+Duration.ofSeconds(3).toNanos());
        String action=c.action();
        while(!stopping.getAsBoolean() && System.nanoTime()<end) {
            if(!store.start(c,action)) return true;
            var o=receiver.call(c,action,end);
            if(action.equals("POST") && o.code()!=null && o.code().equals("HTTP_NOT_STARTED_BUDGET")) {
                if(!store.postNotSent(c)) return true;
            }
            if(o.state().equals("NOT_FOUND")) {
                // Persist before deciding whether this execution can afford the POST.
                if(!store.nextPost(c)) return true;
                action="POST"; continue;
            }
            if(store.finish(c,o)) recorded.accept(c,o); return true;
        }
        store.finish(c,NotificationStore.Outcome.retry("HTTP_BUDGET_OR_STOP")); return true;
    }
}

package com.example.notification.interfaces;

import com.example.notification.application.NotificationStore;
import com.example.notification.application.inbox.*;
import org.springframework.stereotype.Component;

@Component
public final class NotificationHandler implements IncomingMessageHandler {
    private final NotificationStore store;
    public NotificationHandler(NotificationStore store) { this.store=store; }
    @Override public String messageType() { return "NotificationRequested"; }
    @Override public String topic() { return "gp.notification.requests.v1"; }
    @Override public void handle(IncomingMessage m) { store.accept(NotificationInputs.parse(m)); }
}

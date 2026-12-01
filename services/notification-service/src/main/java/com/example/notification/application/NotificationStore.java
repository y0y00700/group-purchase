package com.example.notification.application;

import com.example.notification.domain.Notification;
import java.time.*;
import java.util.*;

public interface NotificationStore {
    record Claim(UUID id, UUID token, byte[] request, String action, int number) {
        public Claim { request=request.clone(); }
        @Override public byte[] request() { return request.clone(); }
    }
    record Outcome(String state, String code, String receipt) {
        public static Outcome retry(String code) { return new Outcome("RETRY_WAIT",code,null); }
        public static Outcome suspended(String code) { return new Outcome("SUSPENDED",code,null); }
    }
    void accept(Notification n);
    Optional<Claim> claim();
    boolean start(Claim c, String action);
    boolean nextPost(Claim c);
    boolean postNotSent(Claim c);
    boolean finish(Claim c, Outcome o);
}

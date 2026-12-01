package com.example.notification.application;

public interface Receiver {
    /** One HTTP operation, bounded by the shared monotonic execution deadline. */
    NotificationStore.Outcome call(NotificationStore.Claim c, String action, long deadlineNanos);
}

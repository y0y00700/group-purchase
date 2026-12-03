package com.example.notification.infrastructure.messaging;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import org.apache.kafka.common.errors.RetriableException;

public record DeliveryFailure(boolean retryable, String code) {
    public static DeliveryFailure classify(Exception failure) {
        for(Throwable nested=failure;nested!=null;nested=nested.getCause()) {
            if(nested instanceof org.apache.kafka.common.config.ConfigException
                    && "No resolvable bootstrap urls given in bootstrap.servers".equals(nested.getMessage()))
                return new DeliveryFailure(true,"KAFKA_BOOTSTRAP_UNAVAILABLE");
        }
        Throwable cause = failure;
        while (cause instanceof ExecutionException && cause.getCause() != null) cause = cause.getCause();
        boolean retry = cause instanceof RetriableException || cause instanceof java.util.concurrent.TimeoutException
                || cause instanceof InterruptedException;
        return new DeliveryFailure(retry, cause.getClass().getSimpleName());
    }
    /** Previous persisted retry count, saturating before shifts can overflow. */
    public static Duration delay(long previousRetries) {
        long base = previousRetries >= 6 ? 60000 : 1000L << Math.max(0, previousRetries);
        return Duration.ofMillis(ThreadLocalRandom.current().nextLong(base * 80 / 100, base + 1));
    }
}

package com.example.notification;

import com.example.notification.infrastructure.messaging.DeliveryFailure;
import java.util.concurrent.ExecutionException;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.config.ConfigException;
import org.apache.kafka.common.errors.AuthenticationException;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class KafkaPublicationFailureTests {
    @Test void unresolvedBootstrapRemainsRetryableBeforeProducerCreation() {
        var unresolved=new ConfigException("No resolvable bootstrap urls given in bootstrap.servers");
        for(Exception failure:new Exception[]{unresolved,new KafkaException("constructor",unresolved),new ExecutionException(new KafkaException("constructor",unresolved))}) {
            assertThat(DeliveryFailure.classify(failure).retryable()).isTrue();
            assertThat(DeliveryFailure.classify(failure).code()).isEqualTo("KAFKA_BOOTSTRAP_UNAVAILABLE");
        }
    }
    @Test void malformedConfigAndCredentialsRemainPermanent() {
        for(Exception failure:new Exception[]{new ConfigException("Invalid bootstrap port"),
                new KafkaException("constructor",new ConfigException("Invalid bootstrap port")),
                new KafkaException("constructor",new AuthenticationException("invalid credential"))})
            assertThat(DeliveryFailure.classify(failure).retryable()).isFalse();
    }
    @Test void unknownKafkaFailureIsNotSilentlyRetried() {
        assertThat(DeliveryFailure.classify(new KafkaException("unknown")).retryable()).isFalse();
    }
}

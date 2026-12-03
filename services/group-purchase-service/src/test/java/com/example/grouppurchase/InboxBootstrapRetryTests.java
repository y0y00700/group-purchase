package com.example.grouppurchase;

import com.example.grouppurchase.config.InboxSettings;
import com.example.grouppurchase.infrastructure.messaging.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.consumer.OffsetResetStrategy;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.config.ConfigException;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class InboxBootstrapRetryTests {
    private InboxSettings settings() {
        return new InboxSettings(true,"kafka:19092","test","test","test","disabled","topic-id",3,1);
    }
    private void await(java.util.function.BooleanSupplier ready) throws Exception {
        long until=System.nanoTime()+Duration.ofSeconds(6).toNanos();
        while(!ready.getAsBoolean() && System.nanoTime()<until) Thread.sleep(10);
        assertThat(ready.getAsBoolean()).isTrue();
    }
    @Test void unresolvedBootstrapRetriesConsumerAndMetadataThenPollsWithoutRestart() throws Exception {
        var calls=new AtomicInteger(); var metadataCalls=new AtomicInteger(); var polls=new AtomicInteger();
        var mock=new MockConsumer<byte[],byte[]>(OffsetResetStrategy.NONE);
        mock.schedulePollTask(polls::incrementAndGet);
        var loop=new InboxConsumerLoop(settings(),null,null,new SimpleMeterRegistry(),()->{
            if(calls.getAndIncrement()==0) throw new KafkaException("Failed to construct kafka consumer",
                new ConfigException("No resolvable bootstrap urls given in bootstrap.servers"));
            return mock;
        },()->{
            if(metadataCalls.getAndIncrement()==0) throw new KafkaException("Failed to create admin",
                new ConfigException("No resolvable bootstrap urls given in bootstrap.servers"));
            return (consumer,partition)->{throw new AssertionError("No assignment expected");};
        });
        try { loop.start(); await(()->polls.get()>0); assertThat(calls.get()).isEqualTo(2); assertThat(metadataCalls.get()).isEqualTo(2); }
        finally { loop.close(); }
        assertThat(loop.status()).isEqualTo("STOPPED");
    }
    @Test void invalidConfigurationDoesNotRetry() throws Exception {
        var calls=new AtomicInteger();
        var loop=new InboxConsumerLoop(settings(),null,null,new SimpleMeterRegistry(),()->{
            calls.incrementAndGet(); throw new KafkaException("Failed to construct",new ConfigException("Invalid bootstrap port"));
        },()->{throw new AssertionError("Consumer creation should fail first");});
        try { loop.start(); await(()->loop.status().equals("FAILED")); assertThat(calls.get()).isEqualTo(1); }
        finally { loop.close(); }
    }
    @Test void shutdownDuringBootstrapRetryTerminates() throws Exception {
        var loop=new InboxConsumerLoop(settings(),null,null,new SimpleMeterRegistry(),()->{
            throw new KafkaException("Failed to construct",new ConfigException("No resolvable bootstrap urls given in bootstrap.servers"));
        },()->{throw new AssertionError("No broker");});
        loop.start(); await(()->loop.status().equals("KAFKA_UNAVAILABLE")); loop.close();
        assertThat(loop.status()).isEqualTo("STOPPED");
    }
}

package com.example.notification;
import com.example.notification.observation.application.*;
import io.micrometer.prometheusmetrics.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
class ObservationAliasTests {
    @Test void legacyOldestUsesOneSnapshotAndScrapeCannotReadSqlOrTurnFailureIntoZero() {
        var data=new LinkedHashMap<WorkObservation.Key,Double>();
        data.put(new WorkObservation.Key("work.oldest.seconds","NOTIFICATION","READY"),10.0);
        data.put(new WorkObservation.Key("work.oldest.seconds","NOTIFICATION","IN_FLIGHT"),5.0);
        data.put(new WorkObservation.Key("work.oldest.seconds","NOTIFICATION","RETRY_WAIT"),20.0);
        data.put(new WorkObservation.Key("work.oldest.seconds","NOTIFICATION","SUSPENDED"),0.0);
        var calls=new AtomicInteger();WorkObservation reader=new WorkObservation(){
            public Set<Key> keys(){return data.keySet();}
            public Map<Key,Double> readSnapshot(){if(calls.incrementAndGet()>1)throw new IllegalStateException("DB down");return data;}
        };
        var registry=new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        try(var collector=new ObservationCollector(reader,registry,Clock.systemUTC())) {
            assertThat(registry.get("notification.pending.oldest.seconds").gauge().value()).isNaN();
            collector.refresh();assertThat(registry.scrape()).contains("notification_pending_oldest_seconds 20.0");
            assertThat(calls.get()).isEqualTo(1);collector.refresh();
            assertThat(collector.snapshot().success()).isZero();assertThat(registry.scrape()).contains("notification_pending_oldest_seconds 20.0");
            assertThat(calls.get()).isEqualTo(2);
        } finally {registry.close();}
    }
}

package com.example.pgmock.observation.application;

import io.micrometer.core.instrument.*;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;

/** One immutable publication: failed reads preserve every last successful value. */
public class ObservationCollector implements AutoCloseable {
    public record Snapshot(Map<WorkObservation.Key,Double> values,double success,double lastSuccess) {
        public Snapshot { values=Map.copyOf(values); }
    }
    private final WorkObservation reader;private final Clock clock;
    private final io.micrometer.core.instrument.Timer duration;private final Counter failures;
    private volatile Snapshot snapshot=new Snapshot(Map.of(),0,0);
    private final ScheduledExecutorService executor=Executors.newSingleThreadScheduledExecutor(r->new Thread(r,"observation-db"));
    public ObservationCollector(WorkObservation reader,MeterRegistry meters,Clock clock) {
        this.reader=reader;this.clock=clock;
        duration=meters.timer("observation.collection.duration","source","db");failures=meters.counter("observation.collection.failures","source","db");
        Gauge.builder("observation.snapshot.success",this,c->c.snapshot.success()).tag("source","db").register(meters);
        Gauge.builder("observation.snapshot.last.success.timestamp",this,c->c.snapshot.lastSuccess()).tag("source","db").register(meters);
        if(reader.keys().contains(new WorkObservation.Key("work.items","PG_APPROVAL","PENDING"))) {
            for(String state:java.util.List.of("PENDING","RETRYABLE_FAILURE"))
                Gauge.builder("pg.current",this,c->{var view=c.snapshot;return java.util.List.of("PG_APPROVAL","PG_REFUND").stream().mapToDouble(kind->view.values().getOrDefault(new WorkObservation.Key("work.items",kind,state),Double.NaN)).sum();}).tag("status",state).register(meters);
            Gauge.builder("pg.oldest.pending.seconds",this,c->{var view=c.snapshot;return java.util.List.of("PG_APPROVAL","PG_REFUND").stream().mapToDouble(kind->view.values().getOrDefault(new WorkObservation.Key("work.oldest.seconds",kind,"PENDING"),Double.NaN)).max().orElse(Double.NaN);}).register(meters);
        }
        if(reader.keys().contains(new WorkObservation.Key("work.items","DLT","PENDING"))) {
            Gauge.builder("inbox.dlt.pending",this,c->{var view=c.snapshot;return java.util.List.of("PENDING","IN_FLIGHT","RETRY_WAIT","DLT_BLOCKED").stream().mapToDouble(state->view.values().getOrDefault(new WorkObservation.Key("work.items","DLT",state),Double.NaN)).sum();}).register(meters);
            Gauge.builder("inbox.dlt.oldest.seconds",this,c->{var view=c.snapshot;return java.util.List.of("PENDING","IN_FLIGHT","RETRY_WAIT","DLT_BLOCKED").stream().mapToDouble(state->view.values().getOrDefault(new WorkObservation.Key("work.oldest.seconds","DLT",state),Double.NaN)).max().orElse(Double.NaN);}).register(meters);
        }
        for(var key:reader.keys()) {
            if(key.metric().equals("work.items") && key.kind().equals("OPERATIONS"))
                Gauge.builder("operations.requests",this,c->c.snapshot.values().getOrDefault(key,Double.NaN)).tag("status",key.state()).register(meters);
            if(key.metric().equals("work.items") && key.kind().equals("NOTIFICATION"))
                Gauge.builder("notification.deliveries",this,c->c.snapshot.values().getOrDefault(key,Double.NaN)).tag("state",key.state()).register(meters);
        }
        for(var key:reader.keys())Gauge.builder(key.metric(),this,c->c.snapshot.values().getOrDefault(key,Double.NaN))
            .tags("kind",key.kind(),"state",key.state()).register(meters);
    }
    public Snapshot snapshot(){return snapshot;}
    public void start(){executor.scheduleWithFixedDelay(this::refresh,0,15,TimeUnit.SECONDS);}
    public synchronized void refresh() {
        long started=System.nanoTime();
        try {
            Map<WorkObservation.Key,Double> next=reader.readSnapshot();
            if(!next.keySet().equals(reader.keys()))throw new IllegalStateException("Incomplete DB observation");
            snapshot=new Snapshot(next,1,clock.millis()/1000.0);
        } catch(RuntimeException failure) {
            failures.increment();var previous=snapshot;snapshot=new Snapshot(previous.values(),0,previous.lastSuccess());
        } finally {duration.record(System.nanoTime()-started,TimeUnit.NANOSECONDS);}
    }
    public void close(){executor.shutdownNow();try{executor.awaitTermination(4,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}}
}

package com.example.grouppurchase.observation.infrastructure;

import io.micrometer.core.instrument.*;
import java.util.*;
import java.util.concurrent.*;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;

/** Read-only Admin APIs; never joins a consumer group or changes committed offsets. */
public final class KafkaObservationCollector implements AutoCloseable {
    public record Snapshot(double lag,double valid,double unknown,double gap,double connected,double success,double lastSuccess) {}
    private volatile Snapshot snapshot=new Snapshot(Double.NaN,0,3,0,0,0,0);
    private final java.util.function.Supplier<Admin> factory;private volatile Admin admin;private final String group,topic;private final int partitions;
    private final ScheduledExecutorService executor=Executors.newSingleThreadScheduledExecutor(r->new Thread(r,"observation-kafka"));
    public KafkaObservationCollector(java.util.function.Supplier<Admin> factory,String group,String topic,int partitions,MeterRegistry meters) {
        this.factory=factory;this.group=group;this.topic=topic;this.partitions=partitions;
        java.util.function.BiConsumer<String,java.util.function.ToDoubleFunction<Snapshot>> gauge=(name,value)->
            Gauge.builder(name,this,c->value.applyAsDouble(c.snapshot)).tags("group",group,"topic",topic).register(meters);
        gauge.accept("messaging.consumer.lag",Snapshot::lag);gauge.accept("messaging.consumer.valid",Snapshot::valid);
        gauge.accept("messaging.consumer.unknown.partitions",Snapshot::unknown);gauge.accept("messaging.consumer.gap.partitions",Snapshot::gap);
        gauge.accept("messaging.kafka.connected",Snapshot::connected);
        Gauge.builder("observation.snapshot.success",this,c->c.snapshot.success()).tag("source","kafka").register(meters);
        Gauge.builder("observation.snapshot.last.success.timestamp",this,c->c.snapshot.lastSuccess()).tag("source","kafka").register(meters);
    }
    public Snapshot snapshot(){return snapshot;}
    public void start(){executor.scheduleWithFixedDelay(this::collect,0,15,TimeUnit.SECONDS);}
    private static <T>T await(org.apache.kafka.common.KafkaFuture<T> value,long end)throws Exception {
        return value.get(Math.max(1,end-System.nanoTime()),TimeUnit.NANOSECONDS);
    }
    public synchronized void collect() {
         long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
         try {
             if(admin==null)admin=factory.get();
             var described=await(admin.describeTopics(List.of(topic),new DescribeTopicsOptions().timeoutMs(2800)).allTopicNames(),end).get(topic);
             if(described.partitions().size()!=partitions)throw new IllegalStateException("Unexpected partition count");
             var earliest=new HashMap<TopicPartition,OffsetSpec>();var latest=new HashMap<TopicPartition,OffsetSpec>();
             for(var p:described.partitions()){var key=new TopicPartition(topic,p.partition());earliest.put(key,OffsetSpec.earliest());latest.put(key,OffsetSpec.latest());}
             var committedFuture=admin.listConsumerGroupOffsets(group,new ListConsumerGroupOffsetsOptions().timeoutMs(2500)).partitionsToOffsetAndMetadata();
             var firstFuture=admin.listOffsets(earliest,new ListOffsetsOptions().timeoutMs(2500)).all();
             var lastFuture=admin.listOffsets(latest,new ListOffsetsOptions().timeoutMs(2500)).all();
             var committed=await(committedFuture,end);var first=await(firstFuture,end);var last=await(lastFuture,end);
             snapshot=measure(earliest.keySet(),committed,first,last,System.currentTimeMillis()/1000.0);
         }catch(Exception e){if(e instanceof InterruptedException)Thread.currentThread().interrupt();var p=snapshot;snapshot=new Snapshot(p.lag(),0,p.unknown(),p.gap(),0,0,p.lastSuccess());}
    }
    public static Snapshot measure(Set<TopicPartition> expected,Map<TopicPartition,OffsetAndMetadata> committed,
            Map<TopicPartition,ListOffsetsResult.ListOffsetsResultInfo> first,Map<TopicPartition,ListOffsetsResult.ListOffsetsResultInfo> last,double now) {
        long lag=0;int unknown=0,gap=0;
        for(var p:expected) {
            var c=committed.get(p);var start=first.get(p);var end=last.get(p);
            if(c==null || start==null || end==null){unknown++;continue;}
            if(c.offset()<start.offset() || c.offset()>end.offset()){gap++;continue;}
            lag=Math.addExact(lag,end.offset()-c.offset());
        }
        boolean valid=unknown==0 && gap==0 && !expected.isEmpty();
        return new Snapshot(valid?lag:Double.NaN,valid?1:0,unknown,gap,1,1,now);
    }
    public void close(){executor.shutdownNow();if(admin!=null)admin.close(java.time.Duration.ofSeconds(1));}
}

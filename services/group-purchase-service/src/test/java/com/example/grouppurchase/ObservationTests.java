package com.example.grouppurchase;
import com.example.grouppurchase.observation.application.*;
import com.example.grouppurchase.observation.infrastructure.KafkaObservationCollector;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.*;
import java.util.*;
import org.apache.kafka.clients.admin.ListOffsetsResult.ListOffsetsResultInfo;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
class ObservationTests {
    @Test void startupUnknownThenSuccessZeroThenFailurePreservesLastAtomicSnapshot() {
        var key=new WorkObservation.Key("work.items","OUTBOX","READY");
        var data=new java.util.concurrent.atomic.AtomicReference<Map<WorkObservation.Key,Double>>(Map.of(key,0.0));
        WorkObservation reader=new WorkObservation(){public Set<Key> keys(){return Set.of(key);}public Map<Key,Double> readSnapshot(){return Objects.requireNonNull(data.get());}};
        var registry=new SimpleMeterRegistry();var clock=Clock.fixed(Instant.ofEpochSecond(1000),ZoneOffset.UTC);
        try(var collector=new ObservationCollector(reader,registry,clock)) {
            assertThat(registry.get("work.items").gauge().value()).isNaN();
            assertThat(collector.snapshot().lastSuccess()).isZero();collector.refresh();
            assertThat(registry.get("work.items").gauge().value()).isZero();
            assertThat(collector.snapshot().success()).isEqualTo(1);data.set(Map.of(key,42.0));collector.refresh();
            data.set(null);collector.refresh();assertThat(collector.snapshot().success()).isZero();
            assertThat(collector.snapshot().lastSuccess()).isEqualTo(1000);assertThat(registry.get("work.items").gauge().value()).isEqualTo(42);
            data.set(Map.of());collector.refresh();assertThat(collector.snapshot().values()).containsEntry(key,42.0);
            data.set(Map.of(key,0.0));collector.refresh();assertThat(collector.snapshot().success()).isEqualTo(1);
        }
    }
    ListOffsetsResultInfo offset(long value){return new ListOffsetsResultInfo(value,0,Optional.empty());}
    @Test void committedOffsetsUnknownRetentionGapAndControlRecordDistanceAreNotZero() {
        var a=new TopicPartition("gp.payment.results.v1",0);var b=new TopicPartition("gp.payment.results.v1",1);
        var starts=Map.of(a,offset(3),b,offset(0));var ends=Map.of(a,offset(12),b,offset(0));
        var valid=KafkaObservationCollector.measure(Set.of(a,b),Map.of(a,new OffsetAndMetadata(5),b,new OffsetAndMetadata(0)),starts,ends,1000);
        assertThat(valid.valid()).isEqualTo(1);assertThat(valid.lag()).isEqualTo(7); // offset distance includes numeric control-record gaps
        var missing=KafkaObservationCollector.measure(Set.of(a,b),Map.of(a,new OffsetAndMetadata(12)),starts,ends,1000);
        assertThat(missing.lag()).isNaN();assertThat(missing.unknown()).isEqualTo(1);
        var gap=KafkaObservationCollector.measure(Set.of(a),Map.of(a,new OffsetAndMetadata(2)),starts,ends,1000);
        assertThat(gap.lag()).isNaN();assertThat(gap.gap()).isEqualTo(1);
        var ahead=KafkaObservationCollector.measure(Set.of(a),Map.of(a,new OffsetAndMetadata(13)),starts,ends,1000);
        assertThat(ahead.lag()).isNaN();assertThat(ahead.gap()).isEqualTo(1);
        var partial=KafkaObservationCollector.measure(Set.of(a,b),Map.of(a,new OffsetAndMetadata(12)),Map.of(a,offset(3)),ends,1000);
        assertThat(partial.valid()).isZero();assertThat(partial.lag()).isNaN();
    }
    @Test void oneAdminApiFailurePreservesLastLagAndCannotPublishPartialSuccess()throws Exception {
        var admin=org.mockito.Mockito.mock(org.apache.kafka.clients.admin.Admin.class);
        var described=org.mockito.Mockito.mock(org.apache.kafka.clients.admin.DescribeTopicsResult.class);
        var topic=org.mockito.Mockito.mock(org.apache.kafka.clients.admin.TopicDescription.class);
        var node=new org.apache.kafka.common.Node(1,"broker",9092);
        org.mockito.Mockito.when(topic.partitions()).thenReturn(java.util.stream.IntStream.range(0,3).mapToObj(p->new org.apache.kafka.common.TopicPartitionInfo(p,node,List.of(node),List.of(node))).toList());
        org.mockito.Mockito.when(described.allTopicNames()).thenReturn(org.apache.kafka.common.KafkaFuture.completedFuture(Map.of("topic",topic)));
        org.mockito.Mockito.when(admin.describeTopics(org.mockito.ArgumentMatchers.anyCollection(),org.mockito.ArgumentMatchers.any())).thenReturn(described);
        var groups=org.mockito.Mockito.mock(org.apache.kafka.clients.admin.ListConsumerGroupOffsetsResult.class);
        var commits=new HashMap<TopicPartition,OffsetAndMetadata>();var first=new HashMap<TopicPartition,ListOffsetsResultInfo>();var last=new HashMap<TopicPartition,ListOffsetsResultInfo>();
        for(int p=0;p<3;p++){var key=new TopicPartition("topic",p);commits.put(key,new OffsetAndMetadata(10));first.put(key,offset(0));last.put(key,offset(12));}
        org.mockito.Mockito.when(groups.partitionsToOffsetAndMetadata()).thenReturn(org.apache.kafka.common.KafkaFuture.completedFuture(commits));
        org.mockito.Mockito.when(admin.listConsumerGroupOffsets(org.mockito.ArgumentMatchers.eq("group"),org.mockito.ArgumentMatchers.any())).thenReturn(groups);
        var beginnings=org.mockito.Mockito.mock(org.apache.kafka.clients.admin.ListOffsetsResult.class);
        var endings=org.mockito.Mockito.mock(org.apache.kafka.clients.admin.ListOffsetsResult.class);
        org.mockito.Mockito.when(beginnings.all()).thenReturn(org.apache.kafka.common.KafkaFuture.completedFuture(first));
        org.mockito.Mockito.when(endings.all()).thenReturn(org.apache.kafka.common.KafkaFuture.completedFuture(last));
        org.mockito.Mockito.when(admin.listOffsets(org.mockito.ArgumentMatchers.anyMap(),org.mockito.ArgumentMatchers.any())).thenReturn(beginnings,endings,beginnings,endings);
        try(var collector=new KafkaObservationCollector(()->admin,"group","topic",3,new SimpleMeterRegistry())) {
            collector.collect();var successful=collector.snapshot();assertThat(successful.lag()).isEqualTo(6);assertThat(successful.success()).isEqualTo(1);
            var failed=new org.apache.kafka.common.internals.KafkaFutureImpl<Map<TopicPartition,ListOffsetsResultInfo>>();
            failed.completeExceptionally(new java.util.concurrent.TimeoutException("controlled last-offset failure"));
            org.mockito.Mockito.when(endings.all()).thenReturn(failed);collector.collect();
            assertThat(collector.snapshot().lag()).isEqualTo(6);assertThat(collector.snapshot().success()).isZero();assertThat(collector.snapshot().valid()).isZero();
            assertThat(collector.snapshot().lastSuccess()).isEqualTo(successful.lastSuccess());
            org.mockito.Mockito.verify(admin,org.mockito.Mockito.times(2)).describeTopics(org.mockito.ArgumentMatchers.anyCollection(),org.mockito.ArgumentMatchers.any());
            org.mockito.Mockito.verify(admin,org.mockito.Mockito.times(2)).listConsumerGroupOffsets(org.mockito.ArgumentMatchers.eq("group"),org.mockito.ArgumentMatchers.any());
            org.mockito.Mockito.verify(admin,org.mockito.Mockito.times(4)).listOffsets(org.mockito.ArgumentMatchers.anyMap(),org.mockito.ArgumentMatchers.any());
            org.mockito.Mockito.verifyNoMoreInteractions(admin);
        }
    }
}

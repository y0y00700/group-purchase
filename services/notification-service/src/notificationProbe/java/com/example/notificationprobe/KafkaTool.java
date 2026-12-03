package com.example.notificationprobe;

import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.serialization.*;
import tools.jackson.databind.json.JsonMapper;

final class KafkaTool {
    static final JsonMapper JSON=JsonMapper.builder().build();
    static void print(Object o){System.out.println(JSON.writeValueAsString(o));}
    static void run(String mode,Map<String,String> opts) throws Exception {
        String bootstrap=opts.getOrDefault("bootstrap","localhost:9092"),topic=opts.getOrDefault("topic","gp.notification.requests.v1");
        if(mode.equals("kafka-metadata")) {
            try(var a=Admin.create(Map.of("bootstrap.servers",bootstrap))) {
                var t=a.describeTopics(List.of(topic)).allTopicNames().get(10,TimeUnit.SECONDS).get(topic);
                var resource=new ConfigResource(ConfigResource.Type.TOPIC,topic);var config=a.describeConfigs(List.of(resource)).all().get(10,TimeUnit.SECONDS).get(resource);
                print(Map.of("topicId",t.topicId().toString(),"partitions",t.partitions().size(),"maxBytes",config.get("max.message.bytes").value(),"retentionMs",config.get("retention.ms").value()));
                var queries=new HashMap<TopicPartition,OffsetSpec>();
                for(var p:t.partitions())queries.put(new TopicPartition(topic,p.partition()),OffsetSpec.latest());
                var ends=a.listOffsets(queries).all().get(10,TimeUnit.SECONDS);
                queries.replaceAll((p,s)->OffsetSpec.earliest());
                var starts=a.listOffsets(queries).all().get(10,TimeUnit.SECONDS);
                for(var p:queries.keySet())print(Map.of("partition",p.partition(),"begin",starts.get(p).offset(),"end",ends.get(p).offset()));
                if(opts.containsKey("group")) {
                    var offsets=a.listConsumerGroupOffsets(opts.get("group")).partitionsToOffsetAndMetadata().get(10,TimeUnit.SECONDS);
                    for(var e:offsets.entrySet()) if(e.getKey().topic().equals(topic)) print(Map.of("partition",e.getKey().partition(),"committed",e.getValue().offset()));
                }
            } return;
        }
        if(mode.equals("kafka-send")) {
            try(var p=new KafkaProducer<byte[],byte[]>(Map.of("bootstrap.servers",bootstrap,"acks","all","enable.idempotence",true,"max.block.ms",10000,"request.timeout.ms",5000,"delivery.timeout.ms",15000,"max.request.size",4194304,"key.serializer",ByteArraySerializer.class,"value.serializer",ByteArraySerializer.class))) {
                var ack=p.send(new ProducerRecord<>(topic,Integer.valueOf(opts.getOrDefault("partition","0")),opts.get("key").getBytes(StandardCharsets.UTF_8),Files.readAllBytes(Path.of(opts.get("file"))))).get(20,TimeUnit.SECONDS);
                print(Map.of("partition",ack.partition(),"offset",ack.offset()));
            } return;
        }
        if(mode.equals("kafka-read")) {
            try(var c=new KafkaConsumer<byte[],byte[]>(Map.of("bootstrap.servers",bootstrap,"enable.auto.commit",false,"key.deserializer",ByteArrayDeserializer.class,"value.deserializer",ByteArrayDeserializer.class))) {
                var parts=c.partitionsFor(topic,Duration.ofSeconds(10)).stream().map(p->new TopicPartition(p.topic(),p.partition())).toList();c.assign(parts);c.seekToBeginning(parts);
                var ends=c.endOffsets(parts,Duration.ofSeconds(10));
                long end=System.nanoTime()+Duration.ofSeconds(Long.parseLong(opts.getOrDefault("seconds","10"))).toNanos();
                while(parts.stream().anyMatch(p->c.position(p)<ends.get(p))) {
                    if(System.nanoTime()>=end)throw new IllegalStateException("Incomplete Kafka history read");
                    for(var r:c.poll(Duration.ofMillis(100)))if(r.offset()<ends.get(new TopicPartition(r.topic(),r.partition())))print(Map.of("partition",r.partition(),"offset",r.offset(),"key",Base64.getEncoder().encodeToString(r.key()==null?new byte[0]:r.key()),"value",Base64.getEncoder().encodeToString(r.value())));
                }
            } return;
        }
        throw new IllegalArgumentException(mode);
    }
}

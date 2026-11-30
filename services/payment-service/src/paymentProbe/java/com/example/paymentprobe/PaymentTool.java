package com.example.paymentprobe;

import com.example.payment.infrastructure.messaging.MessageCodec;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.*;

/** Test client, not a buyer API. Sends supplied v1 envelopes or reads original result bytes. */
public class PaymentTool {
    public static void main(String[] args) throws Exception {
        if(args.length<1)throw new IllegalArgumentException("topic-id|send|receive --bootstrap host:port [--file path] [--payment UUID] [--seconds 3]");
        var opts=new HashMap<String,String>(); for(int i=1;i<args.length;i+=2)opts.put(args[i],args[i+1]);
        String bootstrap=opts.getOrDefault("--bootstrap","localhost:9092"),topic=opts.getOrDefault("--topic","gp.payment.commands.v1");
        if(args[0].equals("topic-id")) {
            try(var admin=Admin.create(Map.of("bootstrap.servers",bootstrap))) {
                System.out.println("{\"topicId\":\""+admin.describeTopics(List.of(topic)).allTopicNames().get(15,TimeUnit.SECONDS).get(topic).topicId()+"\"}");
            }
        } else if(args[0].equals("send")) {
            byte[] raw=Files.readAllBytes(Path.of(opts.get("--file"))); var decoded=new MessageCodec().decode(raw);
            String key=decoded.envelope().path("context").path("paymentAttemptId").asString();
            new MessageCodec().receive(raw,topic,key);
            try(var producer=new KafkaProducer<byte[],byte[]>(Map.of("bootstrap.servers",bootstrap,"acks","all",
                    "key.serializer",ByteArraySerializer.class,"value.serializer",ByteArraySerializer.class,"max.block.ms",10000,"delivery.timeout.ms",15000,"request.timeout.ms",5000))) {
                var ack=producer.send(new ProducerRecord<>(topic,key.getBytes(StandardCharsets.UTF_8),raw)).get(20,TimeUnit.SECONDS);
                System.out.println("{\"partition\":"+ack.partition()+",\"offset\":"+ack.offset()+"}");
            }
        } else if(args[0].equals("receive")) {
            topic=opts.getOrDefault("--topic","gp.payment.results.v1");
            try(var consumer=new KafkaConsumer<byte[],byte[]>(Map.of("bootstrap.servers",bootstrap,"enable.auto.commit",false,
                    "key.deserializer",ByteArrayDeserializer.class,"value.deserializer",ByteArrayDeserializer.class))) {
                var partitions=consumer.partitionsFor(topic,Duration.ofSeconds(10)).stream().map(p->new TopicPartition(p.topic(),p.partition())).toList();
                consumer.assign(partitions); consumer.seekToBeginning(partitions);
                long end=System.nanoTime()+Duration.ofSeconds(Long.parseLong(opts.getOrDefault("--seconds","3"))).toNanos();
                while(System.nanoTime()<end) for(var record:consumer.poll(Duration.ofMillis(100))) {
                    String key=new String(record.key(),StandardCharsets.UTF_8);
                    if(!opts.containsKey("--payment") || opts.get("--payment").equals(key)) System.out.println(new String(record.value(),StandardCharsets.UTF_8));
                }
            }
        } else throw new IllegalArgumentException("Unknown command");
    }
}

package com.example.operationsprobe;

import com.example.grouppurchase.operations.infrastructure.OperationsStore;
import com.example.grouppurchase.inbox.infrastructure.*;
import com.example.grouppurchase.inbox.application.*;
import com.example.grouppurchase.infrastructure.messaging.InboxDecoder;
import com.example.grouppurchase.infrastructure.messaging.InboxConsumerLoop;
import com.example.grouppurchase.infrastructure.messaging.InboxMetadata;
import com.example.grouppurchase.operations.infrastructure.RecoverPartition;
import com.example.grouppurchase.config.InboxSettings;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.*;
import java.util.*;
import java.time.Duration;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.common.TopicPartition;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;

/** Isolated executable for real process termination. Never part of the product classpath. */
public final class OperationsCrashProbe {
    public static void main(String[] args)throws Exception {
        UUID request=UUID.fromString(args[0]);String boundary=args[1];Path marker=Path.of(args[2]);
        var ds=new DriverManagerDataSource(System.getenv("PROBE_DB_URL"),System.getenv("PROBE_DB_USER"),System.getenv("PROBE_DB_PASSWORD"));
        var sql=new JdbcTemplate(ds);var tm=new DataSourceTransactionManager(ds);var inbox=new JdbcInbox(sql,tm);var operations=new OperationsStore(sql,tm);
        if(boundary.startsWith("live-")){live(request,boundary.substring(5),marker,sql,tm,inbox);return;}
        var command=operations.command(request);var t=command.target();
        var owner=inbox.read(new JdbcInbox.Key(t.consumerGroup(),t.topic(),t.partition(),t.consumerRole())).orElseThrow();
        var claimed=operations.claim(request,owner.token(),owner);
        if(claimed.isEmpty()){Files.writeString(marker,"WAITING");return;}
        var claim=claimed.get();
        if(boundary.equals("after-claim")){Files.writeString(marker,claim.executionId().toString());Runtime.getRuntime().halt(71);}
        if(!operations.reserve(claim))throw new IllegalStateException("Budget unavailable");
        var handler=new IncomingMessageHandler(){
            public String messageType(){return "PaymentApprovalResultReported";}
            public String topic(){return t.topic();}
            public void handle(IncomingMessage message){
                sql.update("INSERT INTO app.operation_test_effect(id) VALUES (?)",message.businessId());
                if(boundary.equals("before-db-commit"))try{Files.writeString(marker,"UNCOMMITTED");Runtime.getRuntime().halt(72);}catch(Exception e){throw new IllegalStateException(e);}
            }
        };
        var processor=new InboxProcessor(inbox,new InboxDecoder(Map.of(t.topic(),t.topic()),List.of(handler)),new SimpleMeterRegistry());
        operations.applySource(claim,owner,processor);
        Files.writeString(marker,(String)operations.request(request).get("phase"));
        if(boundary.equals("after-db-commit"))Runtime.getRuntime().halt(73);
    }

    private static void live(UUID request,String boundary,Path marker,JdbcTemplate sql,DataSourceTransactionManager tm,JdbcInbox inbox)throws Exception {
        var operations=new OperationsStore(sql,tm){
            @Override public void advance(Claim c,String phase){super.advance(c,phase);if(c.requestId().equals(request) && phase.equals("RESUMED") && boundary.equals("after-resumed"))stop(marker,"RESUMED",78);}
        };
        var target=operations.command(request).target();var partition=new TopicPartition(target.topic(),target.partition());long next=target.offset()+1;
        if(boundary.equals("after-accept"))stop(marker,"PENDING",70);
        String bootstrap=System.getenv("PROBE_BOOTSTRAP");
        var settings=new InboxSettings(true,bootstrap,target.topic(),target.consumerGroup(),target.consumerRole(),"from-origin",target.topicId(),3,1);
        var handler=new IncomingMessageHandler(){
            public String messageType(){return "PaymentApprovalResultReported";}public String topic(){return "gp.payment.results.v1";}
            public void handle(IncomingMessage message){sql.update("INSERT INTO app.operation_test_effect(id) VALUES (?)",message.businessId());}
        };
        var metrics=new SimpleMeterRegistry();var processor=new InboxProcessor(inbox,new InboxDecoder(Map.of(target.topic(),"gp.payment.results.v1"),List.of(handler)),metrics);
        var loop=new InboxConsumerLoop(settings,inbox,processor,metrics,()->{
            var properties=new HashMap<String,Object>(settings.consumerProperties());properties.put("session.timeout.ms",6000);properties.put("heartbeat.interval.ms",2000);
            return new KafkaConsumer<byte[],byte[]>(properties){
                String phase(){return (String)operations.request(request).get("phase");}
                @Override public void commitSync(Map<TopicPartition,OffsetAndMetadata> offsets,Duration timeout){
                    boolean recovery=offsets.containsKey(partition) && offsets.get(partition).offset()==next && phase().equals("DB_APPLIED");
                    if(recovery && boundary.equals("before-offset"))stop(marker,"DB_APPLIED",74);
                    super.commitSync(offsets,timeout);
                    if(recovery && boundary.equals("after-offset"))stop(marker,"DB_APPLIED",75);
                }
                @Override public void seek(TopicPartition p,long offset){
                    if(p.equals(partition) && phase().equals("OFFSET_CONFIRMED") && boundary.equals("before-resume"))stop(marker,"OFFSET_CONFIRMED",76);
                    super.seek(p,offset);
                }
                @Override public void resume(Collection<TopicPartition> partitions){
                    super.resume(partitions);
                    if(partitions.contains(partition) && phase().equals("OFFSET_CONFIRMED") && boundary.equals("after-resume"))stop(marker,"OFFSET_CONFIRMED",77);
                }
            };
        },()->InboxMetadata.kafka(bootstrap));
        loop.operations(new RecoverPartition(operations),operations);loop.start();
        try{
            long end=System.nanoTime()+Duration.ofSeconds(75).toNanos();
            while(System.nanoTime()<end){
                if(boundary.equals("complete") && operations.request(request).get("status").equals("COMPLETED")
                        && sql.queryForObject("SELECT count(*) FROM app.operation_test_effect",Long.class)==Integer.parseInt(System.getenv().getOrDefault("PROBE_EXPECTED_EFFECTS","2"))){Files.writeString(marker,"COMPLETED");return;}
                if(loop.status().equals("FAILED"))throw new IllegalStateException("Consumer stopped");Thread.sleep(50);
            }
            throw new IllegalStateException("Recovery boundary was not reached");
        }finally{loop.close();}
    }
    private static void stop(Path marker,String phase,int code){try{Files.writeString(marker,phase);}catch(Exception e){throw new IllegalStateException(e);}Runtime.getRuntime().halt(code);}
}

package com.example.grouppurchase;

import com.example.grouppurchase.operations.infrastructure.OperationsStore;
import com.example.grouppurchase.operations.domain.RecoveryCommand;
import com.example.grouppurchase.operations.domain.RecoveryCommand.*;
import com.example.grouppurchase.inbox.application.*;
import com.example.grouppurchase.inbox.infrastructure.*;
import com.example.grouppurchase.infrastructure.messaging.InboxDecoder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.testcontainers.kafka.KafkaContainer;
import tools.jackson.databind.json.JsonMapper;

/** Real brokers and replacement JVMs; fixture expiry changes only an isolated execution lease. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(360)
class OperationsKafkaProcessTests {
    PostgresFixture db;KafkaContainer broker;JdbcTemplate sql;JdbcInbox inbox;OperationsStore operations;
    Path output=Path.of(System.getProperty("test.root"),".tmp/018-baseline/kafka-process-"+UUID.randomUUID());
    JsonMapper json=JsonMapper.builder().build();
    @BeforeAll void setup()throws Exception{
        Files.createDirectories(output);db=new PostgresFixture();var ds=new DriverManagerDataSource(db.url(),"group_purchase_app",db.password());
        Flyway.configure().dataSource(ds).schemas("app").defaultSchema("app").locations("filesystem:"+Path.of(System.getProperty("test.root"),"services/group-purchase-service/src/main/resources/db/migration").toString().replace('\\','/')).load().migrate();
        sql=new JdbcTemplate(ds);var tm=new DataSourceTransactionManager(ds);inbox=new JdbcInbox(sql,tm);operations=new OperationsStore(sql,tm);
        sql.execute("CREATE TABLE app.operation_test_effect(id uuid PRIMARY KEY)");
        broker=new KafkaContainer("apache/kafka:4.1.2").withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE","false")
            .withEnv("KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR","1").withEnv("KAFKA_TRANSACTION_STATE_LOG_MIN_ISR","1");broker.start();
    }
    @AfterAll void close()throws Exception{if(broker!=null)broker.stop();if(db!=null)db.close();}
    byte[] envelope(UUID business){return json.writeValueAsBytes(Map.of("schemaVersion",1,"messageType","PaymentApprovalResultReported","messageId",UUID.randomUUID().toString(),"correlationId",business.toString(),"occurredAt","2026-12-01T00:00:00.000000Z","sequence",1,"context",Map.of("groupPurchaseId",business.toString(),"participationId",business.toString(),"paymentAttemptId",business.toString()),"payload",Map.of("state","SUCCESS","amount",100)));}
    Process child(UUID request,String mode,String name)throws Exception{
        var marker=output.resolve(name);var pb=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin",System.getProperty("os.name").startsWith("Windows")?"java.exe":"java").toString(),"-jar",System.getProperty("test.operations-probe"),request.toString(),"live-"+mode,marker.toString());
        pb.environment().putAll(Map.of("PROBE_DB_URL",db.url(),"PROBE_DB_USER","group_purchase_app","PROBE_DB_PASSWORD",db.password(),"PROBE_BOOTSTRAP",broker.getBootstrapServers()));
        pb.environment().put("PROBE_EXPECTED_EFFECTS",name.startsWith("offset-gap")?"3":"2");
        return pb.redirectErrorStream(true).redirectOutput(output.resolve(name+".log").toFile()).start();
    }
    void exited(Process process,int code)throws Exception{try{assertTrue(process.waitFor(90,TimeUnit.SECONDS),"boundary timeout: "+output);assertEquals(code,process.exitValue(),"inspect "+output);}finally{if(process.isAlive())process.destroyForcibly();}}
    Long committed(Admin admin,String group,TopicPartition p)throws Exception{var value=admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get(10,TimeUnit.SECONDS).get(p);return value==null?null:value.offset();}
    @Test void realJvmExitsAtKafkaCommitAndResumeBoundariesContinueFromStoredEvidence()throws Exception{
        verifyBoundaries(List.of("after-accept","before-offset","after-offset","before-resume","after-resume","after-resumed"));
    }
    @Test void realControlRecordOffsetGapDoesNotSkipAnActualBusinessRecord()throws Exception{verifyBoundaries(List.of("offset-gap"));}
    private void verifyBoundaries(List<String> boundaries)throws Exception{
        try(var admin=Admin.create(Map.of("bootstrap.servers",broker.getBootstrapServers()))){
            for(String boundary:boundaries){
                boolean gap=boundary.equals("offset-gap");long sourceOffset=gap?2:0;
                sql.execute("TRUNCATE app.inbox_partition_states,app.inbox_failures,app.inbox_attempts,app.inbox_processed_messages,app.operation_requests,app.operation_test_effect CASCADE");
                String topic="verify.ops."+UUID.randomUUID().toString().replace("-",""),group="operations-crash-"+UUID.randomUUID(),role="operations-crash-role";
                admin.createTopics(List.of(new NewTopic(topic,3,(short)1))).all().get(10,TimeUnit.SECONDS);
                String topicId=admin.describeTopics(List.of(topic)).allTopicNames().get(10,TimeUnit.SECONDS).get(topic).topicId().toString();var partition=new TopicPartition(topic,0);
                UUID business=UUID.randomUUID(),following=UUID.randomUUID(),prior=UUID.randomUUID();
                if(gap)try(var transaction=new KafkaProducer<byte[],byte[]>(Map.of("bootstrap.servers",broker.getBootstrapServers(),"transactional.id","gap-"+UUID.randomUUID(),"key.serializer",ByteArraySerializer.class,"value.serializer",ByteArraySerializer.class))){
                    transaction.initTransactions();transaction.beginTransaction();assertEquals(0,transaction.send(new ProducerRecord<>(topic,0,prior.toString().getBytes(StandardCharsets.UTF_8),envelope(prior))).get().offset());transaction.commitTransaction();
                }
                try(var producer=new KafkaProducer<byte[],byte[]>(Map.of("bootstrap.servers",broker.getBootstrapServers(),"acks","all","key.serializer",ByteArraySerializer.class,"value.serializer",ByteArraySerializer.class))){
                    assertEquals(sourceOffset,producer.send(new ProducerRecord<>(topic,0,business.toString().getBytes(StandardCharsets.UTF_8),envelope(business))).get().offset());
                    assertEquals(sourceOffset+1,producer.send(new ProducerRecord<>(topic,0,following.toString().getBytes(StandardCharsets.UTF_8),envelope(following))).get().offset());
                }
                IncomingRecord raw=null,previous=null;
                try(var reader=new KafkaConsumer<byte[],byte[]>(Map.of("bootstrap.servers",broker.getBootstrapServers(),"group.id","audit-"+UUID.randomUUID(),"enable.auto.commit",false,"key.deserializer",ByteArrayDeserializer.class,"value.deserializer",ByteArrayDeserializer.class))){
                    reader.assign(List.of(partition));reader.seek(partition,0);long until=System.nanoTime()+Duration.ofSeconds(10).toNanos();
                    while(raw==null && System.nanoTime()<until)for(var r:reader.poll(Duration.ofMillis(100))){
                        var wire=new IncomingRecord(topic,topicId,0,r.offset(),r.key(),r.value(),Arrays.stream(r.headers().toArray()).map(h->new IncomingRecord.Header(h.key(),h.value())).toList(),r.timestamp(),r.timestampType().name(),r.leaderEpoch().orElse(null));
                        if(r.offset()==sourceOffset)raw=wire;else if(gap && r.offset()==0)previous=wire;
                        if(gap)assertNotEquals(1,r.offset(),"transaction control record must not appear as business input");
                    }
                }
                assertNotNull(raw);var source=raw;
                var owner=inbox.restorePartition(new JdbcInbox.Key(group,topic,0,role),new JdbcInbox.Range(topicId,3,0,sourceOffset+2,null),true,topicId,3).partition();
                var broken=new IncomingMessageHandler(){public String messageType(){return "PaymentApprovalResultReported";}public String topic(){return "gp.payment.results.v1";}public void handle(IncomingMessage m){if(gap && m.businessId().equals(prior)){sql.update("INSERT INTO app.operation_test_effect(id) VALUES (?)",m.businessId());return;}throw new IllegalStateException("before operator fix");}};
                var processor=new InboxProcessor(inbox,new InboxDecoder(Map.of(topic,"gp.payment.results.v1"),List.of(broken)),new SimpleMeterRegistry());
                if(gap){assertNotNull(previous);assertTrue(processor.process(owner,previous).completed());}
                for(int i=0;i<5;i++){processor.process(owner,source);sql.update("UPDATE app.inbox_partition_states SET retry_at=clock_timestamp()-interval '1s' WHERE state='RETRY_WAIT'");}
                var held=sql.queryForMap("SELECT * FROM app.inbox_partition_states WHERE partition=0");UUID failure=(UUID)held.get("failure_id");long version=((Number)held.get("hold_version")).longValue();
                var evidence=new Evidence("CAUSE_FIXED",operations.sourceDigest(failure),"fixture:real-kafka-producer","a".repeat(64),"fixture:handler-fixed-no-business-effect","b".repeat(64),false,true,Instant.now());
                var command=new RecoveryCommand(Action.REPROCESS_SOURCE,new Target("SOURCE",failure,group,role,topic,topicId,0,sourceOffset,version,null),version,"CAUSE_FIXED","replacement JVM uses corrected handler",evidence);
                UUID request=operations.accept(UUID.randomUUID(),UUID.randomUUID().toString(),command).requestId();
                int code=switch(boundary){case "after-accept"->70;case "before-offset","offset-gap"->74;case "after-offset"->75;case "before-resume"->76;case "after-resume"->77;default->78;};
                exited(child(request,gap?"before-offset":boundary,boundary+"-crash"),code);
                assertEquals(boundary.equals("after-accept")?"PENDING":boundary.equals("after-resumed")?"RESUMED":boundary.contains("resume")?"OFFSET_CONFIRMED":"DB_APPLIED",operations.request(request).get("phase"));
                assertEquals((gap?1:0)+(boundary.equals("after-accept")?0:1),sql.queryForObject("SELECT count(*) FROM app.operation_test_effect",Integer.class));
                Long expectedCommit=boundary.equals("after-accept")?null:gap?1L:boundary.equals("before-offset")?0L:1L;assertEquals(expectedCommit,committed(admin,group,partition));
                sql.update("UPDATE app.operation_executions SET claim_until=clock_timestamp()-interval '1 second' WHERE request_id=? AND ended_at IS NULL",request);
                exited(child(request,"complete",boundary+"-replacement"),0);
                assertEquals("COMPLETED",operations.request(request).get("status"));assertEquals(sourceOffset+1,operations.request(request).get("safe_offset"));
                assertEquals(gap?3:2,sql.queryForObject("SELECT count(*) FROM app.operation_test_effect",Integer.class));assertEquals(gap?3:2,sql.queryForObject("SELECT count(*) FROM app.inbox_processed_messages",Integer.class));assertEquals(sourceOffset+2,committed(admin,group,partition));
                Files.writeString(output.resolve(boundary+".json"),json.writeValueAsString(Map.of("requestId",request,"boundary",boundary,"sourceOffset",sourceOffset,"safeOffset",sourceOffset+1,"followingCommitted",sourceOffset+2,"phase","COMPLETED")));
            }
        }
    }
}

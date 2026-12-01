package com.example.payment;

import com.example.payment.application.*;
import com.example.payment.application.PaymentStore.*;
import com.example.payment.application.inbox.*;
import com.example.payment.config.*;
import com.example.payment.domain.PaymentCommand;
import com.example.payment.infrastructure.*;
import com.example.payment.infrastructure.inbox.*;
import com.example.payment.infrastructure.outbox.*;
import com.example.payment.infrastructure.messaging.*;
import com.example.payment.interfaces.PaymentCommandHandler;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.serialization.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.images.builder.Transferable;
import tools.jackson.databind.json.JsonMapper;

/** Disposable real DBs, Kafka and PG HTTP. No developer secrets, volumes or mock repositories. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(180)
class PaymentIntegrationTests {
    static final String TOPIC="gp.payment.commands.v1", RESULT="gp.payment.results.v1";
    static final Instant DEADLINE=Instant.parse("2090-01-01T00:00:00.000000Z");
    final String api="testapi_"+UUID.randomUUID().toString().replace("-","");
    final String control="testcontrol_"+UUID.randomUUID().toString().replace("-","");
    final JsonMapper json=JsonMapper.builder().build();
    PostgreSQLContainer paymentDb,pgDb;
    KafkaContainer broker;
    ConfigurableApplicationContext pgApp;
    JdbcTemplate sql,pgSql;
    DataSourceTransactionManager tm;
    JdbcPayments store;
    JdbcOutbox outbox;
    JdbcInbox inbox;
    InboxDecoder decoder;
    HttpPgGateway gateway;
    int pgPort;
    Path root=Path.of(System.getProperty("test.root"));
    PostgreSQLContainer database(String name) {
        String password=UUID.randomUUID().toString();
        var db=new PostgreSQLContainer("postgres:18.6-bookworm") {
            protected void configure() { super.configure(); getEnvMap().remove("POSTGRES_PASSWORD"); }
        }.withDatabaseName(name).withUsername("test_app").withPassword(password)
            .withEnv("POSTGRES_PASSWORD_FILE","/run/secrets/password")
            .withCopyToContainer(Transferable.of(password,0600),"/run/secrets/password");
        db.start(); return db;
    }
    DriverManagerDataSource dataSource(PostgreSQLContainer db) {
        return new DriverManagerDataSource(db.getJdbcUrl()+"&connectTimeout=1&socketTimeout=3",db.getUsername(),db.getPassword());
    }
    @BeforeAll void setup() {
        paymentDb=database("payment"); pgDb=database("pg_mock");
        var ds=dataSource(paymentDb); sql=new JdbcTemplate(ds); tm=new DataSourceTransactionManager(ds);
        Flyway.configure().dataSource(ds).schemas("app").locations("filesystem:"+root.resolve("services/payment-service/src/main/resources/db/migration").toString().replace('\\','/')).load().migrate();
        outbox=new JdbcOutbox(sql,tm); store=new JdbcPayments(sql,tm,outbox); inbox=new JdbcInbox(sql,tm);
        decoder=new InboxDecoder(Map.of(TOPIC,TOPIC),List.of(new PaymentCommandHandler("PaymentApprovalRequested",store),
                new PaymentCommandHandler("PaymentApprovalStopRequested",store),new PaymentCommandHandler("PaymentRefundRequested",store)));
        var env=new StandardEnvironment(); env.setActiveProfiles("test");
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        env.getPropertySources().addFirst(new MapPropertySource("isolated",Map.ofEntries(
            Map.entry("spring.config.name","pg-test"),Map.entry("spring.cloud.config.enabled",false),Map.entry("spring.cloud.config.import-check.enabled",false),
            Map.entry("eureka.client.enabled",false),Map.entry("spring.datasource.url",pgDb.getJdbcUrl()),Map.entry("spring.datasource.username",pgDb.getUsername()),
            Map.entry("spring.datasource.password",pgDb.getPassword()),Map.entry("spring.flyway.locations","filesystem:"+root.resolve("infrastructure/pg-mock/src/main/resources/db/migration").toString().replace('\\','/')),
            Map.entry("app.auth.api-credential",api),Map.entry("app.auth.control-credential",control),Map.entry("app.mock-control.enabled",true),
            Map.entry("app.configuration.environment","test"),Map.entry("server.port",0),Map.entry("app.recovery.delay-ms",50))));
        pgApp=new SpringApplicationBuilder(com.example.pgmock.PgMockApplication.class).environment(env).run();
        pgPort=Integer.parseInt(pgApp.getEnvironment().getRequiredProperty("local.server.port")); pgSql=pgApp.getBean(JdbcTemplate.class);
        gateway=new HttpPgGateway("http://127.0.0.1:"+pgPort,api,1000,5000);
        broker=new KafkaContainer("apache/kafka:4.1.2").withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE","false"); broker.start();
    }
    @AfterAll void cleanup() {
        if(broker!=null) broker.stop(); if(pgApp!=null) pgApp.close();
        if(pgDb!=null) pgDb.stop(); if(paymentDb!=null) paymentDb.stop();
    }
    @BeforeEach void clear() {
        sql.execute("TRUNCATE app.payment_attempts,app.payment_refunds,app.payment_operations,app.payment_executions,app.payment_intents,app.outbox_messages,app.outbox_streams,app.outbox_delivery_attempts,app.inbox_processed_messages,app.inbox_partition_states,app.inbox_failures,app.inbox_attempts CASCADE");
    }
    PaymentCommand command(String type,UUID id,UUID refund,long amount) {
        return new PaymentCommand(UUID.randomUUID(),type,id,id,id,refund,id,type.equals("PaymentApprovalStopRequested")?null:amount,
                type.equals("PaymentApprovalStopRequested")?null:"KRW",type.equals("PaymentApprovalRequested")?DEADLINE:null,
                type.equals("PaymentApprovalRequested")?null:"BUYER_CANCELLED");
    }
    PaymentCommand approval(UUID id) { return command("PaymentApprovalRequested",id,null,100); }
    PaymentCommand stop(UUID id) { return command("PaymentApprovalStopRequested",id,null,100); }
    PaymentCommand refund(UUID id,UUID refund) { return command("PaymentRefundRequested",id,refund,100); }
    void accept(PaymentCommand c) { new TransactionTemplate(tm).executeWithoutResult(s->store.accept(c)); }
    Claim claim(UUID business) { return store.claim(store.due().stream().filter(c->c.businessId().equals(business)).findFirst().orElseThrow(),Duration.ofSeconds(60)).orElseThrow(); }
    Outcome run(UUID id) { var c=claim(id); var o=gateway.execute(c); assertTrue(store.save(c,o)); return o; }
    void due(UUID id) { sql.update("UPDATE app.payment_operations SET next_attempt_at=clock_timestamp()-interval '1s' WHERE business_id=?",id); }
    void expire(UUID id) { sql.update("UPDATE app.payment_operations SET claim_until=clock_timestamp()-interval '1s' WHERE business_id=?",id); }
    int count(String table) { return sql.queryForObject("SELECT count(*) FROM app."+table,Integer.class); }
    String result(UUID id) { return sql.queryForObject("SELECT result FROM app.payment_attempts WHERE payment_attempt_id=?",String.class,id); }
    int ledger(UUID id) { return pgSql.queryForObject("SELECT count(*) FROM pg_ledger JOIN pg_operation USING(operation_id) WHERE payment_attempt_id=?",Integer.class,id); }
    void scenario(UUID id,String kind,int processing,int response,String decision,int failures) {
        var body=Map.of("processingDelayMs",processing,"firstResponseDelayMs",response,"approvalDecision",decision,"transientFailures",failures);
        assertEquals(200,http("PUT","/__admin/v1/scenarios/"+kind+"/"+id,json.writeValueAsBytes(body),control).statusCode());
    }
    java.net.http.HttpResponse<byte[]> http(String method,String path,byte[] body,String auth) {
        try {
            return java.net.http.HttpClient.newHttpClient().send(java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:"+pgPort+path))
                .header("Authorization","Bearer "+auth).header("Content-Type","application/json")
                .method(method,body==null?java.net.http.HttpRequest.BodyPublishers.noBody():java.net.http.HttpRequest.BodyPublishers.ofByteArray(body)).build(),java.net.http.HttpResponse.BodyHandlers.ofByteArray());
        } catch(Exception e) { throw new IllegalStateException(e); }
    }
    void await(BooleanSupplier check) throws Exception {
        long end=System.nanoTime()+Duration.ofSeconds(20).toNanos();
        while(System.nanoTime()<end) { if(check.getAsBoolean())return; Thread.sleep(40); } fail("Condition timed out");
    }
    byte[] envelope(PaymentCommand c,long sequence) {
        var n=json.createObjectNode(); n.put("schemaVersion",1).put("messageType",c.type()).put("messageId",c.messageId().toString())
            .put("correlationId",c.correlationId().toString()).put("occurredAt","2026-01-01T00:00:00.000000Z").put("sequence",sequence);
        var context=n.putObject("context"); context.put("groupPurchaseId",c.groupPurchaseId().toString()).put("participationId",c.participationId().toString()).put("paymentAttemptId",c.paymentAttemptId().toString());
        if(c.refundId()!=null)context.put("refundId",c.refundId().toString());
        var p=n.putObject("payload"); if(c.amount()!=null)p.put("amount",c.amount()).put("currency",c.currency());
        if(c.approvalDeadline()!=null)p.put("approvalDeadline",new java.time.format.DateTimeFormatterBuilder().appendInstant(6).toFormatter().format(c.approvalDeadline()));
        if(c.reasonCode()!=null)p.put("reasonCode",c.reasonCode()); p.put("futureOptional","preserved");
        return new MessageCodec().encode(n);
    }
    JdbcInbox.Partition owner(int partition) {
        return inbox.restorePartition(new JdbcInbox.Key("manual",TOPIC,partition,"manual-role"),new JdbcInbox.Range("test-topic-id",3,0,100,null),true,"test-topic-id",3).partition();
    }
    IncomingRecord raw(int p,long offset,PaymentCommand c) {
        return new IncomingRecord(TOPIC,"test-topic-id",p,offset,c.paymentAttemptId().toString().getBytes(StandardCharsets.UTF_8),envelope(c,offset+1),List.of(),0,"CREATE_TIME",0);
    }
    InboxProcessor processor() { return new InboxProcessor(inbox,decoder,new SimpleMeterRegistry()); }

    @Test void duplicateBusinessAndConflictsPreserveCanonicalInputs() {
        UUID id=UUID.randomUUID(); var c=approval(id); accept(c); accept(approval(id));
        assertEquals(1,count("payment_operations")); assertEquals(2,count("payment_intents"));
        assertThrows(PaymentCommand.Conflict.class,()->accept(command(c.type(),id,null,101)));
        assertEquals(100L,sql.queryForObject("SELECT amount FROM app.payment_attempts",Long.class));
        run(id); UUID r=UUID.randomUUID(); accept(refund(id,r)); accept(refund(id,r));
        assertThrows(PaymentCommand.Conflict.class,()->accept(refund(id,UUID.randomUUID())));
        assertEquals(1,count("payment_refunds")); assertEquals("REFUNDED",run(r).result()); assertEquals(2,ledger(id));
    }
    @Test void inboxDuplicatesConflictHaltAndAcceptanceAtomicity() {
        var p=owner(0); UUID id=UUID.randomUUID(); var c=approval(id);
        assertTrue(processor().process(p,raw(0,0,c)).completed());
        var first=raw(0,0,c); var duplicate=new IncomingRecord(TOPIC,"test-topic-id",0,1,first.key(),first.value(),List.of(),0,"CREATE_TIME",0);
        assertTrue(processor().process(p,duplicate).completed()); assertEquals(1,count("payment_intents"));
        assertEquals("HALTED",processor().process(p,raw(0,2,command(c.type(),id,null,999))).state());
        assertEquals(1,count("inbox_processed_messages")); assertEquals(1,count("inbox_failures")); assertEquals(1,count("payment_operations"));
        assertEquals(2L,inbox.read(p.key()).orElseThrow().next());
    }
    @Test void acceptanceFailureRollsBackInboxWorkAndOutbox() {
        sql.execute("ALTER TABLE app.payment_intents ADD CONSTRAINT injected_failure CHECK (reason_code IS NOT NULL)");
        try {
            var p=owner(0); assertFalse(processor().process(p,raw(0,0,approval(UUID.randomUUID()))).completed());
            assertEquals(0,count("inbox_processed_messages")); assertEquals(0,count("payment_attempts")); assertEquals(0,count("payment_operations"));
        } finally { sql.execute("ALTER TABLE app.payment_intents DROP CONSTRAINT injected_failure"); }
    }
    @Test void stopBeforeApprovalAndRepeatedReasonsCannotStartPg() {
        UUID id=UUID.randomUUID(); accept(stop(id)); accept(stop(id)); accept(approval(id));
        assertEquals("STOPPED_BEFORE_APPROVAL",result(id)); assertEquals(0,count("payment_operations"));
        assertEquals(1,count("outbox_messages")); assertEquals(0,ledger(id));
        var n=json.readTree(sql.queryForObject("SELECT envelope FROM app.outbox_messages",byte[].class));
        assertTrue(n.path("payload").path("amount").isNull());
        assertThrows(PaymentCommand.Conflict.class,()->accept(refund(id,UUID.randomUUID())));
    }
    @Test void stopAfterAcceptanceButBeforeClaimBlocksApproval() {
        UUID id=UUID.randomUUID(); accept(approval(id)); accept(stop(id));
        assertTrue(store.due().isEmpty()); assertEquals("STOPPED_BEFORE_APPROVAL",result(id)); assertEquals(0,ledger(id));
    }
    @Test void startRecordedBeforeSendThenStopAnd404RecoversWithSameKey() {
        UUID id=UUID.randomUUID(); accept(approval(id)); var old=claim(id); accept(stop(id));
        assertNull(result(id)); expire(id); var next=claim(id); assertEquals("LOOKUP",next.action()); assertEquals(old.key(),next.key());
        var success=gateway.execute(next); assertEquals("APPROVED",success.result()); assertTrue(store.save(next,success));
        assertFalse(store.save(old,Outcome.unknown("PG_TIMEOUT",false,true,"LATE"))); assertEquals("APPROVED",result(id)); assertEquals(1,ledger(id));
    }
    @Test void definitiveDeclineIsNotTransportFailureAndCannotRefund() {
        UUID id=UUID.randomUUID(); scenario(id,"APPROVAL",0,0,"DECLINE",0); accept(approval(id));
        assertEquals("DECLINED",run(id).result()); assertEquals(0,ledger(id));
        assertThrows(PaymentCommand.Conflict.class,()->accept(refund(id,UUID.randomUUID())));
        assertNull(sql.queryForObject("SELECT approved_at FROM app.payment_attempts",Object.class));
    }
    @Test void pendingReportsUnknownOnceAndPreservesActualPgTimestamp() throws Exception {
        UUID id=UUID.randomUUID(); scenario(id,"APPROVAL",600,0,"APPROVE",0); accept(approval(id));
        assertEquals("UNKNOWN",run(id).result()); due(id); run(id); assertEquals(1,count("outbox_messages"));
        await(()->ledger(id)==1); due(id); assertEquals("APPROVED",run(id).result());
        assertEquals(2,count("outbox_messages"));
        Instant actual=pgSql.queryForObject("SELECT completed_at FROM pg_operation WHERE business_id=?",java.sql.Timestamp.class,id).toInstant();
        assertEquals(actual,sql.queryForObject("SELECT approved_at FROM app.payment_attempts",java.sql.Timestamp.class).toInstant());
        assertTrue(actual.isBefore(DEADLINE));
    }
    @Test void expiredBeforeExternalStartEndsWithoutPgAndTwoWorkersCannotStartIt() throws Exception {
        UUID id=UUID.randomUUID(); accept(approval(id));
        sql.update("UPDATE app.payment_attempts SET approval_deadline=clock_timestamp()-interval '1 microsecond' WHERE payment_attempt_id=?",id);
        var candidate=store.due().getFirst(); var second=new JdbcPayments(sql,tm,outbox);
        try(var pool=Executors.newFixedThreadPool(2)) {
            var first=pool.submit(()->store.claim(candidate,Duration.ofSeconds(60)));
            var other=pool.submit(()->second.claim(candidate,Duration.ofSeconds(60)));
            assertTrue(first.get().isEmpty()); assertTrue(other.get().isEmpty());
        }
        assertEquals("STOPPED_BEFORE_APPROVAL",result(id)); assertEquals(0,ledger(id));
        assertFalse(sql.queryForObject("SELECT external_started FROM app.payment_operations",Boolean.class));
        assertEquals("DEADLINE_BEFORE_START",sql.queryForObject("SELECT last_error_code FROM app.payment_operations",String.class));
        assertEquals(1,count("payment_deadline_decisions"));
        assertEquals(1,count("outbox_messages"));
    }
    @Test void alreadyStartedClaimAfterDeadlineStillLooksUpAndReportsActualLateApproval() {
        UUID id=UUID.randomUUID(); accept(approval(id)); var original=claim(id);
        sql.update("UPDATE app.payment_attempts SET approval_deadline=clock_timestamp()-interval '1 microsecond' WHERE payment_attempt_id=?",id);
        expire(id); var restored=claim(id); assertEquals("LOOKUP",restored.action()); assertEquals(original.key(),restored.key());
        var success=gateway.execute(restored); assertEquals("APPROVED",success.result()); assertTrue(store.save(restored,success));
        assertTrue(success.completedAt().isAfter(sql.queryForObject("SELECT approval_deadline FROM app.payment_attempts",java.sql.Timestamp.class).toInstant()));
        assertFalse(store.save(original,Outcome.unknown("PG_TIMEOUT",false,true,"STALE"))); assertEquals(1,ledger(id));
    }
    @Test void temporaryPgFailurePersistsBudgetAndRepostsSameKey() {
        UUID id=UUID.randomUUID(); scenario(id,"APPROVAL",0,0,"APPROVE",1); accept(approval(id));
        assertEquals("UNKNOWN",run(id).result()); assertEquals(1L,sql.queryForObject("SELECT retry_count FROM app.payment_operations",Long.class));
        assertTrue(store.due().isEmpty()); due(id); assertEquals("APPROVED",run(id).result()); assertEquals(1,ledger(id));
        assertEquals(2,pgSql.queryForObject("SELECT attempt FROM pg_operation WHERE business_id=?",Integer.class,id));
        assertEquals("approval:"+id,pgSql.queryForObject("SELECT idempotency_key FROM pg_operation WHERE business_id=?",String.class,id));
    }
    @Test void refundWaitsForApprovalAndRejectsConflictingLaterApproval() {
        UUID id=UUID.randomUUID(),r=UUID.randomUUID(); accept(refund(id,r));
        assertTrue(store.claim(store.due().getFirst(),Duration.ofSeconds(60)).isEmpty());
        assertThrows(PaymentCommand.Conflict.class,()->accept(command("PaymentApprovalRequested",id,null,101)));
        accept(approval(id)); run(id); assertEquals("REFUNDED",run(r).result()); assertEquals(2,ledger(id));
    }
    @Test void resultAndOutboxRollbackTogetherThenRecover() {
        UUID id=UUID.randomUUID(); accept(approval(id)); var c=claim(id); var o=gateway.execute(c);
        sql.execute("ALTER TABLE app.outbox_messages ADD CONSTRAINT injected_failure CHECK (message_type='never')");
        try { assertThrows(RuntimeException.class,()->store.save(c,o)); }
        finally { sql.execute("ALTER TABLE app.outbox_messages DROP CONSTRAINT injected_failure"); }
        assertNull(result(id)); assertEquals(0,count("outbox_messages")); assertEquals(1,ledger(id));
        expire(id); var next=claim(id); assertTrue(store.save(next,gateway.execute(next))); assertEquals(1,count("outbox_messages"));
        assertFalse(store.save(c,o));
    }
    @Test void twoExecutorsRaceForOneClaimAndExpiredOwnerCannotSave() throws Exception {
        UUID id=UUID.randomUUID(); accept(approval(id)); var candidate=store.due().getFirst();
        var other=new JdbcPayments(sql,tm,outbox); var gate=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(2)) {
            var a=pool.submit(()->{gate.await();return store.claim(candidate,Duration.ofSeconds(60));});
            var b=pool.submit(()->{gate.await();return other.claim(candidate,Duration.ofSeconds(60));}); gate.countDown();
            var claims=List.of(a.get(),b.get()).stream().flatMap(Optional::stream).toList(); assertEquals(1,claims.size());
            var old=claims.getFirst(); var actual=gateway.execute(old); expire(id); assertFalse(store.save(old,actual));
            var newer=other.claim(candidate,Duration.ofSeconds(60)).orElseThrow(); assertTrue(other.save(newer,gateway.execute(newer)));
            assertEquals(1,ledger(id)); assertEquals(1,count("outbox_messages"));
            assertEquals(1,sql.queryForObject("SELECT count(*) FROM app.payment_executions WHERE outcome='EXPIRED'",Integer.class));
        }
    }
    @Test void actualApprovalAndRefundResponseLossRecoversByGetWithoutSecondPost() throws Exception {
        UUID id=UUID.randomUUID(),r=UUID.randomUUID(); Path dir=Files.createTempDirectory("payment-drop-"); Path evidence=dir.resolve("proxy.json");
        var process=new ProcessBuilder("python",root.resolve("scripts/pg-mock-fault-proxy.py").toString(),"--backend","http://127.0.0.1:"+pgPort,
                "--port","0","--approval-id",id.toString(),"--refund-id",r.toString(),"--diagnostics",evidence.toString()).redirectErrorStream(true).redirectOutput(dir.resolve("proxy.log").toFile()).start();
        try {
            await(()->Files.exists(evidence)); int port=json.readTree(Files.readAllBytes(evidence)).path("port").intValue();
            var loss=new HttpPgGateway("http://127.0.0.1:"+port,api,1000,5000);
            accept(approval(id)); var c=claim(id); var lost=loss.execute(c); assertEquals("PG_TRANSPORT",lost.errorCode()); assertTrue(store.save(c,lost));
            assertEquals(1,ledger(id)); due(id); c=claim(id); assertEquals("LOOKUP",c.action()); assertTrue(store.save(c,loss.execute(c))); assertEquals("APPROVED",result(id));
            accept(refund(id,r)); c=claim(r); lost=loss.execute(c); assertEquals("PG_TRANSPORT",lost.errorCode()); assertTrue(store.save(c,lost));
            due(r); c=claim(r); assertTrue(store.save(c,loss.execute(c))); assertEquals(2,ledger(id));
            assertEquals(2,json.readTree(Files.readAllBytes(evidence)).path("drops").size());
            assertEquals(2,pgSql.queryForObject("SELECT sum(attempt)::int FROM pg_operation WHERE payment_attempt_id=?",Integer.class,id));
        } finally { process.destroyForcibly(); process.waitFor(10,TimeUnit.SECONDS); }
    }
    @Test void realKafkaCommandsInboxPgOutboxResultsAndSequence() throws Exception {
        try(var admin=Admin.create(Map.of("bootstrap.servers",broker.getBootstrapServers()))) {
            admin.createTopics(List.of(new NewTopic(TOPIC,3,(short)1),new NewTopic(RESULT,3,(short)1),new NewTopic("gp.payment.commands.dlt.v1",3,(short)1))).all().get();
            String topicId=admin.describeTopics(List.of(TOPIC)).allTopicNames().get().get(TOPIC).topicId().toString();
            var settings=new InboxSettings(true,broker.getBootstrapServers(),TOPIC,"payment-commands-v1","payment-command-handler-v1","from-origin",topicId,3,1);
            try(var loop=new InboxConsumerLoop(settings,inbox,processor(),new SimpleMeterRegistry());
                var producer=new KafkaProducer<byte[],byte[]>(Map.of("bootstrap.servers",broker.getBootstrapServers(),"key.serializer",ByteArraySerializer.class,"value.serializer",ByteArraySerializer.class));
                var consumer=new KafkaConsumer<byte[],byte[]>(Map.of("bootstrap.servers",broker.getBootstrapServers(),"group.id","test-results-"+UUID.randomUUID(),"auto.offset.reset","earliest","key.deserializer",ByteArrayDeserializer.class,"value.deserializer",ByteArrayDeserializer.class));
                var transport=new KafkaOutboxTransport(new OutboxSettings(1000,50,10000,60000,broker.getBootstrapServers(),1000,1000,3000,4000))) {
                loop.start(); UUID id=UUID.randomUUID(),r=UUID.randomUUID(); var c=approval(id); byte[] bytes=envelope(c,1);
                producer.send(new ProducerRecord<>(TOPIC,id.toString().getBytes(StandardCharsets.UTF_8),bytes)).get();
                producer.send(new ProducerRecord<>(TOPIC,id.toString().getBytes(StandardCharsets.UTF_8),bytes)).get();
                await(()->count("payment_operations")==1); run(id);
                producer.send(new ProducerRecord<>(TOPIC,id.toString().getBytes(StandardCharsets.UTF_8),envelope(refund(id,r),2))).get();
                await(()->count("payment_refunds")==1); run(r);
                var publisher=new OutboxPublisher(outbox,transport,Duration.ofSeconds(60)); assertEquals(2,publisher.poll(10,Duration.ofSeconds(10)));
                consumer.subscribe(List.of(RESULT)); var results=new ArrayList<ConsumerRecord<byte[],byte[]>>();
                await(()->{consumer.poll(Duration.ofMillis(100)).forEach(results::add);return results.size()>=2;});
                assertEquals(2,results.size());
                for(int i=0;i<2;i++) {
                    var decoded=new MessageCodec().receive(results.get(i).value(),RESULT,id.toString());
                    PaymentResults.validate(decoded.envelope());
                    assertEquals(i+1,decoded.envelope().path("sequence").longValue());
                    assertEquals(i==0?"APPROVED":"REFUNDED",decoded.envelope().path("payload").path("result").asString());
                    assertArrayEquals(results.get(i).value(),sql.queryForObject("SELECT envelope FROM app.outbox_messages WHERE sequence=?",byte[].class,i+1));
                }
                assertEquals(2,ledger(id)); assertEquals(2,count("inbox_processed_messages"));
            }
        }
    }

    @Test void approvalAndRefundMayHaveTheSameUuidWithoutLosingEitherWork() {
        UUID id=UUID.randomUUID(); accept(approval(id)); run(id); accept(refund(id,id));
        assertEquals(2,count("payment_operations")); assertEquals("REFUNDED",run(id).result()); assertEquals(2,ledger(id));
    }
    @Test void malformedOrMismatchedPgResponseSuspendsWithoutInventingFailure() {
        UUID id=UUID.randomUUID(); accept(approval(id)); var c=claim(id); var success=gateway.execute(c);
        var response=json.readTree(http("GET","/pg/v1/approvals/"+id,null,api).body());
        for(String field:List.of("operationId","kind","paymentAttemptId","amount","currency","acceptedAt","approvedAt")) {
            var altered=(tools.jackson.databind.node.ObjectNode)response.deepCopy(); altered.putNull(field);
            assertTrue(gateway.classify(c,200,json.writeValueAsBytes(altered)).suspended(),field);
        }
        var foreign=(tools.jackson.databind.node.ObjectNode)response.deepCopy(); foreign.put("refundId",UUID.randomUUID().toString());
        assertTrue(gateway.classify(c,200,json.writeValueAsBytes(foreign)).suspended());
        assertTrue(gateway.classify(c,401,new byte[0]).suspended());
        assertTrue(gateway.classify(c,200,"{}".getBytes(StandardCharsets.UTF_8)).suspended());
        var invalid=gateway.classify(c,200,"broken".getBytes(StandardCharsets.UTF_8)); assertTrue(store.save(c,invalid));
        assertEquals("UNKNOWN",result(id)); assertEquals("SUSPENDED",sql.queryForObject("SELECT state FROM app.payment_operations",String.class));
        assertEquals(1,ledger(id)); assertEquals(1,count("outbox_messages")); assertEquals("APPROVED",success.result());
    }
    @Test void twoIndependentAcceptorsConvergeOnOneBusiness() throws Exception {
        UUID id=UUID.randomUUID(); var gate=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(2)) {
            var a=pool.submit(()->{gate.await();accept(approval(id));return 1;});
            var b=pool.submit(()->{gate.await();accept(approval(id));return 1;});gate.countDown();a.get();b.get();
        }
        assertEquals(1,count("payment_attempts")); assertEquals(1,count("payment_operations")); assertEquals(2,count("payment_intents")); run(id); assertEquals(1,ledger(id));
    }
    @Test void actualLateHttpResponseAfterLeaseExpiryCannotOverwriteNewOwner() throws Exception {
        UUID id=UUID.randomUUID(); scenario(id,"APPROVAL",0,1800,"APPROVE",0); accept(approval(id));
        var candidate=store.due().getFirst(); var old=store.claim(candidate,Duration.ofSeconds(1)).orElseThrow();
        try(var executor=Executors.newSingleThreadExecutor()) {
            var delayed=executor.submit(()->gateway.execute(old)); await(()->ledger(id)==1);
            Thread.sleep(1100);
            var other=new JdbcPayments(sql,tm,outbox); var next=other.claim(candidate,Duration.ofSeconds(60)).orElseThrow();
            assertTrue(other.save(next,gateway.execute(next)));
            assertFalse(store.save(old,delayed.get(10,TimeUnit.SECONDS)));
            assertEquals("APPROVED",result(id)); assertEquals(1,ledger(id)); assertEquals(1,count("outbox_messages"));
        }
    }
    @Test void actualStopAndStartRaceHasOnlyStoppedOrApprovedOutcome() throws Exception {
        try(var executor=Executors.newFixedThreadPool(2)) {
            for(int i=0;i<5;i++) {
                UUID id=UUID.randomUUID(); accept(approval(id)); var candidate=store.due().getFirst(); var gate=new CountDownLatch(1);
                var stop=executor.submit(()->{gate.await();accept(stop(id));return true;});
                var start=executor.submit(()->{gate.await();return store.claim(candidate,Duration.ofSeconds(60));});gate.countDown();
                stop.get(); var claim=start.get();
                if(claim.isPresent()) {
                    assertTrue(store.save(claim.get(),gateway.execute(claim.get()))); assertEquals("APPROVED",result(id)); assertEquals(1,ledger(id));
                } else { assertEquals("STOPPED_BEFORE_APPROVAL",result(id)); assertEquals(0,ledger(id)); }
            }
        }
    }

    @Test void operatorResumesApprovalAndRefundAfterRealResponseLossWithOriginalPgKeys() throws Exception {
        UUID id=UUID.randomUUID(),refund=UUID.randomUUID();Path dir=Files.createTempDirectory("operations-payment-eof-");Path proof=dir.resolve("proxy.json");
        var process=new ProcessBuilder(System.getProperty("os.name").startsWith("Windows")?"python":"python3",root.resolve("scripts/pg-mock-fault-proxy.py").toString(),"--backend","http://127.0.0.1:"+pgPort,"--port","0","--approval-id",id.toString(),"--refund-id",refund.toString(),"--diagnostics",proof.toString()).redirectErrorStream(true).redirectOutput(dir.resolve("proxy.log").toFile()).start();
        var operations=new com.example.payment.operations.infrastructure.OperationsStore(sql,tm);
        try{
            await(()->Files.exists(proof));int port=json.readTree(Files.readAllBytes(proof)).path("port").intValue();var loss=new HttpPgGateway("http://127.0.0.1:"+port,api,1000,5000);
            for(String kind:List.of("APPROVAL","REFUND")) {
                UUID business=kind.equals("APPROVAL")?id:refund;accept(kind.equals("APPROVAL")?approval(id):refund(id,refund));
                var claim=claim(business);var lost=loss.execute(claim);assertEquals("PG_TRANSPORT",lost.errorCode());assertTrue(store.save(claim,lost));
                // Explicit isolated suspension after the actual unknown response. Immutable input and external_started stay intact.
                sql.update("UPDATE app.payment_operations SET state='SUSPENDED',last_error_code='VERIFICATION_INTERRUPTED' WHERE business_id=? AND kind=? AND state='READY'",business,kind);
                var before=sql.queryForMap("SELECT * FROM app.payment_operations WHERE business_id=? AND kind=?",business,kind);
                var command=new com.example.payment.operations.domain.RecoveryCommand(com.example.payment.operations.domain.RecoveryCommand.Action.RESUME_PAYMENT,
                    new com.example.payment.operations.domain.RecoveryCommand.Target("PAYMENT",business,null,null,null,null,null,null,null,kind),((Number)before.get("recovery_version")).longValue(),"CAUSE_FIXED","resume original PG lookup",null);
                var accepted=operations.accept(UUID.randomUUID(),UUID.randomUUID().toString(),command);var execution=operations.claim(accepted.requestId(),UUID.randomUUID(),null).orElseThrow();assertTrue(operations.reserve(execution));operations.scheduleWork(execution);
                var after=sql.queryForMap("SELECT * FROM app.payment_operations WHERE business_id=? AND kind=?",business,kind);
                for(String field:List.of("pg_key","external_started","claim_count","retry_count","first_unresolved_at"))assertEquals(before.get(field),after.get(field));
                assertEquals("RETRY_SCHEDULED",operations.request(accepted.requestId()).get("result_code"));
                var next=claim(business);assertEquals("LOOKUP",next.action());assertTrue(store.save(next,loss.execute(next)));
                assertEquals(kind.equals("APPROVAL")?1:2,ledger(id));
            }
            assertEquals(2,pgSql.queryForObject("SELECT sum(attempt)::int FROM pg_operation WHERE payment_attempt_id=?",Integer.class,id));
        }finally{process.destroyForcibly();process.waitFor(10,TimeUnit.SECONDS);}
    }
}

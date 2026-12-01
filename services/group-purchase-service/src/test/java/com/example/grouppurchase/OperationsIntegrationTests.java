package com.example.grouppurchase;

import com.example.grouppurchase.operations.domain.RecoveryCommand;
import com.example.grouppurchase.operations.domain.RecoveryCommand.*;
import com.example.grouppurchase.operations.infrastructure.OperationsStore;
import com.example.grouppurchase.operations.infrastructure.RecoverPartition;
import com.example.grouppurchase.inbox.application.*;
import com.example.grouppurchase.inbox.infrastructure.*;
import com.example.grouppurchase.infrastructure.messaging.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.common.TopicPartition;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.images.builder.Transferable;
import tools.jackson.databind.json.JsonMapper;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(90)
class OperationsIntegrationTests {
    PostgreSQLContainer db;JdbcTemplate sql;JdbcInbox inbox;OperationsStore operations;InboxProcessor processor;
    static final String TOPIC="gp.payment.results.v1",TYPE="PaymentApprovalResultReported",GROUP="operations-test",ROLE="operations-test-role",TOPIC_ID="test-topic-id";
    UUID actor=UUID.randomUUID(),business,message;JdbcInbox.Partition owner;IncomingRecord raw;
    AtomicBoolean broken=new AtomicBoolean();final JsonMapper json=JsonMapper.builder().build();
    @BeforeAll void setup(){
        String password=UUID.randomUUID().toString();
        db=new PostgreSQLContainer("postgres:18.6-bookworm"){protected void configure(){super.configure();getEnvMap().remove("POSTGRES_PASSWORD");}}
            .withDatabaseName("recovery").withUsername("test_app").withPassword(password).withEnv("POSTGRES_PASSWORD_FILE","/run/secrets/password")
            .withCopyToContainer(Transferable.of(password,0600),"/run/secrets/password");db.start();
        var ds=new DriverManagerDataSource(db.getJdbcUrl(),db.getUsername(),password);sql=new JdbcTemplate(ds);var tm=new DataSourceTransactionManager(ds);
        var root=java.nio.file.Path.of(System.getProperty("test.root"));
        Flyway.configure().dataSource(ds).schemas("app").defaultSchema("app").locations("filesystem:"+root.resolve("services/group-purchase-service/src/main/resources/db/migration").toString().replace('\\','/')).load().migrate();
        inbox=new JdbcInbox(sql,tm);operations=new OperationsStore(sql,tm);
        sql.execute("CREATE TABLE app.operation_test_effect(id uuid PRIMARY KEY)");
        var handler=new IncomingMessageHandler(){public String messageType(){return TYPE;}public String topic(){return TOPIC;}
            public void handle(IncomingMessage m){sql.update("INSERT INTO app.operation_test_effect VALUES (?)",m.businessId());if(broken.get())throw new IllegalStateException("injected failure after business write");}};
        processor=new InboxProcessor(inbox,new InboxDecoder(Map.of(TOPIC,TOPIC),List.of(handler)),new SimpleMeterRegistry());
    }
    @AfterAll void close(){if(db!=null)db.stop();}
    @BeforeEach void reset(){
        sql.execute("TRUNCATE app.inbox_partition_states,app.inbox_failures,app.inbox_attempts,app.inbox_processed_messages,app.operation_requests,app.operation_test_effect CASCADE");
        business=UUID.randomUUID();message=UUID.randomUUID();broken.set(false);
        owner=inbox.restorePartition(new JdbcInbox.Key(GROUP,TOPIC,0,ROLE),new JdbcInbox.Range(TOPIC_ID,3,0,100,null),true,TOPIC_ID,3).partition();
        var envelope=new LinkedHashMap<String,Object>();envelope.put("schemaVersion",1);envelope.put("messageType",TYPE);envelope.put("messageId",message);envelope.put("correlationId",business);
        envelope.put("occurredAt","2026-12-01T00:00:00.000000Z");
        var context=new LinkedHashMap<String,Object>();context.put("groupPurchaseId",business);context.put("participationId",business);context.put("paymentAttemptId",business);
        envelope.put("context",context);envelope.put("payload",Map.of("notificationId",business.toString()));envelope.put("sequence",1);
        raw=new IncomingRecord(TOPIC,TOPIC_ID,0,3,business.toString().getBytes(StandardCharsets.UTF_8),json.writeValueAsBytes(envelope),
            List.of(new IncomingRecord.Header("dup",null),new IncomingRecord.Header("dup",new byte[]{0,-1})),123,"CREATE_TIME",7);
    }
    UUID halt(boolean malformed){
        if(malformed)raw=new IncomingRecord(TOPIC,TOPIC_ID,0,3,raw.key(),new byte[]{'{',-1},raw.headers(),123,"CREATE_TIME",7);
        broken.set(!malformed);for(int i=0;i<5;i++){
            processor.process(owner,raw);sql.update("UPDATE app.inbox_partition_states SET retry_at=clock_timestamp()-interval '1 second' WHERE state='RETRY_WAIT'");
            if(inbox.read(owner.key()).orElseThrow().state().equals("HALTED"))break;
        }
        broken.set(false);return sql.queryForObject("SELECT failure_id FROM app.inbox_failures",UUID.class);
    }
    RecoveryCommand command(UUID failure,Action action){
        long version=sql.queryForObject("SELECT hold_version FROM app.inbox_partition_states",Long.class);
        return new RecoveryCommand(action,new Target("SOURCE",failure,GROUP,ROLE,TOPIC,TOPIC_ID,0,3L,version,null),version,"CAUSE_FIXED","cause fixed and source reconciled",evidence(failure));
    }
    Evidence evidence(UUID failure){return new Evidence("CONTROLLED_TEST_RECORD",operations.sourceDigest(failure),"fixture:producer", "a".repeat(64),"fixture:reconciliation","b".repeat(64),true,true,Instant.now());}
    OperationsStore.Claim claim(UUID request){return operations.claim(request,owner.token(),owner).orElseThrow();}
    void apply(OperationsStore.Claim c){assertTrue(operations.reserve(c));operations.applySource(c,owner,processor);}
    long count(String table){return sql.queryForObject("SELECT count(*) FROM app."+table,Long.class);}
    String status(UUID id){return (String)operations.request(id).get("status");}
    void expire(){sql.update("UPDATE app.operation_executions SET claim_until=clock_timestamp()-interval '1 second' WHERE ended_at IS NULL");}
    @Test void sourceRoundTripIncludesHeadersNullsEpochAndDownloadAudit(){
        UUID f=halt(true);assertEquals(InboxBytes.sourceFingerprint(raw),operations.sourceDigest(f));
        assertArrayEquals(raw.value(),operations.source(f).value());assertEquals(2,operations.source(f).headers().size());
        assertNull(operations.source(f).headers().getFirst().value());assertEquals(7,operations.source(f).leaderEpoch());
        operations.download(actor,f);assertEquals(1,count("operation_audit_events"));
        var changed=new IncomingRecord(raw.topic(),raw.topicId(),raw.partition(),raw.offset(),raw.key(),raw.value(),List.of(),raw.timestamp(),raw.timestampType(),raw.leaderEpoch());
        assertNotEquals(InboxBytes.sourceFingerprint(raw),InboxBytes.sourceFingerprint(changed));
    }
    @Test void idempotencyResponseLossConflictAndOpenPartitionSerialization() throws Exception {
        UUID f=halt(true);var c=command(f,Action.TERMINATE_SOURCE);var accepted=operations.accept(actor,"same",c);
        assertEquals(accepted,operations.accept(actor,"same",c));assertEquals(1,count("operation_requests"));
        assertThrows(Problem.class,()->operations.accept(actor,"same",command(f,Action.REPROCESS_SOURCE)));
        assertThrows(Problem.class,()->operations.accept(UUID.randomUUID(),"other",c));
        assertEquals("QUEUED",status(accepted.requestId()));
    }
    @Test void concurrentOperatorsAndDifferentActionsCreateOnlyOneRequest() throws Exception {
        UUID f=halt(true);var start=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);
        try{var futures=new ArrayList<Future<Boolean>>();for(var action:List.of(Action.REPROCESS_SOURCE,Action.TERMINATE_SOURCE))futures.add(pool.submit(()->{start.await();try{operations.accept(UUID.randomUUID(),"race",command(f,action));return true;}catch(Problem|org.springframework.dao.DuplicateKeyException e){return false;}}));
            start.countDown();int successes=0;for(var result:futures)if(result.get())successes++;assertEquals(1,successes);assertEquals(1,count("operation_cycles"));
        }finally{pool.shutdownNow();}
    }
    @Test void normalFiveAttemptsRemainAndRecoveryCommitsOriginalBusinessOnce(){
        UUID f=halt(false);assertEquals(5,sql.queryForObject("SELECT count(*) FROM app.inbox_attempts WHERE operation_request_id IS NULL",Long.class));
        assertEquals(0,count("operation_test_effect"));var accepted=operations.accept(actor,"recover",command(f,Action.REPROCESS_SOURCE));
        var c=claim(accepted.requestId());apply(c);assertEquals(1,count("operation_test_effect"));assertEquals(1,count("inbox_processed_messages"));
        assertEquals("RECOVERING",inbox.read(owner.key()).orElseThrow().state());assertEquals(4,inbox.read(owner.key()).orElseThrow().next());
        operations.applySource(c,owner,processor);assertEquals(1,count("operation_test_effect"));
        assertEquals(5,sql.queryForObject("SELECT count(*) FROM app.inbox_attempts WHERE operation_request_id IS NULL",Long.class));
        assertEquals(1,sql.queryForObject("SELECT count(*) FROM app.inbox_attempts WHERE operation_request_id IS NOT NULL AND outcome='SUCCEEDED'",Long.class));
    }
    @Test void failedRecoveryRollsBackInboxBusinessAndPhaseThenFifthFailureSuspends(){
        UUID f=halt(false);var id=operations.accept(actor,"fail",command(f,Action.REPROCESS_SOURCE)).requestId();broken.set(true);
        for(int i=0;i<5;i++){
            var c=claim(id);assertTrue(operations.reserve(c));assertThrows(IllegalStateException.class,()->operations.applySource(c,owner,processor));operations.fail(c,"HANDLER_FAILED",false);
            sql.update("UPDATE app.operation_cycles SET next_at=clock_timestamp()-interval '1s'");
        }
        assertEquals("SUSPENDED",status(id));assertEquals("PENDING",operations.request(id).get("phase"));assertEquals(0,count("operation_test_effect"));assertEquals(0,count("inbox_processed_messages"));
    }
    @Test void terminationHasSeparateDispositionAndRedeliverySkipsDecoder(){
        UUID f=halt(true);var id=operations.accept(actor,"terminate",command(f,Action.TERMINATE_SOURCE)).requestId();var c=claim(id);apply(c);
        assertEquals(1,count("inbox_source_dispositions"));assertEquals(0,count("inbox_processed_messages"));assertEquals(0,count("operation_test_effect"));
        operations.advance(c,"OFFSET_CONFIRMED");operations.completeSource(c);assertEquals("COMPLETED",status(id));
        assertTrue(processor.process(owner,raw).completed());assertEquals(0,count("inbox_processed_messages"));assertEquals("UNRESOLVED",operations.failure(f).get("recovery_state"));
    }
    @Test void unprovenOrDigestConflictCannotTerminate(){
        UUID f=halt(true);var good=command(f,Action.TERMINATE_SOURCE);var bad=new Evidence("CONTROLLED_TEST_RECORD",operations.sourceDigest(f),"fixture","a".repeat(64),"fixture","b".repeat(64),true,false,Instant.now());
        assertThrows(Problem.class,()->operations.accept(actor,"bad",new RecoveryCommand(good.action(),good.target(),good.expectedVersion(),good.reasonCode(),good.reason(),bad)));
        assertEquals(0,count("operation_requests"));
    }
    @Test void ownerReassignmentPreservesHoldAndWaitsForLeaseExpiryThenFencesOldWriter(){
        UUID f=halt(false);var id=operations.accept(actor,"owner",command(f,Action.REPROCESS_SOURCE)).requestId();var old=claim(id);assertTrue(operations.reserve(old));
        long hold=sql.queryForObject("SELECT hold_version FROM app.inbox_partition_states",Long.class);
        owner=inbox.restorePartition(owner.key(),new JdbcInbox.Range(TOPIC_ID,3,0,100,0L),true,TOPIC_ID,3).partition();
        assertEquals(hold,sql.queryForObject("SELECT hold_version FROM app.inbox_partition_states",Long.class));assertTrue(operations.claim(id,owner.token(),owner).isEmpty());
        assertThrows(Problem.class,()->operations.applySource(old,owner,processor));expire();var current=claim(id);apply(current);assertEquals(1,count("operation_test_effect"));
        assertThrows(Problem.class,()->operations.fail(old,"LATE_FAILURE",false));assertThrows(Problem.class,()->operations.advance(old,"OFFSET_CONFIRMED"));
    }
    @Test void manualConcurrentResumptionCreatesOneNewCycleAndWithdrawPreservesHold() throws Exception {
        UUID f=halt(true);var id=operations.accept(actor,"manual",command(f,Action.TERMINATE_SOURCE)).requestId();
        sql.update("UPDATE app.operation_cycles SET failures=5 WHERE request_id=?",id);assertTrue(operations.claim(id,owner.token(),owner).isEmpty());
        var row=operations.request(id);var input=new OperationsStore.Manual(((Number)row.get("version")).longValue(),1,"fixed",evidence(f));
        var pool=Executors.newFixedThreadPool(2);try{
            var a=pool.submit(()->operations.manual(actor,"resume",id,input,false));var b=pool.submit(()->operations.manual(actor,"resume",id,input,false));assertEquals(a.get(),b.get());
        }finally{pool.shutdownNow();}
        assertEquals(2,count("operation_cycles"));assertEquals(5,sql.queryForObject("SELECT failures FROM app.operation_cycles WHERE number=1",Integer.class));
        sql.update("UPDATE app.operation_cycles SET failures=5 WHERE number=2");operations.claim(id,owner.token(),owner);
        row=operations.request(id);var withdrawal=new OperationsStore.Manual(((Number)row.get("version")).longValue(),2,"withdraw",evidence(f));operations.manual(actor,"withdraw",id,withdrawal,true);
        assertEquals("WITHDRAWN",status(id));assertEquals("HALTED",inbox.read(owner.key()).orElseThrow().state());assertNotNull(operations.accept(actor,"new",command(f,Action.TERMINATE_SOURCE)));
    }
    @Test void dependencyRefundAndUnobservedRestartGapDoNotConsumeRunnableBudget(){
        UUID f=halt(true);var id=operations.accept(actor,"dependency",command(f,Action.TERMINATE_SOURCE)).requestId();var c=claim(id);assertTrue(operations.reserve(c));operations.fail(c,"KAFKA_UNAVAILABLE",true);
        assertEquals("WAITING_DEPENDENCY",status(id));assertEquals(0,sql.queryForObject("SELECT failures FROM app.operation_cycles",Integer.class));
        sql.update("UPDATE app.operation_cycles SET next_at=clock_timestamp()-interval '1s',observed_at=clock_timestamp()-interval '1 hour'");
        c=claim(id);assertTrue(operations.reserve(c));assertTrue(sql.queryForObject("SELECT runnable_ms FROM app.operation_cycles",Long.class)<5000);
    }
    @Test void persistedTakeoverAndRunnableLimitsSuspendWithoutReset(){
        UUID f=halt(true);var id=operations.accept(actor,"budget",command(f,Action.TERMINATE_SOURCE)).requestId();
        sql.update("UPDATE app.operation_cycles SET takeovers=5 WHERE request_id=?",id);assertTrue(operations.claim(id,owner.token(),owner).isEmpty());assertEquals("SUSPENDED",status(id));
        assertEquals(5,sql.queryForObject("SELECT takeovers FROM app.operation_cycles",Integer.class));
    }
    @Test void cursorBindingAndSizesAndListsNeverExposeRawBytes(){
        halt(true);var page=operations.list("partitions",null,null,null,1,null);assertEquals(1,page.items().size());
        assertThrows(Problem.class,()->operations.list("partitions",null,null,null,51,null));
        assertThrows(Problem.class,()->operations.list("partitions",null,null,"invalid",20,null));
        assertFalse(operations.list("work-items","DLT",null,null,20,null).items().getFirst().containsKey("raw_value"));
    }
    @Test void dltReschedulingPreservesBytesAndHistoryAndDoesNotResolveSource(){
        UUID f=halt(true);sql.update("UPDATE app.inbox_failures SET dlt_state='DLT_BLOCKED',dlt_error='TOO_LARGE' WHERE failure_id=?",f);
        long version=sql.queryForObject("SELECT recovery_version FROM app.inbox_failures WHERE failure_id=?",Long.class,f);
        var cmd=new RecoveryCommand(Action.RESUME_DLT,new Target("DLT",f,null,null,null,null,null,null,null,null),version,"CAUSE_FIXED","fixed DLT transport",null);
        var id=operations.accept(actor,"dlt",cmd).requestId();var c=operations.claim(id,UUID.randomUUID(),null).orElseThrow();assertTrue(operations.reserve(c));operations.scheduleWork(c);
        assertEquals("COMPLETED",status(id));assertEquals("RETRY_SCHEDULED",operations.request(id).get("result_code"));assertEquals("PENDING",operations.failure(f).get("dlt_state"));
        assertEquals("HALTED",inbox.read(owner.key()).orElseThrow().state());assertArrayEquals(raw.value(),operations.source(f).value());
        assertThrows(Problem.class,()->operations.accept(actor,"again",cmd));
    }
    @Test void databaseClockAfterLockWaitCannotReviveExpiredClaim() throws Exception {
        UUID f=halt(true);var id=operations.accept(actor,"clock",command(f,Action.TERMINATE_SOURCE)).requestId();var c=claim(id);
        sql.update("UPDATE app.operation_executions SET claim_until=clock_timestamp()+interval '500 milliseconds'");
        var ds=(javax.sql.DataSource)sql.getDataSource();try(var connection=ds.getConnection()){
            connection.setAutoCommit(false);try(var statement=connection.prepareStatement("SELECT * FROM app.inbox_partition_states FOR UPDATE")){statement.executeQuery();}
            var pool=Executors.newSingleThreadExecutor();try{var future=pool.submit(()->assertThrows(Problem.class,()->operations.assertCurrent(c)));Thread.sleep(700);connection.commit();future.get();}finally{pool.shutdownNow();}
        }
    }
    @Test void pollProtocolCommitsExactlyOneSourceAndResumesOnlyAfterConfirmation(){
        UUID f=halt(true);var id=operations.accept(actor,"poll",command(f,Action.TERMINATE_SOURCE)).requestId();
        var p=new TopicPartition(TOPIC,0);try(var consumer=new MockConsumer<byte[],byte[]>(OffsetResetStrategy.NONE)){
            consumer.assign(List.of(p));consumer.updateBeginningOffsets(Map.of(p,0L));consumer.updateEndOffsets(Map.of(p,100L));consumer.commitSync(Map.of(p,new OffsetAndMetadata(0)));consumer.pause(List.of(p));
            InboxMetadata metadata=(c,tp)->new JdbcInbox.Range(TOPIC_ID,3,0,100,c.committed(Set.of(tp)).get(tp).offset());
            var recover=new RecoverPartition(operations);
            recover.one(consumer,metadata,owner,processor,TOPIC_ID,3);assertEquals("DB_APPLIED",operations.request(id).get("phase"));assertEquals(0,consumer.committed(Set.of(p)).get(p).offset());
            recover.one(consumer,metadata,owner,processor,TOPIC_ID,3);assertEquals(4,consumer.committed(Set.of(p)).get(p).offset());assertEquals("OFFSET_CONFIRMED",operations.request(id).get("phase"));assertTrue(consumer.paused().contains(p));
            recover.one(consumer,metadata,owner,processor,TOPIC_ID,3);assertEquals("COMPLETED",status(id));assertEquals(4,consumer.position(p));assertFalse(consumer.paused().contains(p));
        }
    }
    @Test void greaterCommitIsHeldAndNeverRewoundOrSkipped(){
        UUID f=halt(true);var id=operations.accept(actor,"gap",command(f,Action.TERMINATE_SOURCE)).requestId();apply(claim(id));
        var p=new TopicPartition(TOPIC,0);try(var consumer=new MockConsumer<byte[],byte[]>(OffsetResetStrategy.NONE)){
            consumer.assign(List.of(p));consumer.updateBeginningOffsets(Map.of(p,0L));consumer.updateEndOffsets(Map.of(p,100L));consumer.commitSync(Map.of(p,new OffsetAndMetadata(9)));consumer.pause(List.of(p));
            new RecoverPartition(operations).one(consumer,(c,tp)->new JdbcInbox.Range(TOPIC_ID,3,0,100,9L),owner,processor,TOPIC_ID,3);
            assertEquals("SUSPENDED",status(id));assertEquals("DB_APPLIED",operations.request(id).get("phase"));assertEquals(9,consumer.committed(Set.of(p)).get(p).offset());assertTrue(consumer.paused().contains(p));
        }
    }
    @Test void applyThenRestartRetainsPhaseAndCannotBeWithdrawn(){
        UUID f=halt(true);var id=operations.accept(actor,"apply",command(f,Action.TERMINATE_SOURCE)).requestId();var c=claim(id);apply(c);
        operations.fail(c,"OFFSET_GAP",false);var row=operations.request(id);
        assertThrows(Problem.class,()->operations.manual(actor,"withdraw",id,new OperationsStore.Manual(((Number)row.get("version")).longValue(),1,"withdraw",evidence(f)),true));
        assertEquals(1,count("inbox_source_dispositions"));assertEquals("OFFSET_GAP",inbox.read(owner.key()).orElseThrow().state());
    }

    Process child(UUID id,String boundary,java.nio.file.Path marker)throws Exception {
        var pb=new ProcessBuilder(java.nio.file.Path.of(System.getProperty("java.home"),"bin",System.getProperty("os.name").startsWith("Windows")?"java.exe":"java").toString(),"-jar",System.getProperty("test.operations-probe"),id.toString(),boundary,marker.toString());
        pb.environment().putAll(Map.of("PROBE_DB_URL",db.getJdbcUrl(),"PROBE_DB_USER",db.getUsername(),"PROBE_DB_PASSWORD",db.getPassword()));
        return pb.redirectErrorStream(true).redirectOutput(marker.resolveSibling(marker.getFileName()+".log").toFile()).start();
    }
    @Test void actualProcessExitAfterClaimBeforeCommitAndAfterCommitReconcilesOneEffect()throws Exception {
        for(String boundary:List.of("after-claim","before-db-commit","after-db-commit")) {
            reset();UUID f=halt(false);var id=operations.accept(actor,"crash-"+boundary,command(f,Action.REPROCESS_SOURCE)).requestId();
            var marker=java.nio.file.Files.createTempDirectory("operations-crash-").resolve("marker");var process=child(id,boundary,marker);
            try{assertTrue(process.waitFor(30,TimeUnit.SECONDS));assertTrue(java.nio.file.Files.exists(marker));assertEquals(boundary.equals("after-claim")?71:boundary.equals("before-db-commit")?72:73,process.exitValue());}
            finally{if(process.isAlive())process.destroyForcibly();}
            assertEquals(boundary.equals("after-db-commit")?1:0,count("operation_test_effect"));
            expire();var next=claim(id);if(next.phase().equals("PENDING"))apply(next);else operations.applySource(next,owner,processor);
            assertEquals(1,count("operation_test_effect"));assertEquals(1,count("inbox_processed_messages"));
        }
    }
    @Test void twoActualJvmsSerializeTheSameRecoveryApplication()throws Exception {
        UUID f=halt(false);var id=operations.accept(actor,"two-jvm",command(f,Action.REPROCESS_SOURCE)).requestId();
        var directory=java.nio.file.Files.createTempDirectory("operations-two-jvm-");var first=child(id,"after-db-commit",directory.resolve("one"));var second=child(id,"after-db-commit",directory.resolve("two"));
        try{assertTrue(first.waitFor(30,TimeUnit.SECONDS));assertTrue(second.waitFor(30,TimeUnit.SECONDS));assertEquals(73,first.exitValue());assertEquals(73,second.exitValue());assertEquals(1,count("operation_test_effect"));assertEquals(1,count("inbox_processed_messages"));}
        finally{if(first.isAlive())first.destroyForcibly();if(second.isAlive())second.destroyForcibly();}
    }


    @Test void ownerLostDuringKafkaObservationCannotPersistLateFailureOrStopThePollWorker(){
        UUID f=halt(true);var id=operations.accept(actor,"lost-in-step",command(f,Action.TERMINATE_SOURCE)).requestId();
        var p=new TopicPartition(TOPIC,0);try(var consumer=new MockConsumer<byte[],byte[]>(OffsetResetStrategy.NONE)){
            consumer.assign(List.of(p));consumer.pause(List.of(p));
            InboxMetadata metadata=(c,tp)->{
                inbox.restorePartition(owner.key(),new JdbcInbox.Range(TOPIC_ID,3,0,100,0L),true,TOPIC_ID,3);
                return new JdbcInbox.Range(TOPIC_ID,3,0,100,0L);
            };
            assertDoesNotThrow(()->new RecoverPartition(operations).one(consumer,metadata,owner,processor,TOPIC_ID,3));
            assertEquals("PENDING",operations.request(id).get("phase"));assertEquals(0,count("inbox_source_dispositions"));
        }
    }
    @Test void terminatedPositionWithDifferentHeadersBecomesGapWithoutNormalInboxSuccess(){
        UUID f=halt(true);var id=operations.accept(actor,"redelivery-conflict",command(f,Action.TERMINATE_SOURCE)).requestId();var c=claim(id);apply(c);operations.advance(c,"OFFSET_CONFIRMED");operations.completeSource(c);
        var changed=new IncomingRecord(raw.topic(),raw.topicId(),raw.partition(),raw.offset(),raw.key(),raw.value(),List.of(),raw.timestamp(),raw.timestampType(),raw.leaderEpoch());
        var result=processor.process(owner,changed);assertFalse(result.completed());assertEquals("OFFSET_GAP",result.state());assertEquals(0,count("inbox_processed_messages"));
    }

    @Test void safeRevocationsWithoutProgressStillExhaustThePersistentTakeoverBudget(){
        UUID f=halt(true);var id=operations.accept(actor,"revoke-budget",command(f,Action.TERMINATE_SOURCE)).requestId();
        for(int i=0;i<5;i++){assertTrue(operations.claim(id,owner.token(),owner).isPresent());operations.release(owner);}
        assertTrue(operations.claim(id,owner.token(),owner).isEmpty());assertEquals("SUSPENDED",status(id));assertEquals(5,sql.queryForObject("SELECT takeovers FROM app.operation_cycles",Integer.class));
    }
    @Test void runnableLimitIsCheckedIncludingTheCurrentObservationBeforeApplying(){
        UUID f=halt(true);var id=operations.accept(actor,"runnable-budget",command(f,Action.TERMINATE_SOURCE)).requestId();var c=claim(id);
        sql.update("UPDATE app.operation_cycles SET runnable_ms=599999,observed_at=clock_timestamp()-interval '1 second'");
        assertFalse(operations.reserve(c));assertEquals("SUSPENDED",status(id));assertEquals(0,count("inbox_source_dispositions"));
    }

    @Test void classifiedDbOutageReconciliationRefundsOnlyTheUnappliedReservation(){
        UUID f=halt(true);var id=operations.accept(actor,"db-reconcile",command(f,Action.TERMINATE_SOURCE)).requestId();var prior=claim(id);assertTrue(operations.reserve(prior));
        var next=operations.claim(id,owner.token(),owner,prior).orElseThrow();assertNotEquals(prior.executionId(),next.executionId());
        assertEquals(0,sql.queryForObject("SELECT failures FROM app.operation_cycles",Integer.class));assertEquals(0,sql.queryForObject("SELECT takeovers FROM app.operation_cycles",Integer.class));
        assertEquals(1,sql.queryForObject("SELECT count(*) FROM app.operation_audit_events WHERE event='DEPENDENCY_BUDGET_REFUNDED'",Integer.class));
        operations.claim(id,owner.token(),owner,prior);assertEquals(1,sql.queryForObject("SELECT count(*) FROM app.operation_audit_events WHERE event='DEPENDENCY_BUDGET_REFUNDED'",Integer.class));
    }

    @Test void dbOutageBeforeReservationCannotRefundEarlierRealFailures(){
        UUID f=halt(true);var id=operations.accept(actor,"no-reservation",command(f,Action.TERMINATE_SOURCE)).requestId();
        sql.update("UPDATE app.operation_cycles SET failures=2 WHERE request_id=?",id);var prior=claim(id);
        assertTrue(operations.claim(id,owner.token(),owner,prior).isPresent());assertEquals(2,sql.queryForObject("SELECT failures FROM app.operation_cycles",Integer.class));
        assertEquals(1,sql.queryForObject("SELECT count(*) FROM app.operation_audit_events WHERE event='DEPENDENCY_NO_RESERVATION'",Integer.class));
    }

    @Test void committedOffsetWithLostAcknowledgementReconcilesWithoutAnotherBusinessEffectOrCommit(){
        UUID f=halt(true);var id=operations.accept(actor,"lost-commit-ack",command(f,Action.TERMINATE_SOURCE)).requestId();apply(claim(id));
        var lost=new AtomicBoolean(false);var calls=new java.util.concurrent.atomic.AtomicInteger();var p=new TopicPartition(TOPIC,0);
        try(var consumer=new MockConsumer<byte[],byte[]>(OffsetResetStrategy.NONE){
            @Override public synchronized void commitSync(Map<TopicPartition,OffsetAndMetadata> offsets,Duration timeout){
                super.commitSync(offsets,timeout);calls.incrementAndGet();if(lost.compareAndSet(true,false))throw new org.apache.kafka.common.KafkaException("ack lost after commit");
            }
        }){
            consumer.assign(List.of(p));consumer.updateBeginningOffsets(Map.of(p,0L));consumer.updateEndOffsets(Map.of(p,100L));consumer.commitSync(Map.of(p,new OffsetAndMetadata(0)),Duration.ofSeconds(5));consumer.pause(List.of(p));calls.set(0);lost.set(true);
            InboxMetadata metadata=(c,tp)->new JdbcInbox.Range(TOPIC_ID,3,0,100,c.committed(Set.of(tp)).get(tp).offset());var recovery=new RecoverPartition(operations);
            recovery.one(consumer,metadata,owner,processor,TOPIC_ID,3);assertEquals("WAITING_DEPENDENCY",status(id));assertEquals(4,consumer.committed(Set.of(p)).get(p).offset());assertEquals("DB_APPLIED",operations.request(id).get("phase"));
            sql.update("UPDATE app.operation_cycles SET next_at=clock_timestamp()-interval '1 second'");
            recovery.one(consumer,metadata,owner,processor,TOPIC_ID,3);recovery.one(consumer,metadata,owner,processor,TOPIC_ID,3);
            assertEquals("COMPLETED",status(id));assertEquals(1,calls.get());assertEquals(1,count("inbox_source_dispositions"));assertEquals(0,count("inbox_processed_messages"));
        }
    }
}

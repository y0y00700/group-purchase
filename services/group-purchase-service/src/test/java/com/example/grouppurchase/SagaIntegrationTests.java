package com.example.grouppurchase;

import com.example.grouppurchase.config.InboxSettings;
import com.example.grouppurchase.inbox.application.*;
import com.example.grouppurchase.inbox.infrastructure.*;
import com.example.grouppurchase.infrastructure.messaging.InboxDecoder;
import com.example.grouppurchase.outbox.infrastructure.JdbcOutbox;
import com.example.grouppurchase.participation.application.ChangeParticipation;
import com.example.grouppurchase.participation.infrastructure.*;
import com.example.grouppurchase.purchase.application.*;
import com.example.grouppurchase.purchase.domain.SellingTerms;
import com.example.grouppurchase.purchase.infrastructure.*;
import com.example.grouppurchase.saga.domain.*;
import com.example.grouppurchase.saga.infrastructure.JdbcSaga;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.time.format.DateTimeFormatterBuilder;
import java.util.*;
import java.util.concurrent.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import static org.assertj.core.api.Assertions.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** Real PostgreSQL transactions and competing connections. No developer data or shortened product deadlines. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.MethodName.class)
@Timeout(90)
class SagaIntegrationTests {
    PostgresFixture db; JdbcTemplate sql; DataSourceTransactionManager tm; TransactionTemplate tx;
    JdbcSaga saga; ChangeParticipation participation; ChangeGroupPurchase purchase; JdbcOutbox outbox;
    JsonMapper json=JsonMapper.builder().build();
    @BeforeAll void start() throws Exception {
        db=new PostgresFixture();
        var ds=new DriverManagerDataSource(db.url(),"group_purchase_app",db.password());
        sql=new JdbcTemplate(ds); tm=new DataSourceTransactionManager(ds); tx=new TransactionTemplate(tm);
        Flyway.configure().dataSource(ds).schemas("app").load().migrate();
        outbox=new JdbcOutbox(sql,tm); saga=new JdbcSaga(sql,tm,outbox,settings(true));
        var jdbc=JdbcClient.create(ds);
        var purchases=new JdbcGroupPurchases(jdbc);
        participation=new ChangeParticipation(purchases,new JdbcParticipations(jdbc),new JdbcParticipationIdempotency(jdbc),saga);
        purchase=new ChangeGroupPurchase(purchases,new JdbcPurchaseIdempotency(jdbc));
    }
    InboxSettings settings(boolean enabled) { return new InboxSettings(enabled,"localhost:9092","gp.payment.results.v1","test","test","from-origin","test-id",3,1); }
    @AfterAll void close() throws Exception { if(db!=null)db.close(); }
    @BeforeEach void clear() { sql.execute("TRUNCATE app.group_purchases,app.outbox_messages,app.outbox_streams,app.inbox_partition_states,app.inbox_processed_messages,app.inbox_failures,app.inbox_attempts CASCADE"); }
    <T>T work(java.util.function.Supplier<T> action) { return tx.execute(s->action.get()); }
    String key() { return UUID.randomUUID().toString(); }
    record Seed(UUID group,List<UUID> buyers,List<UUID> parts) { }
    Seed seed(int count) {
        UUID seller=UUID.randomUUID();
        var terms=new SellingTerms("saga","test",100L,100,Instant.parse("2090-01-01T00:00:00Z"));
        UUID g=work(()->purchase.register(seller,key(),terms)).id();
        work(()->purchase.changeDraft(seller,key(),new PurchaseChange(PurchaseChange.Operation.PUBLISH,g,1L,null)));
        var buyers=new ArrayList<UUID>(); var parts=new ArrayList<UUID>();
        for(int i=0;i<count;i++) { UUID buyer=UUID.randomUUID(); buyers.add(buyer); parts.add(work(()->participation.apply(buyer,g,10,key())).id()); }
        return new Seed(g,buyers,parts);
    }
    UUID request(Seed s,int i) { return work(()->saga.request(s.buyers.get(i),s.parts.get(i),key())).paymentAttemptId(); }
    void cancel(Seed s,int i) { work(()->participation.cancel(s.buyers.get(i),s.parts.get(i),key())); }
    String value(String table,String column,UUID id) { return sql.queryForObject("SELECT "+column+" FROM app."+table+" WHERE id=?",String.class,id); }
    int integer(String q,Object... args) { return sql.queryForObject(q,Integer.class,args); }
    Instant deadline(UUID a) { return sql.queryForObject("SELECT approval_deadline FROM app.saga_payment_attempts WHERE id=?",java.sql.Timestamp.class,a).toInstant(); }
    String time(Instant t) { return new DateTimeFormatterBuilder().appendInstant(6).toFormatter().format(t); }
    IncomingMessage message(UUID a,String result,Instant approved) {
        var row=sql.queryForMap("SELECT * FROM app.saga_payment_attempts WHERE id=?",a);
        var p=new LinkedHashMap<String,Object>(); p.put("result",result);p.put("amount",row.get("amount"));p.put("currency","KRW");
        p.put("approvalDeadline",time(deadline(a)));p.put("approvedAt",approved==null?null:time(approved));
        p.put("pgOperationId",result.equals("STOPPED_BEFORE_APPROVAL")?null:a.toString());
        p.put("failureCode",result.equals("APPROVED") || result.equals("STOPPED_BEFORE_APPROVAL")?null:"PG_"+result);
        return new IncomingMessage(UUID.randomUUID(),"PaymentApprovalResultReported",a,UUID.randomUUID(),(UUID)row.get("group_purchase_id"),(UUID)row.get("participation_id"),null,1L,p);
    }
    void result(IncomingMessage m) { work(()->{saga.result(m);return null;}); }
    void approve(UUID a) { result(message(a,"APPROVED",deadline(a).minusNanos(1000))); }
    void invariant(Seed s) {
        var g=sql.queryForMap("SELECT * FROM app.group_purchases WHERE id=?",s.group);
        int paid=integer("SELECT coalesce(sum(quantity),0) FROM app.participations WHERE group_purchase_id=? AND status IN ('PAID','CONFIRMED')",s.group);
        int reserved=integer("SELECT coalesce(sum(quantity),0) FROM app.saga_payment_attempts WHERE group_purchase_id=? AND reservation='HELD'",s.group);
        assertThat(g.get("paid_quantity")).isEqualTo(paid); assertThat(g.get("reserved_quantity")).isEqualTo(reserved);
        assertThat(paid+reserved).isLessThanOrEqualTo(100);
        assertThat(integer("SELECT count(*) FROM app.purchase_rounds r WHERE r.group_purchase_id=? AND r.applied_quantity<>(SELECT coalesce(sum(quantity),0) FROM app.participations p WHERE p.round_id=r.id AND p.status='APPLIED')",s.group)).isZero();
    }
    @Test void A01_opensOnceWithSharedDeadlineAndPerBuyerNotifications() {
        var s=seed(12); assertThat(value("group_purchases","status",s.group)).isEqualTo("PAYMENT_OPEN");
        assertThat(integer("SELECT count(*) FROM app.purchase_rounds")).isEqualTo(1);
        assertThat(integer("SELECT count(*) FROM app.saga_notifications WHERE notification_type='PAYMENT_OPENED'")).isEqualTo(12);
        var row=sql.queryForMap("SELECT * FROM app.purchase_rounds");
        assertThat(((java.sql.Timestamp)row.get("approval_deadline")).toInstant()).isEqualTo(((java.sql.Timestamp)row.get("opened_at")).toInstant().plus(Duration.ofHours(168)));
        saga.recover(); assertThat(integer("SELECT count(*) FROM app.saga_notifications")).isEqualTo(12); invariant(s);
    }
    @Test void A02_receiptReplayExistingAttemptCapacityAndConfirmation() {
        var s=seed(12); String key=key();
        var receipt=work(()->saga.request(s.buyers.getFirst(),s.parts.getFirst(),key));
        assertThat(work(()->saga.request(s.buyers.getFirst(),s.parts.getFirst(),key))).isEqualTo(receipt);
        assertThat(request(s,0)).isEqualTo(receipt.paymentAttemptId());
        approve(receipt.paymentAttemptId());
        assertThat(work(()->saga.request(s.buyers.getFirst(),s.parts.getFirst(),key))).isEqualTo(receipt);
        var all=new ArrayList<UUID>(); for(int i=1;i<10;i++)all.add(request(s,i));
        assertThatThrownBy(()->request(s,10)).hasMessage("PAYMENT_CAPACITY_RESERVED");
        all.forEach(this::approve); assertThat(value("group_purchases","status",s.group)).isEqualTo("CONFIRMED");
        assertThatThrownBy(()->cancel(s,0)).hasMessage("PURCHASE_ALREADY_CONFIRMED");
        assertThat(saga.participationDetail(s.buyers.get(1),s.parts.get(1))).containsEntry("status","CONFIRMED").containsEntry("cleanupPending",true);
        saga.recover(); assertThat(integer("SELECT count(*) FROM app.participations WHERE status='CONFIRMED'")).isEqualTo(10);
        assertThat(integer("SELECT count(*) FROM app.participations WHERE status='CANCELLED'")).isEqualTo(2);
        invariant(s);
    }
    @Test void A03_parallelSameParticipationAndCrossPurchaseKeyCollision() throws Exception {
        var s=seed(12);
        try(var pool=Executors.newFixedThreadPool(2)) {
            var a=pool.submit(()->request(s,0)); var b=pool.submit(()->request(s,0)); assertThat(a.get()).isEqualTo(b.get());
        }
        assertThat(integer("SELECT count(*) FROM app.saga_payment_attempts")).isEqualTo(1);
        UUID buyer=s.buyers.getFirst(); var other=seed(0);
        UUID p=work(()->participation.apply(buyer,other.group,10,key())).id(); String key=key();
        work(()->saga.request(buyer,s.parts.getFirst(),key));
        assertThatThrownBy(()->work(()->saga.request(buyer,p,key))).hasMessageContaining("IDEMPOTENCY_KEY_CONFLICT"); invariant(s);
    }
    @Test void A04_rollbackAcceptanceAndDefinitiveFailureAllowsNewKey() {
        var s=seed(12); String key=key();
        sql.execute("CREATE FUNCTION app.reject_command() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.message_type='PaymentApprovalRequested' THEN RAISE EXCEPTION 'injected'; END IF; RETURN NEW; END $$");
        sql.execute("CREATE TRIGGER reject_command BEFORE INSERT ON app.outbox_messages FOR EACH ROW EXECUTE FUNCTION app.reject_command()");
        try { assertThatThrownBy(()->work(()->saga.request(s.buyers.getFirst(),s.parts.getFirst(),key))).hasMessageContaining("injected"); }
        finally { sql.execute("DROP TRIGGER reject_command ON app.outbox_messages"); sql.execute("DROP FUNCTION app.reject_command()"); }
        assertThat(integer("SELECT count(*) FROM app.saga_payment_attempts")).isZero(); assertThat(integer("SELECT count(*) FROM app.saga_payment_idempotency")).isZero();
        UUID first=work(()->saga.request(s.buyers.getFirst(),s.parts.getFirst(),key)).paymentAttemptId(); result(message(first,"DECLINED",null));
        UUID second=request(s,0); assertThat(second).isNotEqualTo(first); invariant(s);
    }
    @Test void A05_capacityUsesWholeQuantityAndCompetingBuyers() throws Exception {
        var s=seed(12); for(int i=0;i<9;i++)approve(request(s,i));
        try(var pool=Executors.newFixedThreadPool(2)) {
            var tasks=List.of(pool.submit(()->{try {return request(s,9).toString();}catch(RuntimeException e){return e.getMessage();}}),
                    pool.submit(()->{try{return request(s,10).toString();}catch(RuntimeException e){return e.getMessage();}}));
            var outcomes=List.of(tasks.get(0).get(),tasks.get(1).get()); assertThat(outcomes).contains("PAYMENT_CAPACITY_RESERVED");
        }
        invariant(s);
    }
    @Test void A06_ninetyEightOfHundredTwoWholeRequestsRaceAndThreeCannotFit() throws Exception {
        var s=seed(0);
        for(int i=0;i<59;i++) {
            UUID buyer=UUID.randomUUID(); int quantity=i<2?3:2;
            s.buyers.add(buyer);s.parts.add(work(()->participation.apply(buyer,s.group,quantity,key())).id());
        }
        for(int i=2;i<51;i++)approve(request(s,i));
        assertThatThrownBy(()->request(s,0)).hasMessage("PAYMENT_QUANTITY_EXCEEDED");
        try(var pool=Executors.newFixedThreadPool(2)) {
            var futures=List.of(pool.submit(()->{try {return request(s,51);}catch(SagaPolicy.SagaRejected e){return null;}}),
                    pool.submit(()->{try {return request(s,52);}catch(SagaPolicy.SagaRejected e){return null;}}));
            UUID first=futures.get(0).get(),second=futures.get(1).get();
            assertThat(first==null ^ second==null).isTrue();approve(first==null?second:first);
        }
        assertThat(value("group_purchases","status",s.group)).isEqualTo("CONFIRMED");invariant(s);
    }
    @Test void A07_openingFailureRollsBackFinalApplicationRoundAndKey() {
        var s=seed(11);UUID buyer=UUID.randomUUID();String key=key();
        sql.execute("CREATE FUNCTION app.reject_open() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.message_type='NotificationRequested' THEN RAISE EXCEPTION 'opening injected'; END IF; RETURN NEW; END $$");
        sql.execute("CREATE TRIGGER reject_open BEFORE INSERT ON app.outbox_messages FOR EACH ROW EXECUTE FUNCTION app.reject_open()");
        try { assertThatThrownBy(()->work(()->participation.apply(buyer,s.group,10,key))).hasMessageContaining("opening injected"); }
        finally {sql.execute("DROP TRIGGER reject_open ON app.outbox_messages");sql.execute("DROP FUNCTION app.reject_open()");}
        assertThat(integer("SELECT count(*) FROM app.participations")).isEqualTo(11);
        assertThat(integer("SELECT count(*) FROM app.participation_idempotency WHERE buyer_id=?",buyer)).isZero();
        assertThat(sql.queryForObject("SELECT opened_at FROM app.purchase_rounds",java.sql.Timestamp.class)).isNull();
        assertThat(value("group_purchases","status",s.group)).isEqualTo("RECRUITING");
        work(()->participation.apply(buyer,s.group,10,key));assertThat(value("group_purchases","status",s.group)).isEqualTo("PAYMENT_OPEN");invariant(s);
    }
    IncomingMessage refunded(UUID a,String state) {
        var refund=sql.queryForMap("SELECT * FROM app.saga_refunds WHERE payment_attempt_id=?",a);
        var approval=sql.queryForMap("SELECT * FROM app.saga_payment_attempts WHERE id=?",a);
        var p=new LinkedHashMap<String,Object>(); p.put("result",state);p.put("amount",refund.get("amount"));p.put("currency","KRW");
        p.put("pgOperationId",state.equals("REFUNDED")?refund.get("id").toString():null);
        p.put("approvalOperationId",a.toString());p.put("refundedAt",state.equals("REFUNDED")?time(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS)):null);
        p.put("failureCode",state.equals("REFUNDED")?null:"PG_TIMEOUT");
        return new IncomingMessage(UUID.randomUUID(),"PaymentRefundResultReported",a,UUID.randomUUID(),(UUID)approval.get("group_purchase_id"),
                (UUID)approval.get("participation_id"),(UUID)refund.get("id"),3L,p);
    }
    IncomingMessage copy(IncomingMessage m,long sequence,Map<String,Object> payload) {
        return new IncomingMessage(UUID.randomUUID(),m.type(),m.businessId(),m.correlationId(),m.groupPurchaseId(),m.participationId(),m.refundId(),sequence,payload);
    }
    @Test void B01_unknownCancellationKeepsReservationThenLateApprovalRefundsOnce() {
        var s=seed(12); UUID a=request(s,0);
        var pendingApproval=message(a,"UNKNOWN",null); var pendingPayload=new LinkedHashMap<>(pendingApproval.payload());pendingPayload.put("failureCode",null);
        result(copy(pendingApproval,1L,pendingPayload)); cancel(s,0);
        assertThat(value("saga_payment_attempts","reservation",a)).isEqualTo("HELD");
        assertThat(value("particiPations","status",s.parts.getFirst())).isEqualTo("CANCELLED");
        assertThat(request(s,0)).isEqualTo(a); // A new key still points at the unresolved original.
        var success=message(a,"APPROVED",deadline(a).minusNanos(1000)); result(success); result(copy(success,2L,success.payload()));
        assertThat(value("participations","status",s.parts.getFirst())).isEqualTo("REFUND_PENDING");
        assertThat(integer("SELECT count(*) FROM app.saga_refunds")).isEqualTo(1);
        assertThat(integer("SELECT count(*) FROM app.outbox_messages WHERE message_type='PaymentRefundRequested'")).isEqualTo(1);
        result(message(a,"UNKNOWN",null));
        var pending=refunded(a,"UNKNOWN"); var refundPayload=new LinkedHashMap<>(pending.payload());refundPayload.put("failureCode",null);
        result(copy(pending,3L,refundPayload)); assertThat(value("participations","status",s.parts.getFirst())).isEqualTo("REFUND_PENDING");
        var done=refunded(a,"REFUNDED"); result(done); result(copy(done,4L,done.payload())); result(pending); result(success);
        assertThat(value("participations","status",s.parts.getFirst())).isEqualTo("REFUNDED"); invariant(s);
    }
    @Test void B02_stoppedBeforeApprovalPreservesLocalInputsAndReleasesOnce() {
        var s=seed(12); UUID a=request(s,0); cancel(s,0);
        var stopped=message(a,"STOPPED_BEFORE_APPROVAL",null); var p=new LinkedHashMap<>(stopped.payload());
        p.put("amount",null);p.put("currency",null);p.put("approvalDeadline",null);
        result(copy(stopped,2L,p)); result(copy(stopped,1L,p));
        assertThat(value("saga_payment_attempts","reservation",a)).isEqualTo("RELEASED");
        assertThat(value("saga_payment_attempts","amount",a)).isEqualTo("1000"); assertThat(deadline(a)).isNotNull();
        assertThat(integer("SELECT count(*) FROM app.saga_refunds")).isZero();
        assertThatThrownBy(()->approve(a)).hasMessage("APPROVAL_FACT_CONFLICT"); invariant(s);
    }
    @Test void B03_paidCancellationBeforeFinalPaymentPreventsConfirmationAndInverseOrderRejectsCancel() {
        var s=seed(12); for(int i=0;i<9;i++)approve(request(s,i));
        cancel(s,0); approve(request(s,9)); assertThat(value("group_purchases","status",s.group)).isEqualTo("PAYMENT_OPEN");
        approve(request(s,10)); assertThat(value("group_purchases","status",s.group)).isEqualTo("CONFIRMED");
        assertThatThrownBy(()->cancel(s,1)).hasMessage("PURCHASE_ALREADY_CONFIRMED");
        var a=sql.queryForObject("SELECT id FROM app.saga_payment_attempts WHERE participation_id=?",UUID.class,s.parts.getFirst());
        result(refunded(a,"REFUNDED")); saga.recover(); invariant(s);
    }
    @Test void B04_allInputConflictsAreRejectedEvenAtLowSequenceAndRefundIdIsRequired() {
        var s=seed(12); UUID a=request(s,0); var approved=message(a,"APPROVED",deadline(a).minusNanos(1000)); result(approved);
        var wrong=new LinkedHashMap<>(approved.payload());wrong.put("amount",1001L);
        var badAmount=wrong;
        assertThatThrownBy(()->result(copy(approved,1L,badAmount))).hasMessage("RESULT_AMOUNT_CONFLICT");
        wrong=new LinkedHashMap<>(approved.payload());wrong.put("pgOperationId",UUID.randomUUID().toString()); var conflict=wrong;
        assertThatThrownBy(()->result(copy(approved,1L,conflict))).hasMessage("APPROVAL_FACT_CONFLICT");
        cancel(s,0); var refund=refunded(a,"REFUNDED");
        var missing=new IncomingMessage(UUID.randomUUID(),refund.type(),a,refund.correlationId(),refund.groupPurchaseId(),refund.participationId(),null,1L,refund.payload());
        assertThatThrownBy(()->result(missing)).hasMessage("REFUND_CONTEXT_CONFLICT");
        var malformed=new LinkedHashMap<>(refund.payload());malformed.put("refundedAt",null);
        assertThatThrownBy(()->result(copy(refund,1L,malformed))).hasMessage("INVALID_PAYMENT_RESULT");
        result(refund); invariant(s);
    }
    @Test void B05_resultAndCompensationOutboxRollbackTogetherThenRetry() {
        var s=seed(12); UUID a=request(s,0); cancel(s,0);
        sql.execute("CREATE FUNCTION app.reject_refund() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.message_type='PaymentRefundRequested' THEN RAISE EXCEPTION 'refund injected'; END IF; RETURN NEW; END $$");
        sql.execute("CREATE TRIGGER reject_refund BEFORE INSERT ON app.outbox_messages FOR EACH ROW EXECUTE FUNCTION app.reject_refund()");
        try { assertThatThrownBy(()->approve(a)).hasMessageContaining("refund injected"); }
        finally { sql.execute("DROP TRIGGER reject_refund ON app.outbox_messages");sql.execute("DROP FUNCTION app.reject_refund()"); }
        assertThat(value("saga_payment_attempts","result",a)).isNull();
        assertThat(value("saga_payment_attempts","reservation",a)).isEqualTo("HELD");
        assertThat(integer("SELECT count(*) FROM app.saga_refunds")).isZero(); approve(a); invariant(s);
    }
    @Test void B06_decoderPassesRefundIdAndUnknownLocalBusinessHoldsInbox() {
        var decoder=new InboxDecoder(Map.of("gp.payment.results.v1","gp.payment.results.v1"),List.of(
                new com.example.grouppurchase.saga.interfaces.PaymentResultHandler("PaymentApprovalResultReported",new com.example.grouppurchase.saga.application.Payments(saga)),
                new com.example.grouppurchase.saga.interfaces.PaymentResultHandler("PaymentRefundResultReported",new com.example.grouppurchase.saga.application.Payments(saga))));
        var s=seed(12); UUID a=request(s,0);approve(a);cancel(s,0); var refund=refunded(a,"REFUNDED");
        byte[] bytes=envelope(refund); var raw=raw(refund.businessId(),bytes,0); assertThat(decoder.decode(raw).refundId()).isEqualTo(refund.refundId());
        var inbox=new JdbcInbox(sql,tm); var key=new JdbcInbox.Key("saga-test","gp.payment.results.v1",0,"saga-result");
        var owner=inbox.restorePartition(key,new JdbcInbox.Range("test-topic",3,0,100,null),true,"test-topic",3).partition();
        var processor=new InboxProcessor(inbox,decoder,new SimpleMeterRegistry());
        assertThat(processor.process(owner,raw).completed()).isTrue(); assertThat(value("participations","status",s.parts.getFirst())).isEqualTo("REFUNDED");
        var unknown=new IncomingMessage(UUID.randomUUID(),refund.type(),UUID.randomUUID(),refund.correlationId(),s.group,refund.participationId(),refund.refundId(),1L,refund.payload());
        var response=processor.process(owner,raw(unknown.businessId(),envelope(unknown),1));
        assertThat(response.completed()).isFalse(); assertThat(response.state()).isEqualTo("HALTED");
        assertThat(integer("SELECT count(*) FROM app.inbox_processed_messages")).isEqualTo(1); invariant(s);
    }
    byte[] envelope(IncomingMessage m) {
        var n=json.createObjectNode().put("schemaVersion",1).put("messageId",m.messageId().toString()).put("messageType",m.type())
                .put("correlationId",m.correlationId().toString()).put("occurredAt",time(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS))).put("sequence",m.sequence());
        var c=n.putObject("context").put("groupPurchaseId",m.groupPurchaseId().toString()).put("participationId",m.participationId().toString()).put("paymentAttemptId",m.businessId().toString());
        if(m.refundId()!=null)c.put("refundId",m.refundId().toString());n.set("payload",json.valueToTree(m.payload()));return json.writeValueAsBytes(n);
    }
    IncomingRecord raw(UUID a,byte[] bytes,long offset) { return new IncomingRecord("gp.payment.results.v1","test-topic",0,offset,a.toString().getBytes(StandardCharsets.UTF_8),bytes,List.of(),0L,"CREATE_TIME",0); }
    void tick() {
        sql.update("UPDATE app.group_purchases SET saga_next_at=clock_timestamp()-interval '1s'");
        sql.update("UPDATE app.saga_tasks SET next_attempt_at=clock_timestamp()-interval '1s' WHERE state='READY'"); saga.recover();
    }
    void closeWindow(Seed s) {
        // Isolated time fixture, not a change to the product's 168-hour policy.
        sql.update("UPDATE app.purchase_rounds SET opened_at=clock_timestamp()-interval '2 seconds',approval_deadline=clock_timestamp()-interval '1 second' WHERE group_purchase_id=? AND state='PAYMENT_OPEN'",s.group);
        sql.update("UPDATE app.saga_payment_attempts a SET approval_deadline=r.approval_deadline FROM app.purchase_rounds r WHERE a.round_id=r.id AND a.group_purchase_id=?",s.group);
    }
    void finalDeadline(Seed s) {
        sql.update("UPDATE app.group_purchases SET published_at=created_at,final_deadline=created_at+interval '1 millisecond' WHERE id=?",s.group);
    }
    @Test void C01_microsecondBoundaryAndMinDeadline() {
        var opened=Instant.parse("2030-01-01T00:00:00Z"); var end=opened.plusSeconds(30);
        assertThat(SagaPolicy.deadline(opened,end)).isEqualTo(end);
        for(int delta:new int[]{-1,0,1}) {
            var s=seed(12); UUID a=request(s,0); result(message(a,"APPROVED",deadline(a).plusNanos(delta*1000L)));
            assertThat(value("participations","status",s.parts.getFirst())).isEqualTo(delta<0?"PAID":"REFUND_PENDING"); invariant(s);
        }
    }
    @Test void C02_delayedSchedulerBlocksPostAndAcceptsLateDeliveredValidApprovalThenRecruitsOnlyShortfall() {
        var s=seed(12); UUID a=request(s,0); closeWindow(s); Instant previous=deadline(a);
        assertThatThrownBy(()->request(s,1)).hasMessage("PAYMENT_WINDOW_CLOSED");
        tick(); assertThat(value("group_purchases","status",s.group)).isEqualTo("CHECKING_RESULTS");
        assertThat(value("participations","status",s.parts.get(1))).isEqualTo("CANCELLED");
        assertThatThrownBy(()->request(s,1)).hasMessage("PARTICIPATION_NOT_PAYABLE");
        assertThat(integer("SELECT count(*) FROM app.saga_payment_attempts WHERE participation_id=?",s.parts.get(1))).isZero();
        assertThat(value("saga_payment_attempts","reservation",a)).isEqualTo("HELD");
        result(message(a,"APPROVED",previous.minusNanos(1000))); tick();
        assertThat(value("group_purchases","status",s.group)).isEqualTo("RECRUITING");
        assertThat(integer("SELECT target_quantity FROM app.purchase_rounds WHERE group_purchase_id=? AND number=2",s.group)).isEqualTo(90);
        assertThat(deadline(a)).isEqualTo(previous); assertThat(value("participations","status",s.parts.getFirst())).isEqualTo("PAID");
        cancel(s,0); assertThat(integer("SELECT target_quantity FROM app.purchase_rounds WHERE group_purchase_id=? AND number=2",s.group)).isEqualTo(100); invariant(s);
    }
    @Test void C03_followingRoundPreservesPaidParticipationAndEventuallyConfirms() {
        var s=seed(12); UUID a=request(s,0); closeWindow(s); tick(); approve(a); tick();
        for(int i=0;i<9;i++) {
            UUID buyer=UUID.randomUUID(); UUID p=work(()->participation.apply(buyer,s.group,10,key())).id();
            s.buyers.add(buyer);s.parts.add(p);
        }
        assertThat(value("group_purchases","status",s.group)).isEqualTo("PAYMENT_OPEN");
        assertThat(integer("SELECT count(*) FROM app.saga_notifications WHERE notification_type='PAYMENT_OPENED'")).isEqualTo(21);
        for(int i=12;i<21;i++)approve(request(s,i)); tick(); invariant(s);
        assertThat(value("group_purchases","status",s.group)).isEqualTo("CONFIRMED");
        finalDeadline(s); tick(); assertThat(value("group_purchases","status",s.group)).isEqualTo("CONFIRMED");
    }
    @Test void C04_finalDeadlineDuringRecruitmentAndDuringResultCheckingRefundsAllPaid() {
        var incomplete=seed(3); finalDeadline(incomplete);tick();
        assertThat(value("group_purchases","status",incomplete.group)).isEqualTo("EXPIRED"); invariant(incomplete);
        var s=seed(12); UUID paid=request(s,0);approve(paid); UUID pending=request(s,1);closeWindow(s);finalDeadline(s);
        tick(); assertThat(value("group_purchases","status",s.group)).isEqualTo("CHECKING_RESULTS");
        result(message(pending,"STOPPED_BEFORE_APPROVAL",null)); tick();tick();
        assertThat(value("group_purchases","status",s.group)).isEqualTo("EXPIRED");
        assertThat(value("participations","status",s.parts.getFirst())).isEqualTo("REFUND_PENDING");
        result(refunded(paid,"REFUNDED")); invariant(s);
    }
    @Test void C05_expiredLeaseNewWorkerFencesOldWritesAndResumesCursor() {
        var s=seed(12);for(int i=0;i<10;i++)approve(request(s,i));
        UUID task=sql.queryForObject("SELECT id FROM app.saga_tasks WHERE kind='CONFIRM'",UUID.class);
        UUID old=saga.claimTask(task);assertThat(saga.step(task,old)).isTrue();
        UUID cursor=sql.queryForObject("SELECT cursor_id FROM app.saga_tasks WHERE id=?",UUID.class,task);
        sql.update("UPDATE app.saga_tasks SET claim_until=clock_timestamp()-interval '1s' WHERE id=?",task);
        var other=new JdbcSaga(sql,tm,outbox,settings(true));UUID next=other.claimTask(task);
        assertThat(saga.step(task,old)).isFalse();assertThat(sql.queryForObject("SELECT cursor_id FROM app.saga_tasks WHERE id=?",UUID.class,task)).isEqualTo(cursor);
        while(other.step(task,next)) { }
        assertThat(value("saga_tasks","state",task)).isEqualTo("FINISHED");
        assertThat(sql.queryForObject("SELECT outcome FROM app.saga_executions WHERE claim_id=?",String.class,old)).isEqualTo("EXPIRED"); invariant(s);
    }
    @Test void C06_cleanupFailureRollsBackTargetCursorAndPersistsRetry() {
        var s=seed(12); for(int i=0;i<10;i++)approve(request(s,i));
        sql.execute("CREATE FUNCTION app.reject_cleanup() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.message_type='NotificationRequested' THEN RAISE EXCEPTION 'cleanup injected'; END IF; RETURN NEW; END $$");
        sql.execute("CREATE TRIGGER reject_cleanup BEFORE INSERT ON app.outbox_messages FOR EACH ROW EXECUTE FUNCTION app.reject_cleanup()");
        try { tick(); }
        finally { sql.execute("DROP TRIGGER reject_cleanup ON app.outbox_messages");sql.execute("DROP FUNCTION app.reject_cleanup()"); }
        assertThat(integer("SELECT count(*) FROM app.participations WHERE status='CONFIRMED'")).isZero();
        assertThat(integer("SELECT retry_count FROM app.saga_tasks WHERE kind='CONFIRM'")).isEqualTo(1);
        assertThat(sql.queryForObject("SELECT cursor_id FROM app.saga_tasks",UUID.class)).isNull();
        tick();invariant(s);assertThat(integer("SELECT count(*) FROM app.participations WHERE status='CONFIRMED'")).isEqualTo(10);
    }
    @Test void C07_disabledFeatureDoesNotOpenOrAcceptButRecoveryStillExpires() {
        var disabled=new JdbcSaga(sql,tm,outbox,settings(false));
        var jdbc=JdbcClient.create(sql.getDataSource());
        var commands=new ChangeParticipation(new JdbcGroupPurchases(jdbc),new JdbcParticipations(jdbc),new JdbcParticipationIdempotency(jdbc),disabled);
        var s=seed(0); UUID buyer=UUID.randomUUID();UUID p=null;
        for(int i=0;i<12;i++) { UUID b=i==0?buyer:UUID.randomUUID(); UUID next=work(()->commands.apply(b,s.group,10,key())).id();if(i==0)p=next; }
        assertThat(value("group_purchases","status",s.group)).isEqualTo("RECRUITING");
        UUID part=p;
        assertThatThrownBy(()->work(()->disabled.request(buyer,part,key()))).hasMessage("PAYMENT_PROCESSING_DISABLED");
        finalDeadline(s);disabled.recover();assertThat(value("group_purchases","status",s.group)).isEqualTo("EXPIRED");invariant(s);
    }
    @Test void D01_actualJvmHaltsBeforeAndAfterAcceptanceCommit() throws Exception {
        for(String point:List.of("before","after")) {
            clear();var s=seed(12);String key=key();crash("request",point,s,key,null);
            assertThat(integer("SELECT count(*) FROM app.saga_payment_attempts")).isEqualTo(point.equals("after")?1:0);
            var receipt=work(()->saga.request(s.buyers.getFirst(),s.parts.getFirst(),key));
            assertThat(integer("SELECT count(*) FROM app.saga_payment_attempts")).isEqualTo(1);approve(receipt.paymentAttemptId());invariant(s);
        }
    }
    @Test void D02_actualJvmHaltsBeforeAndAfterResultCommit() throws Exception {
        for(String point:List.of("before","after")) {
            clear();var s=seed(12);UUID a=request(s,0);var m=message(a,"APPROVED",deadline(a).minusNanos(1000));
            crash("result",point,s,key(),m);
            assertThat(value("saga_payment_attempts","result",a)).isEqualTo(point.equals("after")?"APPROVED":null);
            result(m);invariant(s);assertThat(integer("SELECT paid_quantity FROM app.group_purchases WHERE id=?",s.group)).isEqualTo(10);
        }
    }
    @Test void D03_actualJvmHaltsBeforeAndAfterFinalDecisionCommit() throws Exception {
        for(String point:List.of("before","after")) {
            clear();var s=seed(3);finalDeadline(s);crash("decision",point,s,key(),null);
            assertThat(value("group_purchases","status",s.group)).isEqualTo(point.equals("after")?"EXPIRED":"RECRUITING");
            tick();invariant(s);assertThat(value("group_purchases","status",s.group)).isEqualTo("EXPIRED");
        }
    }
    @Test void D04_actualJvmHaltsBeforeAndAfterOneCleanupTargetCommit() throws Exception {
        for(String point:List.of("before","after")) {
            clear();var s=seed(12);for(int i=0;i<10;i++)approve(request(s,i));crash("cleanup",point,s,key(),null);
            assertThat(sql.queryForObject("SELECT cursor_id FROM app.saga_tasks",UUID.class)).satisfies(cursor->{if(point.equals("after"))assertThat(cursor).isNotNull();else assertThat(cursor).isNull();});
            sql.update("UPDATE app.saga_tasks SET claim_until=clock_timestamp()-interval '1 second' WHERE state='IN_FLIGHT'");
            tick();invariant(s);assertThat(integer("SELECT count(*) FROM app.participations WHERE status='CONFIRMED'")).isEqualTo(10);
        }
    }
    void crash(String mode,String point,Seed s,String key,IncomingMessage m) throws Exception {
        var dir=java.nio.file.Files.createTempDirectory("saga-crash-");var marker=dir.resolve("marker");
        var builder=new ProcessBuilder(java.nio.file.Path.of(System.getProperty("java.home"),"bin",System.getProperty("os.name").startsWith("Windows")?"java.exe":"java").toString(),
                "-jar",System.getProperty("test.saga-jar"),mode,point,marker.toString());
        builder.redirectErrorStream(true).redirectOutput(dir.resolve("process.log").toFile());
        var env=builder.environment();env.put("SAGA_DB_URL",db.url());env.put("SAGA_DB_USER","group_purchase_app");env.put("SAGA_DB_PASSWORD",db.password());
        env.put("SAGA_BUYER",s.buyers.getFirst().toString());env.put("SAGA_PART",s.parts.getFirst().toString());env.put("SAGA_KEY",key);
        if(m!=null) { var file=dir.resolve("result.json");java.nio.file.Files.write(file,envelope(m));env.put("SAGA_RESULT_PATH",file.toString()); }
        var process=builder.start();
        try {
            assertThat(process.waitFor(30,TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).as(java.nio.file.Files.readString(dir.resolve("process.log"))).isEqualTo(86);
            assertThat(java.nio.file.Files.readString(marker)).isEqualTo(mode+":"+point);
        } finally {
            if(process.isAlive())process.destroyForcibly().waitFor();
            try(var paths=java.nio.file.Files.walk(dir)) { for(var path:paths.sorted(Comparator.reverseOrder()).toList())java.nio.file.Files.delete(path); }
        }
    }

    @Test void D01_operatorReschedulesSameTaskAndCursorWithoutRepeatingNotifications() {
        var s=seed(12);for(int i=0;i<10;i++)approve(request(s,i));
        UUID task=sql.queryForObject("SELECT id FROM app.saga_tasks WHERE kind='CONFIRM'",UUID.class);UUID token=saga.claimTask(task);assertThat(saga.step(task,token)).isTrue();
        // Simulate a durable worker suspension on this new task after its first committed cursor.
        sql.update("UPDATE app.saga_executions SET outcome='SUSPENDED',error_code='VERIFICATION_INTERRUPTED',finished_at=clock_timestamp() WHERE claim_id=?",token);
        sql.update("UPDATE app.saga_tasks SET state='SUSPENDED',claim_id=NULL,claim_until=NULL,last_error_code='VERIFICATION_INTERRUPTED' WHERE id=?",task);
        var before=sql.queryForMap("SELECT * FROM app.saga_tasks WHERE id=?",task);assertThat(before.get("cursor_id")).isNotNull();
        var operations=new com.example.grouppurchase.operations.infrastructure.OperationsStore(sql,tm);
        var command=new com.example.grouppurchase.operations.domain.RecoveryCommand(com.example.grouppurchase.operations.domain.RecoveryCommand.Action.RESUME_SAGA,
            new com.example.grouppurchase.operations.domain.RecoveryCommand.Target("SAGA",task,null,null,null,null,null,null,null,null),((Number)before.get("recovery_version")).longValue(),"CAUSE_FIXED","task code corrected",null);
        var accepted=operations.accept(UUID.randomUUID(),key(),command);var execution=operations.claim(accepted.requestId(),UUID.randomUUID(),null).orElseThrow();assertThat(operations.reserve(execution)).isTrue();operations.scheduleWork(execution);
        var scheduled=sql.queryForMap("SELECT * FROM app.saga_tasks WHERE id=?",task);
        for(String field:List.of("id","group_purchase_id","round_id","kind","cursor_id","retry_count"))assertThat(scheduled.get(field)).isEqualTo(before.get(field));
        UUID resumed=saga.claimTask(task);while(saga.step(task,resumed)){}
        assertThat(value("saga_tasks","state",task)).isEqualTo("FINISHED");assertThat(integer("SELECT count(*) FROM app.saga_notifications WHERE notification_type='PURCHASE_CONFIRMED'")).isEqualTo(12);invariant(s);
    }
}

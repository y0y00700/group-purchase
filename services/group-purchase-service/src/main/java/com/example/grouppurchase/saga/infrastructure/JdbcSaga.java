package com.example.grouppurchase.saga.infrastructure;

import com.example.grouppurchase.config.InboxSettings;
import com.example.grouppurchase.inbox.application.IncomingMessage;
import com.example.grouppurchase.outbox.application.StoreOutgoingMessage;
import com.example.grouppurchase.outbox.application.StoreOutgoingMessage.Kind;
import com.example.grouppurchase.saga.application.SagaStore;
import com.example.grouppurchase.saga.domain.*;
import com.example.grouppurchase.saga.domain.PaymentFact.Conflict;
import com.example.grouppurchase.saga.domain.SagaPolicy.SagaRejected;
import java.time.*;
import java.time.format.DateTimeFormatterBuilder;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.*;
import org.springframework.transaction.support.*;
import tools.jackson.databind.json.JsonMapper;
import static com.example.grouppurchase.application.RequestFailure.*;

/** All business writes lock purchase -> round -> participation -> attempts -> refund/task -> Outbox.
 * No PG/Kafka I/O. Inbox writes join its transaction; recovery uses bounded independent transactions. */
@Repository
public class JdbcSaga implements SagaStore {
    private final JdbcTemplate sql;
    private final StoreOutgoingMessage outbox;
    private final boolean enabled;
    private final TransactionTemplate tx;
    private final JsonMapper json=JsonMapper.builder().build();
    public JdbcSaga(JdbcTemplate sql,PlatformTransactionManager tm,StoreOutgoingMessage outbox,InboxSettings settings) {
        this.sql=sql; this.outbox=outbox; enabled=settings.enabled();
        tx=new TransactionTemplate(tm); tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED); tx.setTimeout(12);
    }
    private List<Map<String,Object>> rows(String q,Object... args) { return sql.queryForList(q,args); }
    private Map<String,Object> one(String q,Object... args) { return rows(q,args).stream().findFirst().orElse(null); }
    private void limits() { sql.execute("SET LOCAL lock_timeout='2s'"); sql.execute("SET LOCAL statement_timeout='10s'"); }
    private void ambient() { if(!TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("Saga requires business transaction"); limits(); }
    private <T> T transaction(java.util.function.Supplier<T> action) { return tx.execute(s->{limits(); return action.get();}); }
    private Instant now() { return sql.queryForObject("SELECT clock_timestamp()",OffsetDateTime.class).toInstant(); }
    private static Instant time(Object v) { return v==null?null:v instanceof OffsetDateTime t?t.toInstant():((java.sql.Timestamp)v).toInstant(); }
    private static Object date(Instant t) { return t==null?null:t.atOffset(ZoneOffset.UTC); }
    private static String format(Object t) { return t==null?null:new DateTimeFormatterBuilder().appendInstant(6).toFormatter().format(time(t)); }
    private static int n(Map<String,Object> row,String key) { return ((Number)row.get(key)).intValue(); }
    private static UUID id(Map<String,Object> row) { return (UUID)row.get("id"); }
    private Map<String,Object> purchase(UUID id) {
        var g=one("SELECT * FROM app.group_purchases WHERE id=? AND published_at IS NOT NULL FOR UPDATE",id);
        if(g==null)throw NOT_FOUND.exception(); return g;
    }
    private Map<String,Object> round(UUID purchase) {
        return rows("SELECT * FROM app.purchase_rounds WHERE group_purchase_id=? ORDER BY id FOR UPDATE",purchase)
                .stream().max(Comparator.comparingInt(r->n(r,"number"))).orElse(null);
    }
    private Map<String,Object> ensureRound(Map<String,Object> g) {
        var r=round(id(g)); if(r!=null)return r;
        UUID rid=UUID.randomUUID();
        sql.update("INSERT INTO app.purchase_rounds(id,group_purchase_id,number,target_quantity) VALUES (?,?,1,?)",rid,id(g),g.get("initial_recruitment_target"));
        return round(id(g));
    }
    @Override public int recruitmentRemaining(UUID purchase) {
        ambient(); var g=purchase(purchase); var r=ensureRound(g);
        return n(r,"target_quantity")-n(r,"applied_quantity");
    }
    @Override public void lockRound(UUID purchase) { ambient(); ensureRound(purchase(purchase)); }
    @Override public void applied(UUID purchase,UUID participation,int quantity) {
        ambient(); var g=purchase(purchase); var r=ensureRound(g);
        sql.update("UPDATE app.participations SET round_id=? WHERE id=?",id(r),participation);
        sql.update("UPDATE app.purchase_rounds SET applied_quantity=applied_quantity+? WHERE id=?",quantity,id(r));
        open(g,round(purchase));
    }
    /** Called by the final application commit and by recovery for legacy full recruitment. */
    private void open(Map<String,Object> g,Map<String,Object> r) {
        if(!enabled || !"RECRUITING".equals(g.get("status")) || !"RECRUITING".equals(r.get("state"))
                || n(r,"applied_quantity")<n(r,"target_quantity"))return;
        Instant t0=now(); if(!t0.isBefore(time(g.get("final_deadline"))))return;
        Instant deadline=SagaPolicy.deadline(t0,time(g.get("final_deadline")));
        sql.update("UPDATE app.purchase_rounds SET state='PAYMENT_OPEN',opened_at=?,approval_deadline=? WHERE id=?",date(t0),date(deadline),id(r));
        sql.update("UPDATE app.group_purchases SET status='PAYMENT_OPEN' WHERE id=?",id(g));
        var opened=round(id(g));
        // Stream one recipient at a time; never build a message containing the full target list.
        sql.query(connection -> {
                    var statement=connection.prepareStatement("SELECT * FROM app.participations WHERE round_id=? AND status='APPLIED' ORDER BY id");
                    statement.setObject(1,id(r)); statement.setFetchSize(50); return statement;
                },
                (org.springframework.jdbc.core.RowCallbackHandler)rs -> {
                    var p=new HashMap<String,Object>();
                    for(String key:List.of("id","buyer_id","quantity","unit_price"))p.put(key,rs.getObject(key));
                    notification(g,opened,p,"PAYMENT_OPENED");
                });
    }
    private void notification(Map<String,Object> g,Map<String,Object> r,Map<String,Object> p,String type) {
        if(one("SELECT id FROM app.saga_notifications WHERE round_id=? AND participation_id=? AND notification_type=?",id(r),id(p),type)!=null)return;
        UUID notification=UUID.randomUUID(); var payload=new LinkedHashMap<String,Object>();
        payload.put("notificationId",notification.toString()); payload.put("notificationType",type);
        payload.put("buyerId",p.get("buyer_id").toString()); payload.put("participationId",id(p).toString()); payload.put("roundId",id(r).toString());
        payload.put("openedAt",format(r.get("opened_at"))); payload.put("approvalDeadline",format(r.get("approval_deadline")));
        payload.put("amount",((Number)p.get("unit_price")).longValue()*n(p,"quantity")); payload.put("currency","KRW");
        payload.put("detailPath","/api/participations/mine/"+id(p));
        var message=outbox.store(new StoreOutgoingMessage.Input(Kind.NotificationRequested,id(g),id(p),null,null,id(g),null,payload));
        sql.update("INSERT INTO app.saga_notifications(id,round_id,participation_id,notification_type,message_id) VALUES (?,?,?,?,?)",notification,id(r),id(p),type,message.messageId());
    }
    private Map<String,Object> owned(UUID buyer,UUID participation) {
        var p=one("SELECT * FROM app.participations WHERE id=? AND buyer_id=?",participation,buyer);
        if(p==null)throw NOT_FOUND.exception(); return p;
    }
    private Map<String,Object> lockedParticipation(UUID id) {
        var p=one("SELECT * FROM app.participations WHERE id=? FOR UPDATE",id);
        if(p==null)throw new Conflict("PARTICIPATION_MISSING"); return p;
    }
    private List<Map<String,Object>> attempts(UUID participation) {
        return rows("SELECT * FROM app.saga_payment_attempts WHERE participation_id=? ORDER BY id FOR UPDATE",participation);
    }
    private Map<String,Object> latest(List<Map<String,Object>> attempts) {
        return attempts.stream().max(Comparator.<Map<String,Object>,Instant>comparing(a->time(a.get("accepted_at")))
                .thenComparing(a->id(a).toString())).orElse(null);
    }
    @Override public Receipt request(UUID buyer,UUID participation,String key) {
        ambient(); var discovered=owned(buyer,participation); var g=purchase((UUID)discovered.get("group_purchase_id"));
        var r=ensureRound(g); var p=lockedParticipation(participation); var history=attempts(participation);
        int inserted=sql.update("""
            INSERT INTO app.saga_payment_idempotency(buyer_id,idempotency_key,fingerprint_version,participation_id)
            VALUES (?,?,1,?) ON CONFLICT DO NOTHING
            """,buyer,key,participation);
        if(inserted==0) {
            var stored=one("SELECT * FROM app.saga_payment_idempotency WHERE buyer_id=? AND idempotency_key=?",buyer,key);
            if(!participation.equals(stored.get("participation_id")))throw IDEMPOTENCY_KEY_CONFLICT.exception();
            if(stored.get("payment_attempt_id")==null)throw new IllegalStateException("Committed empty payment receipt");
            return new Receipt((UUID)stored.get("payment_attempt_id"),(String)stored.get("response_body"),(String)stored.get("response_location"));
        }
        var a=latest(history);
        if(a==null || "APPLIED".equals(a.get("progress"))) {
            String block=blocking(g,r,p,a,now()); if(block!=null)throw new SagaRejected(block);
            SagaPolicy.capacity(n(g,"base_quantity"),n(g,"paid_quantity"),n(g,"reserved_quantity"),n(p,"quantity"));
            UUID attempt=UUID.randomUUID();
            sql.update("""
                INSERT INTO app.saga_payment_attempts(id,participation_id,round_id,group_purchase_id,amount,currency,quantity,approval_deadline)
                VALUES (?,?,?,?,?,'KRW',?,?)
                """,attempt,participation,id(r),id(g),((Number)p.get("unit_price")).longValue()*n(p,"quantity"),n(p,"quantity"),r.get("approval_deadline"));
            sql.update("UPDATE app.group_purchases SET reserved_quantity=reserved_quantity+? WHERE id=?",n(p,"quantity"),id(g));
            a=one("SELECT * FROM app.saga_payment_attempts WHERE id=?",attempt);
            command(g,p,a,null,Kind.PaymentApprovalRequested,null);
        }
        String location="/api/payment-attempts/mine/"+id(a);
        String body=json.writeValueAsString(Map.of("paymentAttemptId",id(a),"detailPath",location));
        sql.update("""
            UPDATE app.saga_payment_idempotency SET payment_attempt_id=?,response_body=?,response_location=? WHERE buyer_id=? AND idempotency_key=?
            """,id(a),body,location,buyer,key);
        return new Receipt(id(a),body,location);
    }
    private String blocking(Map<String,Object> g,Map<String,Object> r,Map<String,Object> p,Map<String,Object> a,Instant now) {
        if(!enabled)return "PAYMENT_PROCESSING_DISABLED";
        if("CONFIRMED".equals(g.get("status")))return "PURCHASE_ALREADY_CONFIRMED";
        if(a!=null && "APPROVED".equals(a.get("result")))return "PAYMENT_ALREADY_APPLIED";
        if(!"APPLIED".equals(p.get("status")))return "PARTICIPATION_NOT_PAYABLE";
        if(!"PAYMENT_OPEN".equals(g.get("status")) || !id(r).equals(p.get("round_id")) || r.get("approval_deadline")==null
                || !now.isBefore(time(r.get("approval_deadline"))))return "PAYMENT_WINDOW_CLOSED";
        if(a!=null && !"APPLIED".equals(a.get("progress")))return "PAYMENT_IN_PROGRESS";
        return null;
    }
    private void command(Map<String,Object> g,Map<String,Object> p,Map<String,Object> a,UUID refund,Kind kind,String reason) {
        var payload=new LinkedHashMap<String,Object>();
        if(kind!=Kind.PaymentApprovalStopRequested) { payload.put("amount",a.get("amount")); payload.put("currency","KRW"); }
        if(kind==Kind.PaymentApprovalRequested)payload.put("approvalDeadline",format(a.get("approval_deadline")));
        else payload.put("reasonCode",reason);
        outbox.store(new StoreOutgoingMessage.Input(kind,id(g),id(p),id(a),refund,id(g),null,payload));
    }
    private void stop(Map<String,Object> g,Map<String,Object> p,Map<String,Object> a,String reason) {
        if(a==null || "APPLIED".equals(a.get("progress")) || Boolean.TRUE.equals(a.get("stop_requested")))return;
        sql.update("UPDATE app.saga_payment_attempts SET stop_requested=true,progress='CHECKING_RESULT',updated_at=clock_timestamp() WHERE id=?",id(a));
        command(g,p,a,null,Kind.PaymentApprovalStopRequested,reason);
    }
    private void cancelApplied(Map<String,Object> r,Map<String,Object> p) {
        if(!"APPLIED".equals(p.get("status")))return;
        sql.update("UPDATE app.participations SET status='CANCELLED',cancelled_at=greatest(applied_at,clock_timestamp()) WHERE id=?",id(p));
        sql.update("UPDATE app.purchase_rounds SET applied_quantity=applied_quantity-? WHERE id=?",n(p,"quantity"),p.get("round_id"));
    }
    private void refund(Map<String,Object> g,Map<String,Object> r,Map<String,Object> p,Map<String,Object> a,String reason) {
        var existing=one("SELECT * FROM app.saga_refunds WHERE payment_attempt_id=? FOR UPDATE",id(a));
        if(existing!=null)return;
        if(!"APPROVED".equals(a.get("result")) || a.get("pg_operation_id")==null)throw new Conflict("REFUND_WITHOUT_APPROVAL");
        UUID refund=UUID.randomUUID();
        sql.update("INSERT INTO app.saga_refunds(id,payment_attempt_id,amount,currency,approval_operation_id,reason_code) VALUES (?,?,?,'KRW',?,?)",
                refund,id(a),a.get("amount"),a.get("pg_operation_id"),reason);
        if("PAID".equals(p.get("status"))) {
            sql.update("UPDATE app.group_purchases SET paid_quantity=paid_quantity-? WHERE id=?",n(p,"quantity"),id(g));
            if("RECRUITING".equals(g.get("status")))sql.update("UPDATE app.purchase_rounds SET target_quantity=target_quantity+? WHERE id=?",n(p,"quantity"),id(r));
        }
        cancelApplied(r,p);
        sql.update("UPDATE app.participations SET status='REFUND_PENDING',cancelled_at=coalesce(cancelled_at,greatest(applied_at,clock_timestamp())) WHERE id=?",id(p));
        command(g,p,a,refund,Kind.PaymentRefundRequested,reason);
    }
    @Override public void cancel(UUID purchase,UUID participation) {
        ambient(); var g=purchase(purchase); var r=ensureRound(g); var p=lockedParticipation(participation); var a=latest(attempts(participation));
        if("CONFIRMED".equals(g.get("status")))throw new SagaRejected("PURCHASE_ALREADY_CONFIRMED");
        if(!Set.of("APPLIED","PAID").contains((String)p.get("status")))throw new SagaRejected("PARTICIPATION_ALREADY_CANCELLED");
        if("PAID".equals(p.get("status")))refund(g,r,p,a,"BUYER_CANCELLED");
        else { cancelApplied(r,p); stop(g,p,a,"BUYER_CANCELLED"); }
        notification(g,r,p,"BUYER_CANCELLED");
    }
    @Override public void result(IncomingMessage m) {
        ambient(); boolean isRefund=m.type().equals("PaymentRefundResultReported");
        if(!isRefund && !m.type().equals("PaymentApprovalResultReported"))throw new Conflict("RESULT_TYPE_MISMATCH");
        var fact=PaymentFact.parse(m.payload(),isRefund);
        var g=purchase(m.groupPurchaseId()); var r=ensureRound(g); var p=lockedParticipation(m.participationId());
        var history=attempts(id(p)); var a=history.stream().filter(v->id(v).equals(m.businessId())).findFirst().orElseThrow(()->new Conflict("ATTEMPT_MISSING"));
        if(!id(g).equals(a.get("group_purchase_id")) || !id(g).equals(p.get("group_purchase_id")) || !id(p).equals(a.get("participation_id")))throw new Conflict("RESULT_CONTEXT_CONFLICT");
        if(m.sequence()==null || m.sequence()<1)throw new Conflict("RESULT_SEQUENCE_INVALID");
        if(fact.amount()!=null && (fact.amount().longValue()!=((Number)a.get("amount")).longValue() || !"KRW".equals(fact.currency())))throw new Conflict("RESULT_AMOUNT_CONFLICT");
        if(isRefund) { refundResult(m,fact,g,p,a); return; }
        if(m.refundId()!=null)throw new Conflict("UNEXPECTED_REFUND_ID");
        if(fact.deadline()!=null && !fact.deadline().equals(time(a.get("approval_deadline"))))throw new Conflict("RESULT_DEADLINE_CONFLICT");
        if(a.get("pg_operation_id")!=null && fact.operationId()!=null && !a.get("pg_operation_id").equals(fact.operationId()))throw new Conflict("APPROVAL_FACT_CONFLICT");
        String old=(String)a.get("result");
        if(old!=null && !old.equals("UNKNOWN")) {
            if(!fact.result().equals("UNKNOWN") && (!old.equals(fact.result()) || !Objects.equals(a.get("pg_operation_id"),fact.operationId())
                    || !Objects.equals(time(a.get("approved_at")),fact.completedAt())))throw new Conflict("APPROVAL_FACT_CONFLICT");
            observe("saga_payment_attempts",id(a),m); return;
        }
        applyApprovalResult(m,fact,a);
        observe("saga_payment_attempts",id(a),m);
        if(fact.result().equals("UNKNOWN"))return;
        if(!"HELD".equals(a.get("reservation")))throw new Conflict("UNEXPECTED_RESERVATION_STATE");
        boolean valid=fact.result().equals("APPROVED") && SagaPolicy.validApproval(fact.completedAt(),time(a.get("approval_deadline")),
                !"APPLIED".equals(p.get("status")),(String)g.get("status"));
        sql.update("UPDATE app.group_purchases SET reserved_quantity=reserved_quantity-?,paid_quantity=paid_quantity+? WHERE id=?",n(a,"quantity"),valid?n(a,"quantity"):0,id(g));
        sql.update("UPDATE app.saga_payment_attempts SET reservation=? WHERE id=?",valid?"CONVERTED":"RELEASED",id(a));
        if(valid) {
            sql.update("UPDATE app.participations SET status='PAID' WHERE id=?",id(p));
            sql.update("UPDATE app.purchase_rounds SET applied_quantity=applied_quantity-? WHERE id=?",n(p,"quantity"),p.get("round_id"));
            g=purchase(id(g));
            if(n(g,"paid_quantity")==n(g,"base_quantity"))decide(g,r,"CONFIRMED","CONFIRM");
        } else if(fact.result().equals("APPROVED")) {
            a=one("SELECT * FROM app.saga_payment_attempts WHERE id=?",id(a));
            String reason="EXPIRED".equals(g.get("status"))?"PURCHASE_EXPIRED":"CONFIRMED".equals(g.get("status"))?"PURCHASE_CONFIRMED":
                    "CANCELLED".equals(p.get("status"))?"BUYER_CANCELLED":"ROUND_CLOSED";
            refund(g,r,p,a,reason);
        }
    }
    private void applyApprovalResult(IncomingMessage m,PaymentFact fact,Map<String,Object> a) {
         sql.update("""
             UPDATE app.saga_payment_attempts SET result=?,pg_operation_id=coalesce(?,pg_operation_id),approved_at=?,progress=?,updated_at=clock_timestamp(),
               result_applied_at=CASE WHEN ?='UNKNOWN' THEN result_applied_at ELSE coalesce(result_applied_at,clock_timestamp()) END,
               terminal_payload=CASE WHEN ?='UNKNOWN' THEN terminal_payload ELSE ?::jsonb END WHERE id=?
             """,fact.result(),fact.operationId(),date(fact.completedAt()),fact.result().equals("UNKNOWN")?"CHECKING_RESULT":"APPLIED",fact.result(),fact.result(),json.writeValueAsString(m.payload()),id(a));
    }
    private void observe(String table,UUID id,IncomingMessage m) {
        // Keep the highest sequence and its payload together. Every original observation remains in Inbox.
        sql.update("UPDATE app."+table+" SET last_sequence=greatest(coalesce(last_sequence,0),?),last_payload=CASE WHEN ?>=coalesce(last_sequence,0) THEN ?::jsonb ELSE last_payload END WHERE id=?",
                m.sequence(),m.sequence(),json.writeValueAsString(m.payload()),id);
    }
    private void refundResult(IncomingMessage m,PaymentFact fact,Map<String,Object> g,Map<String,Object> p,Map<String,Object> a) {
        var r=one("SELECT * FROM app.saga_refunds WHERE payment_attempt_id=? FOR UPDATE",id(a));
        if(r==null || !id(r).equals(m.refundId()))throw new Conflict("REFUND_CONTEXT_CONFLICT");
        if(!r.get("approval_operation_id").equals(fact.approvalOperationId()))throw new Conflict("REFUND_APPROVAL_CONFLICT");
        if(r.get("pg_operation_id")!=null && fact.operationId()!=null && !r.get("pg_operation_id").equals(fact.operationId()))throw new Conflict("REFUND_FACT_CONFLICT");
        if("REFUNDED".equals(r.get("progress"))) {
            if(fact.result().equals("REFUNDED") && (!Objects.equals(r.get("pg_operation_id"),fact.operationId()) || !Objects.equals(time(r.get("refunded_at")),fact.completedAt())))throw new Conflict("REFUND_FACT_CONFLICT");
            observe("saga_refunds",id(r),m); return;
        }
        boolean done=fact.result().equals("REFUNDED");
        sql.update("UPDATE app.saga_refunds SET progress=?,pg_operation_id=coalesce(?,pg_operation_id),refunded_at=?,result_applied_at=CASE WHEN ? THEN coalesce(result_applied_at,clock_timestamp()) ELSE result_applied_at END,terminal_payload=CASE WHEN ? THEN ?::jsonb ELSE terminal_payload END WHERE id=?",
                done?"REFUNDED":"CHECKING_RESULT",fact.operationId(),date(fact.completedAt()),done,done,json.writeValueAsString(m.payload()),id(r));
        observe("saga_refunds",id(r),m);
        if(done)sql.update("UPDATE app.participations SET status='REFUNDED' WHERE id=? AND status='REFUND_PENDING'",id(p));
    }
    private void decide(Map<String,Object> g,Map<String,Object> r,String status,String kind) {
        if(Set.of("CONFIRMED","EXPIRED").contains((String)g.get("status")))return;
        sql.update("UPDATE app.group_purchases SET status=?,decided_at=clock_timestamp() WHERE id=?",status,id(g));
        sql.update("UPDATE app.purchase_rounds SET state='CHECKING_RESULTS' WHERE id=?",id(r));
        task(g,r,kind);
    }
    private void task(Map<String,Object> g,Map<String,Object> r,String kind) {
        sql.update("INSERT INTO app.saga_tasks(id,group_purchase_id,round_id,kind) VALUES (?,?,?,?) ON CONFLICT(round_id,kind) DO NOTHING",UUID.randomUUID(),id(g),id(r),kind);
    }
    @Override public Map<String,Object> participationDetail(UUID buyer,UUID participation) {
        var p=owned(buyer,participation);
        var g=one("SELECT * FROM app.group_purchases WHERE id=?",p.get("group_purchase_id"));
        var r=one("SELECT * FROM app.purchase_rounds WHERE group_purchase_id=? ORDER BY number DESC LIMIT 1",id(g));
        var a=one("SELECT * FROM app.saga_payment_attempts WHERE participation_id=? ORDER BY accepted_at DESC,id DESC LIMIT 1",id(p));
        var d=new LinkedHashMap<String,Object>();
        String physical=(String)p.get("status"); String effective=physical;
        if("CONFIRMED".equals(g.get("status"))) {
            if(physical.equals("PAID"))effective="CONFIRMED";
            else if(physical.equals("APPLIED"))effective="CANCELLED";
        } else if("EXPIRED".equals(g.get("status"))) {
            if(physical.equals("PAID"))effective="REFUND_PENDING";
            else if(physical.equals("APPLIED"))effective="CANCELLED";
        }
        d.put("status",effective); d.put("purchaseStatus",g.get("status")); d.put("cleanupPending",!effective.equals(physical));
        d.put("cancelledAt",format(p.get("cancelled_at")));
        d.put("roundId",r==null?null:id(r)); d.put("roundNumber",r==null?null:r.get("number"));
        d.put("openedAt",r==null?null:format(r.get("opened_at"))); d.put("approvalDeadline",r==null?null:format(r.get("approval_deadline")));
        String block=r==null?"PAYMENT_WINDOW_CLOSED":blocking(g,r,p,a,now());
        d.put("paymentAllowed",block==null); d.put("retryAllowed",block==null && a!=null); d.put("blockingReason",block);
        d.put("latestPaymentAttemptId",a==null?null:id(a)); d.put("paymentAttemptPath",a==null?null:"/api/payment-attempts/mine/"+id(a));
        return d;
    }
    @Override public Map<String,Object> attemptDetail(UUID buyer,UUID attempt) {
        var a=one("SELECT a.* FROM app.saga_payment_attempts a JOIN app.participations p ON p.id=a.participation_id WHERE a.id=? AND p.buyer_id=?",attempt,buyer);
        if(a==null)throw NOT_FOUND.exception();
        var d=new LinkedHashMap<String,Object>(participationDetail(buyer,(UUID)a.get("participation_id")));
        d.put("paymentAttemptId",id(a)); d.put("participationId",a.get("participation_id")); d.put("groupPurchaseId",a.get("group_purchase_id"));
        d.put("roundId",a.get("round_id")); d.put("approvalDeadline",format(a.get("approval_deadline")));
        var attemptRound=one("SELECT * FROM app.purchase_rounds WHERE id=?",a.get("round_id"));
        d.put("roundNumber",attemptRound.get("number")); d.put("openedAt",format(attemptRound.get("opened_at")));
        for(String key:List.of("amount","currency","progress","result","reservation"))d.put(key,a.get(key));
        d.put("acceptedAt",format(a.get("accepted_at"))); d.put("updatedAt",format(a.get("updated_at"))); d.put("approvedAt",format(a.get("approved_at")));
        var refund=one("SELECT * FROM app.saga_refunds WHERE payment_attempt_id=?",attempt);
        d.put("refundId",refund==null?null:id(refund)); d.put("refundProgress",refund==null?null:refund.get("progress"));
        d.put("refundedAt",refund==null?null:format(refund.get("refunded_at")));
        return d;
    }
    // Recovery never depends on a buyer polling a page. Decision and each target commit separately.
    @Override public void recover() {
        if(sql.queryForObject("SELECT to_regclass('app.saga_tasks') IS NULL",Boolean.class))return;
        long end=System.nanoTime()+Duration.ofSeconds(10).toNanos();
        for(var candidate:rows("""
            SELECT id FROM app.group_purchases WHERE status IN ('RECRUITING','PAYMENT_OPEN','CHECKING_RESULTS')
                AND NOT saga_suspended AND saga_next_at<=clock_timestamp() ORDER BY saga_next_at,id LIMIT 50
            """)) {
            if(System.nanoTime()>end)break;
            UUID purchase=(UUID)candidate.get("id");
            try { transaction(()->{
                drive(purchase);
                sql.update("UPDATE app.group_purchases SET saga_next_at=clock_timestamp()+interval '1 second',saga_error_code=NULL WHERE id=?",purchase);
                return null;
            }); }
            catch(RuntimeException e) {
                try { transaction(()->{
                    var g=purchase(purchase); long retry=((Number)g.get("saga_retry_count")).longValue()+1;
                    long base=Math.min(60000,1000L<<Math.min(6,retry-1));
                    sql.update("UPDATE app.group_purchases SET saga_retry_count=?,saga_error_code=?,saga_suspended=?,saga_next_at=clock_timestamp()+(? * interval '1 millisecond') WHERE id=?",
                            retry,e instanceof Conflict?e.getMessage():e.getClass().getSimpleName(),e instanceof Conflict || e instanceof IllegalStateException,
                            base+ThreadLocalRandom.current().nextLong(base/5+1),purchase); return null;
                }); } catch(RuntimeException unavailable) { log(unavailable); }
            }
        }
        int remaining=50;
        for(var t:rows("""
            SELECT * FROM app.saga_tasks WHERE (state='READY' AND next_attempt_at<=clock_timestamp())
              OR (state='IN_FLIGHT' AND claim_until<=clock_timestamp()) ORDER BY next_attempt_at,id LIMIT 50
            """)) {
            if(remaining<=0 || System.nanoTime()>end)break;
            UUID token;
            try { token=claimTask(id(t)); } catch(RuntimeException e) { log(e); continue; }
            if(token==null)continue;
            try {
                boolean more=true;
                while(more && remaining-->0 && System.nanoTime()<end)more=step(id(t),token);
                if(more)releaseTask(id(t),token,null);
            } catch(RuntimeException e) { try { releaseTask(id(t),token,e); } catch(RuntimeException save) { log(save); } }
        }
    }
    private static void log(RuntimeException e) {
        org.slf4j.LoggerFactory.getLogger(JdbcSaga.class).atWarn().addKeyValue("errorCode",e.getClass().getSimpleName()).log("saga_recovery_retry");
    }
    private void drive(UUID purchase) {
        var g=purchase(purchase); var r=ensureRound(g); Instant current=now();
        if("RECRUITING".equals(g.get("status"))) {
            if(!current.isBefore(time(g.get("final_deadline"))))decide(g,r,"EXPIRED","EXPIRE");
            else open(g,r);
        } else if("PAYMENT_OPEN".equals(g.get("status")) && !current.isBefore(time(r.get("approval_deadline")))) {
            sql.update("UPDATE app.group_purchases SET status='CHECKING_RESULTS' WHERE id=?",id(g));
            sql.update("UPDATE app.purchase_rounds SET state='CHECKING_RESULTS' WHERE id=?",id(r)); task(g,r,"CLOSE");
        } else if("CHECKING_RESULTS".equals(g.get("status"))) {
            // Unresolved, already cancelled payments do not prevent a final failure decision.
            int affecting=sql.queryForObject("""
                SELECT count(*) FROM app.saga_payment_attempts a JOIN app.participations p ON p.id=a.participation_id
                WHERE a.group_purchase_id=? AND a.reservation='HELD' AND p.status='APPLIED'
                """,Integer.class,id(g));
            if(!current.isBefore(time(g.get("final_deadline"))) && affecting==0)decide(g,r,"EXPIRED","EXPIRE");
        }
    }
    public UUID claimTask(UUID taskId) {
        return transaction(()->{
            var discovered=one("SELECT * FROM app.saga_tasks WHERE id=?",taskId); if(discovered==null)return null;
            purchase((UUID)discovered.get("group_purchase_id")); round((UUID)discovered.get("group_purchase_id"));
            var t=one("""
                SELECT *,((state='READY' AND next_attempt_at<=clock_timestamp()) OR (state='IN_FLIGHT' AND claim_until<=clock_timestamp())) AS due
                FROM app.saga_tasks WHERE id=? FOR UPDATE
                """,taskId);
            if(!Boolean.TRUE.equals(t.get("due")))return null;
            UUID token=UUID.randomUUID();
            sql.update("UPDATE app.saga_executions SET outcome='EXPIRED',finished_at=clock_timestamp() WHERE task_id=? AND outcome='IN_FLIGHT'",taskId);
            sql.update("UPDATE app.saga_tasks SET state='IN_FLIGHT',claim_id=?,claim_until=clock_timestamp()+interval '60 seconds' WHERE id=?",token,taskId);
            sql.update("INSERT INTO app.saga_executions(claim_id,task_id,cursor_id) VALUES (?,?,?)",token,taskId,t.get("cursor_id"));
            return token;
        });
    }
    private boolean fence(UUID task,UUID token) {
        var t=one("SELECT *,claim_until>clock_timestamp() AS valid FROM app.saga_tasks WHERE id=? FOR UPDATE",task);
        return "IN_FLIGHT".equals(t.get("state")) && token.equals(t.get("claim_id")) && Boolean.TRUE.equals(t.get("valid"));
    }
    public boolean step(UUID taskId,UUID token) {
        return transaction(()->{
            var t=one("SELECT * FROM app.saga_tasks WHERE id=?",taskId); if(t==null)return false;
            var g=purchase((UUID)t.get("group_purchase_id")); var r=round(id(g));
            if(!id(r).equals(t.get("round_id"))) { if(fence(taskId,token))finishTask(taskId,token); return false; }
            var target=one("""
                SELECT * FROM app.participations WHERE group_purchase_id=? AND (?::uuid IS NULL OR id>?::uuid)
                ORDER BY id LIMIT 1 FOR UPDATE
                """,id(g),t.get("cursor_id"),t.get("cursor_id"));
            var a=target==null?null:latest(attempts(id(target)));
            if(target!=null && a!=null)one("SELECT * FROM app.saga_refunds WHERE payment_attempt_id=? FOR UPDATE",id(a));
            if(!fence(taskId,token))return false;
            if(target==null) {
                if("CLOSE".equals(t.get("kind")) && "CHECKING_RESULTS".equals(g.get("status"))) {
                    int held=n(g,"reserved_quantity");
                    if(held>0) {
                        sql.update("UPDATE app.saga_tasks SET cursor_id=NULL WHERE id=?",taskId);
                        releaseLocked(taskId,token,null); return false;
                    }
                    if(!now().isBefore(time(g.get("final_deadline"))))decide(g,r,"EXPIRED","EXPIRE");
                    else {
                        sql.update("UPDATE app.purchase_rounds SET state='CLOSED',closed_at=clock_timestamp() WHERE id=?",id(r));
                        sql.update("INSERT INTO app.purchase_rounds(id,group_purchase_id,number,target_quantity) VALUES (?,?,?,?)",UUID.randomUUID(),id(g),n(r,"number")+1,n(g,"base_quantity")-n(g,"paid_quantity"));
                        sql.update("UPDATE app.group_purchases SET status='RECRUITING' WHERE id=?",id(g));
                    }
                } else if(!"CLOSE".equals(t.get("kind"))) {
                    sql.update("UPDATE app.purchase_rounds SET state='CLOSED',closed_at=coalesce(closed_at,clock_timestamp()) WHERE id=?",id(r));
                }
                finishTask(taskId,token); return false;
            }
            String kind=(String)t.get("kind");
            // A final decision supersedes a close task, including one claimed before that decision.
            if("CONFIRMED".equals(g.get("status")))kind="CONFIRM";
            else if("EXPIRED".equals(g.get("status")))kind="EXPIRE";
            String reason=kind.equals("CONFIRM")?"PURCHASE_CONFIRMED":kind.equals("EXPIRE")?"PURCHASE_EXPIRED":"ROUND_CLOSED";
            if(kind.equals("CONFIRM") && "PAID".equals(target.get("status")))sql.update("UPDATE app.participations SET status='CONFIRMED' WHERE id=?",id(target));
            else if(kind.equals("EXPIRE") && "PAID".equals(target.get("status")))refund(g,r,target,a,reason);
            else if("APPLIED".equals(target.get("status"))) {
                // Retain still-effective pending approvals until actual results decide the round.
                if(kind.equals("CLOSE") && a!=null && !"APPLIED".equals(a.get("progress")))stop(g,target,a,reason);
                else { cancelApplied(r,target); stop(g,target,a,reason); }
            } else stop(g,target,a,reason);
            if(!kind.equals("CLOSE"))notification(g,r,target,reason);
            sql.update("UPDATE app.saga_tasks SET cursor_id=? WHERE id=?",id(target),taskId);
            sql.update("UPDATE app.saga_executions SET cursor_id=? WHERE claim_id=?",id(target),token);
            return true;
        });
    }
    private void finishTask(UUID task,UUID token) {
        sql.update("UPDATE app.saga_tasks SET state='FINISHED',claim_id=NULL,claim_until=NULL WHERE id=?",task);
        sql.update("UPDATE app.saga_executions SET outcome='FINISHED',finished_at=clock_timestamp() WHERE claim_id=?",token);
    }
    private void releaseTask(UUID taskId,UUID token,RuntimeException error) {
        transaction(()->{
            var t=one("SELECT * FROM app.saga_tasks WHERE id=?",taskId);
            purchase((UUID)t.get("group_purchase_id")); round((UUID)t.get("group_purchase_id"));
            if(fence(taskId,token))releaseLocked(taskId,token,error); return null;
        });
    }
    private void releaseLocked(UUID task,UUID token,RuntimeException error) {
        var t=one("SELECT * FROM app.saga_tasks WHERE id=?",task);
        long retry=((Number)t.get("retry_count")).longValue()+(error==null?0:1);
        long base=error==null?1000:Math.min(60000,1000L<<Math.min(6,retry-1));
        long delay=base+ThreadLocalRandom.current().nextLong(base/5+1);
        boolean suspended=error instanceof Conflict || error instanceof IllegalStateException;
        String code=error==null?null:error instanceof Conflict?error.getMessage():error.getClass().getSimpleName();
        sql.update("""
            UPDATE app.saga_tasks SET state=?,claim_id=NULL,claim_until=NULL,retry_count=?,last_error_code=?,
            next_attempt_at=clock_timestamp()+(? * interval '1 millisecond') WHERE id=?
            """,suspended?"SUSPENDED":"READY",retry,code,delay,task);
        sql.update("UPDATE app.saga_executions SET outcome=?,error_code=?,finished_at=clock_timestamp() WHERE claim_id=?",suspended?"SUSPENDED":"RETRY",code,token);
    }
}

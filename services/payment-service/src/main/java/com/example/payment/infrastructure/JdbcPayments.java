package com.example.payment.infrastructure;

import com.example.payment.application.PaymentStore;
import com.example.payment.application.outbox.StoreOutgoingMessage;
import com.example.payment.domain.PaymentCommand;
import java.time.*;
import java.time.format.DateTimeFormatterBuilder;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.*;
import org.springframework.transaction.support.*;

@Repository
public class JdbcPayments implements PaymentStore {
    private final JdbcTemplate sql;
    private final StoreOutgoingMessage outbox;
    private final TransactionTemplate tx;
    public JdbcPayments(JdbcTemplate sql, PlatformTransactionManager transactions, StoreOutgoingMessage outbox) {
        this.sql=sql; this.outbox=outbox; tx=new TransactionTemplate(transactions);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setTimeout(5);
    }
    private <T> T transaction(java.util.function.Supplier<T> work) {
        return tx.execute(s->{ sql.execute("SET LOCAL statement_timeout='4s'"); sql.execute("SET LOCAL lock_timeout='2s'"); return work.get(); });
    }
    private List<Map<String,Object>> rows(String query,Object... args) { return sql.queryForList(query,args); }
    private Map<String,Object> attempt(UUID id) {
        return rows("SELECT * FROM app.payment_attempts WHERE payment_attempt_id=? FOR UPDATE",id).getFirst();
    }
    private Map<String,Object> refund(UUID id) {
        return rows("SELECT * FROM app.payment_refunds WHERE payment_attempt_id=? FOR UPDATE",id).stream().findFirst().orElse(null);
    }
    private Instant instant(Object value) {
        return value==null?null: value instanceof OffsetDateTime t?t.toInstant():((java.sql.Timestamp)value).toInstant();
    }
    private Object date(Instant t) { return t==null?null:OffsetDateTime.ofInstant(t,ZoneOffset.UTC); }

    /** Called synchronously by InboxProcessor after registering the message, in that same DB transaction. */
    @Override public void accept(PaymentCommand c) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("Payment acceptance requires Inbox transaction");
        sql.update("""
            INSERT INTO app.payment_attempts(payment_attempt_id,group_purchase_id,participation_id,correlation_id,causation_id)
            VALUES (?,?,?,?,?) ON CONFLICT DO NOTHING
            """,c.paymentAttemptId(),c.groupPurchaseId(),c.participationId(),c.correlationId(),c.messageId());
        var a=attempt(c.paymentAttemptId()); var r=refund(c.paymentAttemptId());
        Long amount=(Long)a.get("amount"); String currency=(String)a.get("currency");
        if(amount==null && r!=null) { amount=(Long)r.get("amount"); currency=(String)r.get("currency"); }
        c.match((UUID)a.get("group_purchase_id"),(UUID)a.get("participation_id"),amount,currency,
                instant(a.get("approval_deadline")),r==null?null:(UUID)r.get("refund_id"));
        UUID refundId=null;
        if(c.type().equals("PaymentApprovalRequested")) {
            if(a.get("amount")==null) {
                sql.update("UPDATE app.payment_attempts SET amount=?,currency=?,approval_deadline=?,correlation_id=?,causation_id=? WHERE payment_attempt_id=?",
                        c.amount(),c.currency(),date(c.approvalDeadline()),c.correlationId(),c.messageId(),c.paymentAttemptId());
            }
            if(!Boolean.TRUE.equals(a.get("stop_requested"))) createOperation(c.paymentAttemptId(),c.paymentAttemptId(),"APPROVAL");
        } else if(c.type().equals("PaymentApprovalStopRequested")) {
            sql.update("UPDATE app.payment_attempts SET stop_requested=true WHERE payment_attempt_id=?",c.paymentAttemptId());
            var operations=rows("SELECT * FROM app.payment_operations WHERE business_id=? AND kind='APPROVAL' FOR UPDATE",c.paymentAttemptId());
            if(operations.isEmpty() || !Boolean.TRUE.equals(operations.getFirst().get("external_started"))) {
                sql.update("UPDATE app.payment_operations SET state='FINISHED',claim_id=NULL,claim_until=NULL WHERE business_id=? AND kind='APPROVAL'",c.paymentAttemptId());
                setResult(c.paymentAttemptId(),null,new Outcome("STOPPED_BEFORE_APPROVAL",null,null,null,false,false,"STOP_BEFORE_START"));
            } else if(Set.of("APPROVED","DECLINED").contains(Objects.toString(a.get("result"),""))) {
                // A stop cannot replace a PG fact. Re-report the known fact once per newly accepted stop message.
                emit(attempt(c.paymentAttemptId()),null);
            }
        } else {
            refundId=c.refundId();
            if(Set.of("DECLINED","STOPPED_BEFORE_APPROVAL").contains(Objects.toString(a.get("result"),"")))
                throw new PaymentCommand.Conflict("REFUND_WITHOUT_APPROVAL");
            var collision=rows("SELECT payment_attempt_id FROM app.payment_refunds WHERE refund_id=?",refundId);
            if(!collision.isEmpty() && !c.paymentAttemptId().equals(collision.getFirst().get("payment_attempt_id")))
                throw new PaymentCommand.Conflict("REFUND_ID_CONFLICT");
            if(r==null) sql.update("""
                INSERT INTO app.payment_refunds(refund_id,payment_attempt_id,amount,currency,correlation_id,causation_id)
                VALUES (?,?,?,?,?,?)
                """,refundId,c.paymentAttemptId(),c.amount(),c.currency(),c.correlationId(),c.messageId());
            createOperation(refundId,c.paymentAttemptId(),"REFUND");
        }
        sql.update("INSERT INTO app.payment_intents(message_id,payment_attempt_id,refund_id,command_type,reason_code) VALUES (?,?,?,?,?) ON CONFLICT DO NOTHING",
                c.messageId(),c.paymentAttemptId(),refundId,c.type(),c.reasonCode());
    }
    private void createOperation(UUID business, UUID payment, String kind) {
        sql.update("INSERT INTO app.payment_operations(business_id,payment_attempt_id,kind,pg_key) VALUES (?,?,?,?) ON CONFLICT DO NOTHING",
                business,payment,kind,(kind.equals("APPROVAL")?"approval:":"refund:")+business);
    }

    /** DB time, persisted retry schedule and expired leases are shared by every instance and restart. */
    @Override public List<Candidate> due() {
        return sql.query("""
            SELECT business_id,payment_attempt_id,kind FROM app.payment_operations
            WHERE (state='READY' AND next_attempt_at<=clock_timestamp())
               OR (state='IN_FLIGHT' AND claim_until<=clock_timestamp())
            ORDER BY next_attempt_at,business_id LIMIT 100
            """,(rs,n)->new Candidate(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getString(3)));
    }

    @Override public Optional<Claim> claim(Candidate candidate, Duration lease) {
        if(lease.toMillis()<1000) throw new IllegalArgumentException("Lease must be at least one second");
        return transaction(()->{
            // All writers lock approval -> refund -> operation, including a refund claim.
            var locked=rows("SELECT * FROM app.payment_attempts WHERE payment_attempt_id=? FOR UPDATE SKIP LOCKED",candidate.paymentAttemptId());
            if(locked.isEmpty()) return Optional.empty();
            var a=locked.getFirst(); var r=refund(candidate.paymentAttemptId());
            var operations=rows("""
                SELECT *,((state='READY' AND next_attempt_at<=clock_timestamp()) OR
                    (state='IN_FLIGHT' AND claim_until<=clock_timestamp())) AS due
                FROM app.payment_operations WHERE business_id=? AND payment_attempt_id=? AND kind=? FOR UPDATE
                """,candidate.businessId(),candidate.paymentAttemptId(),candidate.kind());
            if(operations.isEmpty()) return Optional.empty();
            var op=operations.getFirst(); if(!Boolean.TRUE.equals(op.get("due"))) return Optional.empty();
            String kind=(String)op.get("kind"); boolean approval=kind.equals("APPROVAL");
            boolean deadlinePassed=approval && a.get("approval_deadline")!=null
                    && !sql.queryForObject("SELECT clock_timestamp() < ?",Boolean.class,a.get("approval_deadline"));
            if(approval && (Boolean.TRUE.equals(a.get("stop_requested")) || deadlinePassed) && !Boolean.TRUE.equals(op.get("external_started"))) {
                String reason=deadlinePassed?"DEADLINE_BEFORE_START":"STOP_BEFORE_START";
                if(deadlinePassed)sql.update("INSERT INTO app.payment_deadline_decisions(payment_attempt_id,approval_deadline,reason_code) VALUES (?,?,'DEADLINE_BEFORE_START') ON CONFLICT DO NOTHING",
                        candidate.paymentAttemptId(),a.get("approval_deadline"));
                setResult(candidate.paymentAttemptId(),null,new Outcome("STOPPED_BEFORE_APPROVAL",null,null,null,false,false,reason));
                sql.update("UPDATE app.payment_operations SET state='FINISHED',claim_id=NULL,claim_until=NULL,last_error_code=? WHERE business_id=? AND kind=?",reason,candidate.businessId(),kind);
                return Optional.empty();
            }
            if(!approval && !"APPROVED".equals(a.get("result"))) {
                boolean rejected=Set.of("DECLINED","STOPPED_BEFORE_APPROVAL").contains(Objects.toString(a.get("result"),""));
                sql.update("UPDATE app.payment_operations SET state=?,claim_id=NULL,claim_until=NULL,next_attempt_at=clock_timestamp()+interval '30 seconds',last_error_code=? WHERE business_id=? AND kind=?",
                        rejected?"SUSPENDED":"READY",rejected?"REFUND_WITHOUT_APPROVAL":"WAITING_APPROVAL",candidate.businessId(),kind);
                return Optional.empty();
            }
            String action=Boolean.TRUE.equals(op.get("external_started"))?"LOOKUP":"POST";
            UUID token=UUID.randomUUID();
            sql.update("UPDATE app.payment_executions SET outcome='EXPIRED',finished_at=clock_timestamp() WHERE business_id=? AND kind=? AND outcome='IN_FLIGHT'",candidate.businessId(),kind);
            sql.update("""
                UPDATE app.payment_operations SET state='IN_FLIGHT',external_started=true,claim_id=?,
                  claim_until=clock_timestamp()+(? * interval '1 millisecond'),claim_count=claim_count+1,
                  first_unresolved_at=coalesce(first_unresolved_at,clock_timestamp()) WHERE business_id=? AND kind=?
                """,token,lease.toMillis(),candidate.businessId(),kind);
            sql.update("""
                INSERT INTO app.payment_executions(claim_id,business_id,kind,claim_number,action,claim_until)
                SELECT claim_id,business_id,kind,claim_count,?,claim_until FROM app.payment_operations WHERE business_id=? AND kind=?
                """,action,candidate.businessId(),kind);
            var business=approval?a:r;
            return Optional.of(new Claim(candidate.businessId(),candidate.paymentAttemptId(),token,kind,(String)op.get("pg_key"),action,
                    (Long)business.get("amount"),(String)business.get("currency"),(UUID)a.get("pg_operation_id"),(Long)op.get("retry_count")));
        });
    }

    @Override public boolean save(Claim c, Outcome outcome) {
        return transaction(()->{
            var a=attempt(c.paymentAttemptId()); var r=refund(c.paymentAttemptId());
            var ops=rows("SELECT *,claim_until>clock_timestamp() AS valid FROM app.payment_operations WHERE business_id=? AND kind=? AND payment_attempt_id=? FOR UPDATE",c.businessId(),c.kind(),c.paymentAttemptId());
            if(ops.isEmpty()) return false;
            var op=ops.getFirst();
            if(!"IN_FLIGHT".equals(op.get("state")) || !c.claimId().equals(op.get("claim_id")) || !Boolean.TRUE.equals(op.get("valid"))) return false;
            boolean approval=c.kind().equals("APPROVAL"); var business=approval?a:r;
            if(business==null || !c.key().equals(op.get("pg_key")) || c.amount()!=(Long)business.get("amount") || !c.currency().equals(business.get("currency")))
                throw new IllegalStateException("Claim input mismatch");
            if(Set.of("APPROVED","DECLINED","STOPPED_BEFORE_APPROVAL","REFUNDED").contains(Objects.toString(business.get("result"),""))) return false;
            setResult(c.paymentAttemptId(),approval?null:c.businessId(),outcome);
            String state=outcome.suspended()?"SUSPENDED":outcome.result().equals("UNKNOWN")?"READY":"FINISHED";
            long retry=(Long)op.get("retry_count")+(outcome.transientFailure()?1:0);
            long base=outcome.transientFailure()?Math.min(60000,1000L << Math.min(6,retry-1)):30000;
            long delay=outcome.transientFailure()?base+ThreadLocalRandom.current().nextLong(base/5+1):base;
            sql.update("""
                UPDATE app.payment_operations SET state=?,claim_id=NULL,claim_until=NULL,retry_count=?,
                  next_attempt_at=clock_timestamp()+(? * interval '1 millisecond'),last_error_code=? WHERE business_id=? AND kind=?
                """,state,retry,delay,outcome.errorCode(),c.businessId(),c.kind());
            sql.update("UPDATE app.payment_executions SET outcome=?,finished_at=clock_timestamp(),error_code=?,observation=? WHERE claim_id=?",
                    state,outcome.errorCode(),outcome.observation(),c.claimId());
            if(approval && outcome.result().equals("APPROVED"))
                sql.update("UPDATE app.payment_operations SET next_attempt_at=clock_timestamp() WHERE payment_attempt_id=? AND kind='REFUND' AND state='READY'",c.paymentAttemptId());
            return true;
        });
    }
    private void setResult(UUID payment, UUID refundId, Outcome result) {
        var a=attempt(payment); var r=refundId==null?null:refund(payment); var business=refundId==null?a:r;
        boolean changed=!result.result().equals(business.get("result"));
        String table=refundId==null?"payment_attempts":"payment_refunds";
        String key=refundId==null?"payment_attempt_id":"refund_id";
        String time=refundId==null?"approved_at":"refunded_at";
        sql.update("UPDATE app."+table+" SET result=?,pg_operation_id=?,"+time+"=?,failure_code=? WHERE "+key+"=?",
                result.result(),result.operationId(),date(result.completedAt()),result.errorCode(),refundId==null?payment:refundId);
        if(changed) emit(attempt(payment),refundId==null?null:refund(payment));
    }
    private void emit(Map<String,Object> a, Map<String,Object> r) {
        var b=r==null?a:r; var payload=new LinkedHashMap<String,Object>();
        payload.put("result",b.get("result")); payload.put("amount",b.get("amount")); payload.put("currency",b.get("currency"));
        payload.put("pgOperationId",b.get("pg_operation_id")); payload.put("failureCode",b.get("failure_code"));
        if(r==null) {
            payload.put("approvalDeadline",format(a.get("approval_deadline"))); payload.put("approvedAt",format(a.get("approved_at")));
        } else {
            payload.put("approvalOperationId",a.get("pg_operation_id")); payload.put("refundedAt",format(r.get("refunded_at")));
        }
        outbox.store(new StoreOutgoingMessage.Input(r==null?StoreOutgoingMessage.Kind.PaymentApprovalResultReported:StoreOutgoingMessage.Kind.PaymentRefundResultReported,
                (UUID)a.get("group_purchase_id"),(UUID)a.get("participation_id"),(UUID)a.get("payment_attempt_id"),r==null?null:(UUID)r.get("refund_id"),
                (UUID)b.get("correlation_id"),(UUID)b.get("causation_id"),payload));
    }
    private String format(Object value) { return value==null?null:new DateTimeFormatterBuilder().appendInstant(6).toFormatter().format(instant(value)); }
}

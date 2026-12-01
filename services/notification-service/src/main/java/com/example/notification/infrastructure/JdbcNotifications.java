package com.example.notification.infrastructure;

import com.example.notification.application.*;
import com.example.notification.application.inbox.MessageRejected;
import com.example.notification.domain.Notification;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.*;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class JdbcNotifications implements NotificationStore {
    private final JdbcTemplate sql;
    private final TransactionTemplate tx;
    private static final JsonMapper JSON=JsonMapper.builder().build();
    public JdbcNotifications(JdbcTemplate sql,PlatformTransactionManager manager) {
        this.sql=sql; tx=new TransactionTemplate(manager); tx.setTimeout(5);
    }
    private <T> T work(java.util.function.Supplier<T> action) {
        return tx.execute(s->{sql.execute("SET LOCAL lock_timeout='2s'"); sql.execute("SET LOCAL statement_timeout='4s'"); return action.get();});
    }
    @Override public void accept(Notification n) {
        if(!TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("Acceptance requires Inbox transaction");
        byte[] facts=JSON.writeValueAsBytes(n.facts()), request=JSON.writeValueAsBytes(n.request());
        int inserted=sql.update("""
            INSERT INTO app.notifications(id,group_purchase_id,round_id,participation_id,buyer_id,notification_type,channel,fingerprint_version,facts,request,opened_at,approval_deadline,amount,currency,detail_path)
            VALUES (?,?,?,?,?,?,'TEST_HTTP',1,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING
            """,n.id(),n.groupPurchaseId(),n.roundId(),n.participationId(),n.buyerId(),n.type(),facts,request,
                n.openedAt()==null?null:java.sql.Timestamp.from(n.openedAt()),n.deadline()==null?null:java.sql.Timestamp.from(n.deadline()),n.amount(),n.currency(),n.detailPath());
        if(inserted==0) { compare(n,facts); return; }
        sql.update("INSERT INTO app.notification_deliveries(notification_id,state,next_action) VALUES (?,'READY','POST')",n.id());
    }
    private void compare(Notification n,byte[] facts) {
        var rows=sql.queryForList("""
            SELECT id,facts,fingerprint_version FROM app.notifications WHERE id=? OR
            (group_purchase_id=? AND round_id=? AND participation_id=? AND notification_type=? AND channel='TEST_HTTP')
            ORDER BY id FOR UPDATE
            """,n.id(),n.groupPurchaseId(),n.roundId(),n.participationId(),n.type());
        if(rows.size()!=1 || !n.id().equals(rows.getFirst().get("id")) || !Arrays.equals(facts,(byte[])rows.getFirst().get("facts"))
                || !Integer.valueOf(1).equals(rows.getFirst().get("fingerprint_version"))) throw new MessageRejected("NOTIFICATION_BUSINESS_CONFLICT");
    }
    @Override public Optional<Claim> claim() {
        return work(()->{
            // Every path that needs both rows locks notification first, delivery second.
            var rows=sql.queryForList("""
                SELECT n.id,n.request FROM app.notifications n WHERE EXISTS
                (SELECT 1 FROM app.notification_deliveries d WHERE d.notification_id=n.id AND
                 ((d.state IN ('READY','RETRY_WAIT') AND d.next_at<=clock_timestamp()) OR
                  (d.state='IN_FLIGHT' AND d.claim_until<=clock_timestamp())))
                ORDER BY n.created_at,n.id LIMIT 1 FOR UPDATE OF n SKIP LOCKED
                """);
            if(rows.isEmpty()) return Optional.empty(); var n=rows.getFirst(); UUID id=(UUID)n.get("id");
            var d=sql.queryForMap("SELECT *,((state IN ('READY','RETRY_WAIT') AND next_at<=clock_timestamp()) OR (state='IN_FLIGHT' AND claim_until<=clock_timestamp())) AS due FROM app.notification_deliveries WHERE notification_id=? FOR UPDATE",id);
            if(!Boolean.TRUE.equals(d.get("due"))) return Optional.empty();
            sql.update("UPDATE app.notification_delivery_attempts SET ended_at=clock_timestamp(),outcome='LEASE_EXPIRED' WHERE notification_id=? AND ended_at IS NULL",id);
            UUID token=UUID.randomUUID(); int number=((Number)d.get("attempts")).intValue()+1; String action=(String)d.get("next_action");
            sql.update("UPDATE app.notification_deliveries SET state='IN_FLIGHT',claim_id=?,claim_until=clock_timestamp()+interval '60 seconds',attempts=?,updated_at=clock_timestamp() WHERE notification_id=?",token,number,id);
            sql.update("INSERT INTO app.notification_delivery_attempts(id,notification_id,number,action) VALUES (?,?,?,?)",token,id,number,action);
            return Optional.of(new Claim(id,token,(byte[])n.get("request"),action,number));
        });
    }
    private boolean owned(Claim c) {
        var rows=sql.queryForList("SELECT id FROM app.notifications WHERE id=? FOR UPDATE",c.id());
        if(rows.isEmpty()) return false;
        return Boolean.TRUE.equals(sql.queryForObject("SELECT state='IN_FLIGHT' AND claim_id=? AND claim_until>clock_timestamp() FROM app.notification_deliveries WHERE notification_id=? FOR UPDATE",Boolean.class,c.token(),c.id()));
    }
    @Override public boolean start(Claim c,String action) {
        if(!Set.of("POST","LOOKUP").contains(action)) throw new IllegalArgumentException("action");
        return work(()->{
            if(!owned(c)) return false;
            String expected=sql.queryForObject("SELECT next_action FROM app.notification_deliveries WHERE notification_id=?",String.class,c.id());
            if(!action.equals(expected)) return false;
            // A POST may have committed remotely after this transaction. Recovery starts with LOOKUP.
            sql.update("UPDATE app.notification_deliveries SET next_action='LOOKUP' WHERE notification_id=?",c.id());
            sql.update("UPDATE app.notification_delivery_attempts SET external_started=true,"+(action.equals("POST")?"post_started_at":"lookup_started_at")+"=clock_timestamp() WHERE id=?",c.token()); return true;
        });
    }
    @Override public boolean nextPost(Claim c) {
        return work(()->{
            if(!owned(c)) return false;
            sql.update("UPDATE app.notification_deliveries SET next_action='POST' WHERE notification_id=?",c.id());
            sql.update("UPDATE app.notification_delivery_attempts SET lookup_ended_at=clock_timestamp(),lookup_outcome='HTTP_404' WHERE id=?",c.token()); return true;
        });
    }
    public static Duration retryDelay(int number) {
        long base=number>=7?60000:1000L<<Math.max(0,number-1);
        return Duration.ofMillis(Math.min(60000,base+ThreadLocalRandom.current().nextLong(base/5+1)));
    }
    @Override public boolean postNotSent(Claim c) {
        return work(()->{
            if(!owned(c)) return false;
            sql.update("UPDATE app.notification_deliveries SET next_action='POST' WHERE notification_id=?",c.id());
            sql.update("UPDATE app.notification_delivery_attempts SET post_outcome='NOT_SENT_BUDGET' WHERE id=?",c.token());
            return true;
        });
    }
    @Override public boolean finish(Claim c,Outcome o) {
        if(!Set.of("RETRY_WAIT","SUSPENDED","ACCEPTED","EXPIRED").contains(o.state())) throw new IllegalArgumentException("outcome");
        return work(()->{
            if(!owned(c)) return false;
            long delay=retryDelay(c.number()).toMillis();
            sql.update("""
                UPDATE app.notification_deliveries SET state=?,claim_id=NULL,claim_until=NULL,receipt=?,error_code=?,
                 first_failed_at=CASE WHEN CAST(? AS text) IS NOT NULL THEN coalesce(first_failed_at,clock_timestamp()) ELSE first_failed_at END,
                 next_at=clock_timestamp()+(? * interval '1 millisecond'),updated_at=clock_timestamp() WHERE notification_id=?
                """,o.state(),o.receipt(),o.code(),o.code(),delay,c.id());
            sql.update("UPDATE app.notification_delivery_attempts SET ended_at=clock_timestamp(),outcome=? WHERE id=?",o.code()==null?o.state():o.code(),c.token()); return true;
        });
    }
}

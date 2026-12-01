package com.example.grouppurchase.operations.infrastructure;

import com.example.grouppurchase.operations.domain.RecoveryCommand;
import com.example.grouppurchase.operations.domain.RecoveryCommand.*;
import com.example.grouppurchase.inbox.application.IncomingRecord;
import com.example.grouppurchase.inbox.infrastructure.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.*;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** Each service owns this adapter and its database. No Kafka or HTTP waits inside these transactions. */
@Repository
public class OperationsStore implements com.example.grouppurchase.operations.domain.RecoveryRepository {
    public static final String SERVICE="group-purchase";
    private final JdbcTemplate sql;
    private final TransactionTemplate tx;
    private final JsonMapper json=JsonMapper.builder().build();
    public record Claim(UUID requestId,UUID cycleId,UUID executionId,UUID owner,RecoveryCommand command,String phase,Long safeOffset) { }
    public record Page(List<Map<String,Object>> items,String nextCursor) { }
    public OperationsStore(JdbcTemplate sql,PlatformTransactionManager manager) {
        this.sql=sql;tx=new TransactionTemplate(manager);tx.setTimeout(5);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }
    @Override public String serviceName(){return SERVICE;}
    public <T>T transaction(Supplier<T> work) {
        return tx.execute(s->{sql.execute("SET LOCAL statement_timeout='4s'");sql.execute("SET LOCAL lock_timeout='2s'");return work.get();});
    }
    private Map<String,Object> one(String query,Object...args) {
        var rows=sql.queryForList(query,args);if(rows.isEmpty())throw new Problem(Problem.Kind.NOT_FOUND,"TARGET_NOT_FOUND");return rows.getFirst();
    }
    private static long number(Map<String,Object> row,String key) {return ((Number)row.get(key)).longValue();}
    private static Instant instant(Object o) {return o==null?null:((Timestamp)o).toInstant();}
    public static String digest(byte[] bytes) {
        try {return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}catch(Exception e){throw new IllegalStateException(e);}
    }
    private String encoded(Object value) {return json.writeValueAsString(value);}
    private void audit(UUID actor,UUID request,UUID cycle,UUID execution,String event,Object detail) {
        sql.update("INSERT INTO app.operation_audit_events(actor_id,request_id,cycle_id,execution_id,event,details) VALUES (?,?,?,?,?,?)",actor,request,cycle,execution,event,encoded(detail));
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(new org.springframework.transaction.support.TransactionSynchronization(){
            @Override public void afterCommit(){org.slf4j.LoggerFactory.getLogger(OperationsStore.class).atInfo().addKeyValue("actorId",actor).addKeyValue("requestId",request).addKeyValue("cycleId",cycle).addKeyValue("executionId",execution).addKeyValue("event",event).log("operations_audit_committed");}
        });
    }
    private String targetKey(RecoveryCommand c) {
        var t=c.target();return c.source()?"PARTITION:"+t.consumerGroup()+":"+t.topicId()+":"+t.partition():t.kind()+":"+t.id()+":"+Objects.toString(t.paymentKind(),"");
    }
    private void idempotencyLock(UUID actor,String operation,String key) {
        if(key==null || !key.matches("[A-Za-z0-9._~-]{1,128}"))throw new Problem(Problem.Kind.INVALID_INPUT,"INVALID_IDEMPOTENCY_KEY");
        sql.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(?,0))",Object.class,actor+":"+operation+":"+key);
    }
    private Accepted replay(UUID actor,String operation,String key,String fingerprint) {
        var rows=sql.queryForList("SELECT fingerprint,response FROM app.operation_idempotency WHERE actor_id=? AND operation=? AND key=?",actor,operation,key);
        if(rows.isEmpty())return null;
        if(!fingerprint.equals(rows.getFirst().get("fingerprint")))throw new Problem(Problem.Kind.CONFLICT,"IDEMPOTENCY_CONFLICT");
        return json.readValue((String)rows.getFirst().get("response"),Accepted.class);
    }
    private Accepted remember(UUID actor,String operation,String key,String fingerprint,UUID request,UUID cycle) {
        var response=new Accepted(request,cycle,"/api/operations/"+SERVICE+"/requests/"+request);
        sql.update("INSERT INTO app.operation_idempotency(actor_id,operation,key,fingerprint,request_id,response) VALUES (?,?,?,?,?,?)",actor,operation,key,fingerprint,request,encoded(response));return response;
    }
    public Accepted accept(UUID actor,String key,RecoveryCommand c) {
        c.validate(SERVICE);String command=encoded(c),fingerprint=digest(command.getBytes(StandardCharsets.UTF_8));
        return transaction(()->{
            idempotencyLock(actor,"ACCEPT",key);var previous=replay(actor,"ACCEPT",key,fingerprint);if(previous!=null)return previous;
            // Partition precedes request/cycle and source locks in every source path.
            Map<String,Object> partition=c.source()?lockPartition(c):null;
            if(c.source())validateSource(c,partition,true);else validateWork(c,true);
            if(Boolean.TRUE.equals(sql.queryForObject("SELECT EXISTS(SELECT 1 FROM app.operation_requests WHERE target_key=? AND status NOT IN ('COMPLETED','REJECTED_STALE','WITHDRAWN'))",Boolean.class,targetKey(c))))throw new Problem(Problem.Kind.CONFLICT,"TARGET_HAS_OPEN_REQUEST");
            UUID id=UUID.randomUUID(),cycle=UUID.randomUUID();String source=c.source()?sourceDigest(c.target().id()):null;
            sql.update("INSERT INTO app.operation_requests(id,actor_id,action,target_key,command,failure_id,source_sha256,status) VALUES (?,?,?,?,?,?,?,'QUEUED')",id,actor,c.action().name(),targetKey(c),command,c.source()?c.target().id():null,source);
            sql.update("INSERT INTO app.operation_cycles(id,request_id,number,actor_id,reason) VALUES (?,?,1,?,?)",cycle,id,actor,c.reason());
            if(c.source())sql.update("UPDATE app.inbox_partition_states SET recovery_request_id=? WHERE consumer_group=? AND topic=? AND partition=?",id,c.target().consumerGroup(),c.target().topic(),c.target().partition());
            audit(actor,id,cycle,null,"ACCEPTED",Map.of("action",c.action().name(),"target",targetKey(c)));return remember(actor,"ACCEPT",key,fingerprint,id,cycle);
        });
    }
    private Map<String,Object> lockPartition(RecoveryCommand c) {
        var t=c.target();return one("SELECT * FROM app.inbox_partition_states WHERE consumer_group=? AND topic=? AND partition=? FOR UPDATE",t.consumerGroup(),t.topic(),t.partition());
    }
    private Map<String,Object> lockRequest(UUID id) {return one("SELECT * FROM app.operation_requests WHERE id=? FOR UPDATE",id);}
    private Map<String,Object> lockCycle(Map<String,Object> r) {return one("SELECT * FROM app.operation_cycles WHERE request_id=? AND number=? FOR UPDATE",r.get("id"),r.get("current_cycle"));}
    private Instant now() {return sql.queryForObject("SELECT clock_timestamp()",Timestamp.class).toInstant();}
    public RecoveryCommand command(UUID id) {return json.readValue((String)one("SELECT command FROM app.operation_requests WHERE id=?",id).get("command"),RecoveryCommand.class);}
    private void validateSource(RecoveryCommand c,Map<String,Object> p,boolean before) {
        var t=c.target();
        if(!Objects.equals(p.get("consumer_role"),t.consumerRole()) || !Objects.equals(p.get("topic_id"),t.topicId())
                || !Objects.equals(p.get("failure_id"),t.id()) || !Objects.equals(p.get("failure_offset"),t.offset())
                || (before && (number(p,"hold_version")!=c.expectedVersion() || !p.get("state").equals("HALTED")))
                || (!before && !p.get("state").equals("RECOVERING")))throw new Problem(Problem.Kind.CONFLICT,"STALE_SOURCE_TARGET");
        var f=one("SELECT * FROM app.inbox_failures WHERE failure_id=? FOR UPDATE",t.id());
        if(!Objects.equals(f.get("consumer_group"),t.consumerGroup()) || !Objects.equals(f.get("consumer_role"),t.consumerRole())
                || !Objects.equals(f.get("topic_id"),t.topicId()) || number(f,"partition")!=t.partition() || number(f,"offset_value")!=t.offset()
                || !Objects.equals(f.get("topic"),t.topic()))throw new Problem(Problem.Kind.CONFLICT,"STALE_SOURCE_TARGET");
        if(!sourceDigest(t.id()).equals(c.evidence().sourceSha256()))throw new Problem(Problem.Kind.CONFLICT,"SOURCE_DIGEST_MISMATCH");
        if(before && c.action()==Action.TERMINATE_SOURCE)termination(c,f);
    }
    private void termination(RecoveryCommand c,Map<String,Object> f) {
        boolean processed=Boolean.TRUE.equals(sql.queryForObject("SELECT EXISTS(SELECT 1 FROM app.inbox_processed_messages WHERE consumer_role=? AND topic_id=? AND partition=? AND offset_value=?)",Boolean.class,c.target().consumerRole(),c.target().topicId(),c.target().partition(),c.target().offset()));
        // An undecodable key/business identity is not proof that business effects are absent.
        var raw=source(c.target().id());UUID business=(UUID)f.get("business_id");
        if(business==null && raw.key()!=null)try{business=UUID.fromString(new String(raw.key(),StandardCharsets.UTF_8));}catch(IllegalArgumentException ignored){}
        if(business==null)throw new Problem(Problem.Kind.CONFLICT,"BUSINESS_IMPACT_UNKNOWN");
        c.requireTerminationEvidence(sourceDigest(c.target().id()),unresolved(business),processed);
    }
    private boolean unresolved(UUID business) {
        return sql.queryForObject("SELECT EXISTS(SELECT 1 FROM app.saga_payment_attempts WHERE id=? OR participation_id=? OR group_purchase_id=? UNION ALL SELECT 1 FROM app.saga_refunds WHERE id=? OR payment_attempt_id=?)",Boolean.class,business,business,business,business,business);
    }
    public IncomingRecord source(UUID id) {
        var f=one("SELECT * FROM app.inbox_failures WHERE failure_id=?",id);
        return new IncomingRecord((String)f.get("topic"),(String)f.get("topic_id"),((Number)f.get("partition")).intValue(),number(f,"offset_value"),
                (byte[])f.get("raw_key"),(byte[])f.get("raw_value"),InboxBytes.headers((byte[])f.get("raw_headers")),number(f,"record_timestamp"),(String)f.get("timestamp_type"),(Integer)f.get("leader_epoch"));
    }
    public String sourceDigest(UUID id) {return InboxBytes.sourceFingerprint(source(id));}
    public Map<String,Object> download(UUID actor,UUID id) {
        return transaction(()->{var r=source(id);audit(actor,null,null,null,"SOURCE_DOWNLOADED",Map.of("failureId",id,"sourceSha256",sourceDigest(id)));
            var result=new LinkedHashMap<String,Object>();result.put("record",r);result.put("sourceSha256",sourceDigest(id));return result;});
    }
    public Accepted manual(UUID actor,String key,UUID id,Manual input,boolean withdraw) {
        if(input==null || input.reason()==null || input.reason().isBlank() || input.reason().length()>1000 || input.evidence()==null)throw new Problem(Problem.Kind.INVALID_INPUT,"FIX_EVIDENCE_REQUIRED");
        String operation=(withdraw?"WITHDRAW:":"RESUME:")+id;String fingerprint=digest(encoded(input).getBytes(StandardCharsets.UTF_8));
        var c=command(id); // Immutable command may be read before locks.
        new RecoveryCommand(c.action(),c.target(),c.expectedVersion(),c.reasonCode(),input.reason(),input.evidence()).validate(SERVICE);
        return transaction(()->{
            idempotencyLock(actor,operation,key);var previous=replay(actor,operation,key,fingerprint);if(previous!=null)return previous;
            Map<String,Object> p=c.source()?lockPartition(c):null;var r=lockRequest(id);var cycle=lockCycle(r);Instant time=now();
            if(!r.get("status").equals("SUSPENDED") || number(r,"version")!=input.requestVersion() || number(r,"current_cycle")!=input.cycle())throw new Problem(Problem.Kind.CONFLICT,"REQUEST_NOT_SUSPENDED_OR_STALE");
            if(activeExecution(id,time))throw new Problem(Problem.Kind.CONFLICT,"EXECUTION_STILL_OWNED");
            if(withdraw && !r.get("phase").equals("PENDING"))throw new Problem(Problem.Kind.CONFLICT,"ALREADY_APPLIED");
            if(c.source())validateSource(c,p,r.get("phase").equals("PENDING"));else validateWork(c,true);
            sql.update("UPDATE app.operation_executions SET ended_at=?,outcome='CLOSED' WHERE request_id=? AND ended_at IS NULL",Timestamp.from(time),id);
            sql.update("UPDATE app.operation_cycles SET state='CLOSED' WHERE id=?",cycle.get("id"));
            UUID next=(UUID)cycle.get("id");
            if(withdraw) {
                sql.update("UPDATE app.operation_requests SET status='WITHDRAWN',version=version+1,updated_at=clock_timestamp() WHERE id=?",id);
                if(c.source())sql.update("UPDATE app.inbox_partition_states SET recovery_request_id=NULL WHERE consumer_group=? AND topic=? AND partition=?",c.target().consumerGroup(),c.target().topic(),c.target().partition());
            } else {
                next=UUID.randomUUID();int n=input.cycle()+1;
                sql.update("INSERT INTO app.operation_cycles(id,request_id,number,actor_id,reason) VALUES (?,?,?,?,?)",next,id,n,actor,encoded(input));
                sql.update("UPDATE app.operation_requests SET status='QUEUED',current_cycle=?,error_code=NULL,version=version+1,updated_at=clock_timestamp() WHERE id=?",n,id);
            }
            audit(actor,id,next,null,withdraw?"WITHDRAWN":"RESUMED_BY_OPERATOR",input);return remember(actor,operation,key,fingerprint,id,next);
        });
    }
    private boolean activeExecution(UUID id,Instant time) {return Boolean.TRUE.equals(sql.queryForObject("SELECT EXISTS(SELECT 1 FROM app.operation_executions WHERE request_id=? AND ended_at IS NULL AND claim_until>?)",Boolean.class,id,Timestamp.from(time)));}
    public Optional<UUID> sourceRequest(JdbcInbox.Partition p) {
        var rows=sql.query("SELECT recovery_request_id FROM app.inbox_partition_states WHERE consumer_group=? AND topic=? AND partition=?",(rs,n)->rs.getObject(1,UUID.class),p.key().group(),p.key().topic(),p.key().partition());
        return rows.isEmpty()?Optional.empty():Optional.ofNullable(rows.getFirst());
    }
    public Optional<Claim> claim(UUID id,UUID owner,JdbcInbox.Partition assigned) {return claim(id,owner,assigned,null);}
    /** Dependency evidence comes only from the local worker that observed a classified DB outage. */
    public Optional<Claim> claim(UUID id,UUID owner,JdbcInbox.Partition assigned,Claim dependency) {
        var c=command(id);
        return transaction(()->{
            var p=c.source()?lockPartition(c):null;var r=lockRequest(id);var cycle=lockCycle(r);Instant time=now();
            if(c.source() && (assigned==null || !owner.equals(p.get("owner_token"))))return Optional.empty();
            if(!Set.of("QUEUED","RUNNING","RETRY_WAIT","WAITING_DEPENDENCY").contains(r.get("status")) || !cycle.get("state").equals("ACTIVE") || instant(cycle.get("next_at")).isAfter(time))return Optional.empty();
            var old=sql.queryForList("SELECT * FROM app.operation_executions WHERE request_id=? AND ended_at IS NULL FOR UPDATE",id);
            boolean dependencyAdjusted=false;
            if(dependency!=null && dependency.requestId().equals(id) && dependency.cycleId().equals(cycle.get("id")) && !old.isEmpty()
                    && old.getFirst().get("id").equals(dependency.executionId())
                    && (owner.equals(old.getFirst().get("owner_token")) || !instant(old.getFirst().get("claim_until")).isAfter(time))) {
                boolean reserved=Boolean.TRUE.equals(sql.queryForObject("SELECT EXISTS(SELECT 1 FROM app.operation_audit_events WHERE execution_id=? AND event='ATTEMPT_RESERVED' AND details::jsonb->>'phase'=?)",Boolean.class,dependency.executionId(),dependency.phase()));
                boolean unapplied=reserved && r.get("phase").equals(dependency.phase());
                sql.update("UPDATE app.operation_executions SET ended_at=?,outcome='WAITING_DEPENDENCY',error_code='DB_OUTAGE_RECONCILED' WHERE id=?",Timestamp.from(time),dependency.executionId());
                if(unapplied) { sql.update("UPDATE app.operation_cycles SET failures=greatest(0,failures-1),observed_at=NULL WHERE id=?",cycle.get("id")); sql.update("UPDATE app.inbox_attempts SET ended_at=clock_timestamp(),outcome='DEPENDENCY_WAIT',error_code='DB_OUTAGE_RECONCILED',budget_charged=false WHERE operation_request_id=? AND operation_cycle_id=? AND ended_at IS NULL",id,cycle.get("id")); }
                audit(null,id,(UUID)cycle.get("id"),dependency.executionId(),unapplied?"DEPENDENCY_BUDGET_REFUNDED":reserved?"DEPENDENCY_PROGRESS_RECONCILED":"DEPENDENCY_NO_RESERVATION",Map.of("code","DB_OUTAGE_RECONCILED"));
                cycle=lockCycle(r);old.clear();dependencyAdjusted=true;
            }
            if(!old.isEmpty() && instant(old.getFirst().get("claim_until")).isAfter(time)) {
                if(!owner.equals(old.getFirst().get("owner_token")))return Optional.empty();
                return Optional.of(claimValue(r,cycle,old.getFirst(),c));
            }
            if(!old.isEmpty()) {
                sql.update("UPDATE app.operation_executions SET ended_at=?,outcome='INTERRUPTED' WHERE id=?",Timestamp.from(time),old.getFirst().get("id"));
                sql.update("UPDATE app.operation_cycles SET takeovers=takeovers+1 WHERE id=?",cycle.get("id"));
                cycle=lockCycle(r);
            }
            if(!dependencyAdjusted && old.isEmpty() && Boolean.TRUE.equals(sql.queryForObject("SELECT EXISTS(SELECT 1 FROM app.operation_executions WHERE cycle_id=? AND claimed_at>=?)",Boolean.class,cycle.get("id"),cycle.get("last_progress_at")))) {
                sql.update("UPDATE app.operation_cycles SET takeovers=takeovers+1 WHERE id=?",cycle.get("id"));cycle=lockCycle(r);
            }
            if(number(cycle,"failures")>=5 || number(cycle,"takeovers")>=5 || number(cycle,"runnable_ms")>=600000) {suspend(r,cycle,"CYCLE_BUDGET_EXHAUSTED");return Optional.empty();}
            if(c.source())try{validateSource(c,p,r.get("phase").equals("PENDING"));}catch(Problem stale){
                if(r.get("phase").equals("PENDING"))reject(r,cycle,stale.code);else suspend(r,cycle,stale.code);return Optional.empty();
            }
            if(!c.source())try{validateWork(c,true);}catch(Problem stale){reject(r,cycle,stale.code);return Optional.empty();}
            UUID execution=UUID.randomUUID();
            sql.update("INSERT INTO app.operation_executions(id,request_id,cycle_id,owner_token,claim_until,phase) VALUES (?,?,?,?,?,?)",execution,id,cycle.get("id"),owner,Timestamp.from(time.plusSeconds(60)),r.get("phase"));
            sql.update("UPDATE app.operation_requests SET status='RUNNING',updated_at=clock_timestamp() WHERE id=?",id);
            sql.update("UPDATE app.operation_cycles SET observed_at=? WHERE id=?",Timestamp.from(time),cycle.get("id"));
            audit(null,id,(UUID)cycle.get("id"),execution,"CLAIMED",Map.of("phase",r.get("phase")));
            return Optional.of(new Claim(id,(UUID)cycle.get("id"),execution,owner,c,(String)r.get("phase"),(Long)r.get("safe_offset")));
        });
    }
    private Claim claimValue(Map<String,Object> r,Map<String,Object> cycle,Map<String,Object> e,RecoveryCommand c) {
        return new Claim((UUID)r.get("id"),(UUID)cycle.get("id"),(UUID)e.get("id"),(UUID)e.get("owner_token"),c,(String)r.get("phase"),(Long)r.get("safe_offset"));
    }
    private Map<String,Object> guard(Claim claim,boolean renew) {
        Map<String,Object> p=claim.command().source()?lockPartition(claim.command()):null;
        var r=lockRequest(claim.requestId());var cycle=lockCycle(r);
        var execution=one("SELECT * FROM app.operation_executions WHERE id=? FOR UPDATE",claim.executionId());Instant time=now();
        if(!Set.of("RUNNING","RETRY_WAIT","WAITING_DEPENDENCY").contains(r.get("status")) || !cycle.get("state").equals("ACTIVE")
                || !cycle.get("id").equals(claim.cycleId()) || execution.get("ended_at")!=null || !execution.get("owner_token").equals(claim.owner())
                || !instant(execution.get("claim_until")).isAfter(time) || (p!=null && !claim.owner().equals(p.get("owner_token"))))throw new Problem(Problem.Kind.CONFLICT,"EXECUTION_FENCED");
        if(renew && !instant(execution.get("claim_until")).isAfter(time.plusSeconds(20)))sql.update("UPDATE app.operation_executions SET claim_until=? WHERE id=?",Timestamp.from(time.plusSeconds(60)),claim.executionId());
        return r;
    }
    public boolean reserve(Claim c) {
        return transaction(()->{var r=guard(c,true);var cycle=lockCycle(r);Instant time=now();
            if(number(cycle,"failures")>=5 || number(cycle,"takeovers")>=5 || number(cycle,"runnable_ms")>=600000){suspend(r,cycle,"CYCLE_BUDGET_EXHAUSTED");return false;}
            Instant observed=instant(cycle.get("observed_at"));long elapsed=observed==null?0:Duration.between(observed,time).toMillis();
            long counted=elapsed>=0 && elapsed<=5000 && !r.get("status").equals("WAITING_DEPENDENCY")?elapsed:0;
            if(number(cycle,"runnable_ms")+counted>=600000) {
                sql.update("UPDATE app.operation_cycles SET runnable_ms=runnable_ms+?,observed_at=? WHERE id=?",counted,Timestamp.from(time),c.cycleId());
                suspend(r,cycle,"CYCLE_BUDGET_EXHAUSTED");return false;
            }
            sql.update("UPDATE app.operation_cycles SET failures=failures+1,runnable_ms=runnable_ms+?,observed_at=? WHERE id=?",counted,Timestamp.from(time),c.cycleId());
            if(c.command().source() && r.get("phase").equals("PENDING")) {
                sql.update("UPDATE app.inbox_attempts SET ended_at=clock_timestamp(),outcome='INTERRUPTED',error_code='OPERATION_INTERRUPTED' WHERE operation_request_id=? AND ended_at IS NULL",c.requestId());
                var t=c.command().target();
                sql.update("INSERT INTO app.inbox_attempts(attempt_id,consumer_group,consumer_role,topic_id,partition,offset_value,phase,attempt_number,budget_charged,operation_request_id,operation_cycle_id) VALUES (?,?,?,?,?,?,'HANDLE',?,true,?,?)",UUID.randomUUID(),t.consumerGroup(),t.consumerRole(),t.topicId(),t.partition(),t.offset(),number(cycle,"failures")+1,c.requestId(),c.cycleId());
            }
            audit(null,c.requestId(),c.cycleId(),c.executionId(),"ATTEMPT_RESERVED",Map.of("phase",r.get("phase")));return true;});
    }
    /** Inbox handler, source disposition, DB offset and recovery phase commit together. */
    public void applySource(Claim c,JdbcInbox.Partition owner,InboxProcessor processor) {
        transaction(()->{
            var r=guard(c,false);if(!r.get("phase").equals("PENDING"))return null;
            var p=lockPartition(c.command());validateSource(c.command(),p,true);var raw=source(c.command().target().id());
            if(number(p,"next_offset")>raw.offset())throw new Problem(Problem.Kind.CONFLICT,"SOURCE_BOUNDARY_CONFLICT");
            // The failed record was persisted by this poll owner at the first unsuccessful record.
            if(c.command().action()==Action.REPROCESS_SOURCE)processor.applyRecovery(owner,raw,c.requestId(),c.cycleId());
            else {
                termination(c.command(),one("SELECT * FROM app.inbox_failures WHERE failure_id=? FOR UPDATE",c.command().target().id()));
                sql.update("INSERT INTO app.inbox_source_dispositions(consumer_group,consumer_role,topic_id,partition,offset_value,failure_id,source_sha256,request_id,actor_id,evidence,disposition) VALUES (?,?,?,?,?,?,?,?,?,?,'TERMINATED')",
                        c.command().target().consumerGroup(),c.command().target().consumerRole(),raw.topicId(),raw.partition(),raw.offset(),c.command().target().id(),sourceDigest(c.command().target().id()),c.requestId(),r.get("actor_id"),encoded(c.command().evidence()));
            }
            long next=Math.addExact(raw.offset(),1);
            sql.update("UPDATE app.inbox_attempts SET ended_at=clock_timestamp(),outcome=?,budget_charged=false WHERE operation_request_id=? AND operation_cycle_id=? AND ended_at IS NULL",c.command().action()==Action.TERMINATE_SOURCE?"TERMINATED":"SUCCEEDED",c.requestId(),c.cycleId());
            sql.update("UPDATE app.inbox_partition_states SET state='RECOVERING',next_offset=?,retry_at=NULL,state_version=state_version+1 WHERE consumer_group=? AND topic=? AND partition=?",next,owner.key().group(),owner.key().topic(),owner.key().partition());
            sql.update("UPDATE app.operation_requests SET safe_offset=? WHERE id=?",next,c.requestId());
            progress(c,"DB_APPLIED",false);guard(c,false);return null;
        });
    }
    public void advance(Claim c,String phase) {transaction(()->{guard(c,false);progress(c,phase,false);guard(c,false);return null;});}
    private void progress(Claim c,String phase,boolean done) {
        String result=done?(c.command().source()?(c.command().action()==Action.REPROCESS_SOURCE?"SOURCE_REPROCESSED":"SOURCE_TERMINATED"):"RETRY_SCHEDULED"):null;
        sql.update("UPDATE app.operation_requests SET phase=?,status=?,result_code=?,error_code=NULL,version=version+1,updated_at=clock_timestamp() WHERE id=?",phase,done?"COMPLETED":"RUNNING",result,c.requestId());
        sql.update("UPDATE app.operation_cycles SET failures=greatest(0,failures-1),takeovers=0,runnable_ms=0,last_progress_at=clock_timestamp(),observed_at=clock_timestamp(),state=? WHERE id=?",done?"CLOSED":"ACTIVE",c.cycleId());
        sql.update("UPDATE app.operation_executions SET phase=? WHERE id=?",phase,c.executionId());
        if(done)sql.update("UPDATE app.operation_executions SET ended_at=clock_timestamp(),outcome='COMPLETED' WHERE id=?",c.executionId());
        audit(null,c.requestId(),c.cycleId(),c.executionId(),phase,Map.of("result",Objects.toString(result,"")));
    }
    public void completeSource(Claim c) {
        transaction(()->{var r=guard(c,false);if(!Set.of("OFFSET_CONFIRMED","RESUMED").contains(r.get("phase")))throw new Problem(Problem.Kind.CONFLICT,"OFFSET_NOT_CONFIRMED");
            validateSource(c.command(),lockPartition(c.command()),false);
            sql.update("UPDATE app.inbox_partition_states SET state='ACTIVE',failure_id=NULL,failure_offset=NULL,retry_at=NULL,reason=NULL,recovery_request_id=NULL,state_version=state_version+1 WHERE consumer_group=? AND topic=? AND partition=?",c.command().target().consumerGroup(),c.command().target().topic(),c.command().target().partition());
            if(c.command().action()==Action.REPROCESS_SOURCE)sql.update("UPDATE app.inbox_failures SET recovery_state='RECOVERED' WHERE failure_id=?",c.command().target().id());
            progress(c,"COMPLETED",true);return null;});
    }
    public void fail(Claim c,String code,boolean dependency) {
        transaction(()->{var r=guard(c,false);var cycle=lockCycle(r);
            if(code.equals("OFFSET_GAP") && c.command().source())sql.update("UPDATE app.inbox_partition_states SET state='OFFSET_GAP',reason='OPERATION_OFFSET_GAP',retry_at=NULL,state_version=state_version+1 WHERE consumer_group=? AND topic=? AND partition=?",c.command().target().consumerGroup(),c.command().target().topic(),c.command().target().partition());
            boolean conflict=code.contains("CONFLICT") || code.contains("MISMATCH") || code.contains("NOT_PROVEN") || code.contains("UNKNOWN") || code.contains("OFFSET_GAP");
            if(conflict || (!dependency && number(cycle,"failures")>=5))suspend(r,cycle,code);
            else {
                long delay=1000L << Math.min(4,Math.max(0,(int)number(cycle,"failures")-1));delay+=java.util.concurrent.ThreadLocalRandom.current().nextLong(delay/5+1);
                sql.update("UPDATE app.operation_requests SET status=?,error_code=?,version=version+1 WHERE id=?",dependency?"WAITING_DEPENDENCY":"RETRY_WAIT",code,c.requestId());
                sql.update("UPDATE app.operation_cycles SET failures=greatest(0,failures-?),next_at=clock_timestamp()+(?*interval '1 millisecond'),observed_at=NULL WHERE id=?",dependency?1:0,delay,c.cycleId());
            }
            sql.update("UPDATE app.operation_executions SET ended_at=clock_timestamp(),outcome=?,error_code=? WHERE id=?",dependency?"WAITING_DEPENDENCY":"FAILED",code,c.executionId());
            sql.update("UPDATE app.inbox_attempts SET ended_at=clock_timestamp(),outcome=?,error_code=?,budget_charged=? WHERE operation_request_id=? AND operation_cycle_id=? AND ended_at IS NULL",dependency?"DEPENDENCY_WAIT":"FAILED",code,!dependency,c.requestId(),c.cycleId());
            audit(null,c.requestId(),c.cycleId(),c.executionId(),dependency?"DEPENDENCY_BUDGET_REFUNDED":"ATTEMPT_FAILED",Map.of("code",code));return null;});
    }
    private void suspend(Map<String,Object> r,Map<String,Object> cycle,String code) {
        sql.update("UPDATE app.operation_requests SET status='SUSPENDED',error_code=?,version=version+1 WHERE id=?",code,r.get("id"));
        sql.update("UPDATE app.operation_cycles SET state='SUSPENDED',observed_at=NULL WHERE id=?",cycle.get("id"));
        sql.update("UPDATE app.operation_executions SET ended_at=clock_timestamp(),outcome='SUSPENDED',error_code=? WHERE request_id=? AND ended_at IS NULL",code,r.get("id"));
        audit(null,(UUID)r.get("id"),(UUID)cycle.get("id"),null,"SUSPENDED",Map.of("code",code));
    }
    private void reject(Map<String,Object> r,Map<String,Object> cycle,String code) {
        sql.update("UPDATE app.operation_requests SET status='REJECTED_STALE',error_code=?,version=version+1 WHERE id=?",code,r.get("id"));
        sql.update("UPDATE app.operation_cycles SET state='CLOSED' WHERE id=?",cycle.get("id"));
        var c=json.readValue((String)r.get("command"),RecoveryCommand.class);
        if(c.source())sql.update("UPDATE app.inbox_partition_states SET recovery_request_id=NULL WHERE consumer_group=? AND topic=? AND partition=? AND recovery_request_id=?",c.target().consumerGroup(),c.target().topic(),c.target().partition(),r.get("id"));
        audit(null,(UUID)r.get("id"),(UUID)cycle.get("id"),null,"REJECTED_STALE",Map.of("code",code));
    }
    public void release(JdbcInbox.Partition owner) {
        sourceRequest(owner).ifPresent(id->{var c=command(id);transaction(()->{var p=lockPartition(c);lockRequest(id);
            if(owner.token().equals(p.get("owner_token")))sql.update("UPDATE app.operation_executions SET ended_at=clock_timestamp(),outcome='REVOKED' WHERE request_id=? AND owner_token=? AND ended_at IS NULL",id,owner.token());return null;});});
    }
    public void assertCurrent(Claim c) {transaction(()->{guard(c,true);return null;});}
    public List<UUID> workCandidates() {return sql.query("SELECT r.id FROM app.operation_requests r JOIN app.operation_cycles c ON c.request_id=r.id AND c.number=r.current_cycle WHERE r.failure_id IS NULL AND r.status IN ('QUEUED','RUNNING','RETRY_WAIT','WAITING_DEPENDENCY') AND c.state='ACTIVE' AND c.next_at<=clock_timestamp() ORDER BY r.created_at,r.id LIMIT 10",(rs,n)->rs.getObject(1,UUID.class));}
    public double statusCount(String status) {
        try{return sql.queryForObject("SELECT count(*) FROM app.operation_requests WHERE status=?",Double.class,status);}catch(org.springframework.dao.DataAccessException e){return Double.NaN;}
    }
    private record Work(String table,String id,String state,String ready,String due,String where) { }
    private Work work(RecoveryCommand c) {return work(c.target().kind(),c.target().paymentKind());}
    private Work work(String kind,String paymentKind) {
        if(kind==null)throw new Problem(Problem.Kind.INVALID_INPUT,"KIND_REQUIRED");
        return switch(kind) {
            case "DLT" -> new Work("inbox_failures","failure_id","dlt_state","PENDING","dlt_next_at","");
            case "OUTBOX" -> new Work("outbox_messages","message_id","status","READY","next_attempt_at","");
case "SAGA" -> new Work("saga_tasks","id","state","READY","next_attempt_at","");
            default -> throw new Problem(Problem.Kind.INVALID_INPUT,"INVALID_TARGET_KIND");
        };
    }
    private Map<String,Object> validateWork(RecoveryCommand c,boolean lock) {
        Work w=work(c);var t=c.target();
        if(lock && t.kind().equals("SAGA")) {
            var task=one("SELECT group_purchase_id,round_id FROM app.saga_tasks WHERE id=?",t.id());
            one("SELECT id FROM app.group_purchases WHERE id=? FOR UPDATE",task.get("group_purchase_id"));
            one("SELECT id FROM app.purchase_rounds WHERE id=? FOR UPDATE",task.get("round_id"));
        }
        var row=one("SELECT * FROM app."+w.table()+" WHERE "+w.id()+"=?"+w.where()+(lock?" FOR UPDATE":""),t.id());
        if(t.kind().equals("SAGA")) {
            var purchase=one("SELECT status FROM app.group_purchases WHERE id=?",row.get("group_purchase_id"));
            var round=one("SELECT id,state FROM app.purchase_rounds WHERE group_purchase_id=? ORDER BY number DESC LIMIT 1",row.get("group_purchase_id"));
            String kind=(String)row.get("kind"),status=(String)purchase.get("status");
            if(!round.get("id").equals(row.get("round_id")) || (kind.equals("CONFIRM") && !status.equals("CONFIRMED"))
                    || (kind.equals("EXPIRE") && !status.equals("EXPIRED")) || (kind.equals("CLOSE") && !Set.of("CHECKING_RESULTS","EXPIRED","CONFIRMED").contains(status)))throw new Problem(Problem.Kind.CONFLICT,"SAGA_BUSINESS_STATE_CONFLICT");
        }
        String suspended=t.kind().equals("DLT")?"DLT_BLOCKED":"SUSPENDED";
        if(!row.get(w.state()).equals(suspended) || number(row,"recovery_version")!=c.expectedVersion() || row.get(t.kind().equals("DLT")?"dlt_claim_id":"claim_id")!=null)throw new Problem(Problem.Kind.CONFLICT,"WORK_NOT_SUSPENDED_OR_STALE");
        return row;
    }
    public void scheduleWork(Claim c) {
        transaction(()->{var r=guard(c,false);validateWork(c.command(),true);Work w=work(c.command());
            sql.update("UPDATE app."+w.table()+" SET "+w.state()+"=?,"+w.due()+"=clock_timestamp() WHERE "+w.id()+"=?"+w.where(),w.ready(),c.command().target().id());
            guard(c,false);progress(c,"COMPLETED",true);return null;});
    }
    public Map<String,Object> request(UUID id) {
        var r=one("SELECT * FROM app.operation_requests WHERE id=?",id);
        r.put("cycles",sql.queryForList("SELECT * FROM app.operation_cycles WHERE request_id=? ORDER BY number",id));
        r.put("executions",sql.queryForList("SELECT * FROM app.operation_executions WHERE request_id=? ORDER BY claimed_at,id",id));
        r.put("history",sql.queryForList("SELECT * FROM app.operation_audit_events WHERE request_id=? ORDER BY id",id));return r;
    }
    public Map<String,Object> failure(UUID id) {
        var r=one("SELECT failure_id,consumer_group,consumer_role,topic,topic_id,partition,offset_value,message_id,business_id,error_code,first_failed_at,last_failed_at,recovery_state,dlt_state,dlt_partition,dlt_offset,recovery_version FROM app.inbox_failures WHERE failure_id=?",id);
        r.put("sourceSha256",sourceDigest(id));r.put("requests",sql.queryForList("SELECT id,status,phase,result_code FROM app.operation_requests WHERE failure_id=?",id));
        r.put("dispositions",sql.queryForList("SELECT request_id,disposition,created_at FROM app.inbox_source_dispositions WHERE failure_id=?",id));return r;
    }
    public Map<String,Object> workItem(String kind,UUID id,String paymentKind) {
        Work w=work(kind,paymentKind);var row=one("SELECT * FROM app."+w.table()+" WHERE "+w.id()+"=?"+w.where(),id);
        redact(row);
        String target=kind+":"+id+":"+Objects.toString(paymentKind,"");
        row.put("requests",sql.queryForList("SELECT id,status,phase,current_cycle,version,result_code,error_code FROM app.operation_requests WHERE target_key=? ORDER BY created_at,id",target));
        row.put("history",sql.queryForList("SELECT a.* FROM app.operation_audit_events a JOIN app.operation_requests r ON r.id=a.request_id WHERE r.target_key=? ORDER BY a.id",target));
        return row;
    }
    private void redact(Map<String,Object> r) {for(String field:List.of("raw_key","raw_value","raw_headers","envelope","request","facts","pg_key"))r.remove(field);}
    public Page list(String resource,String kind,String state,String cursor,int limit,String paymentKind) {
        if(limit<1 || limit>50)throw new Problem(Problem.Kind.INVALID_INPUT,"INVALID_LIMIT");
        if(cursor!=null && cursor.length()>2048)throw new Problem(Problem.Kind.INVALID_INPUT,"INVALID_CURSOR");
        if(state!=null && !state.matches("[A-Z_]{1,32}"))throw new Problem(Problem.Kind.INVALID_INPUT,"INVALID_STATE");
        String binding=resource+":"+Objects.toString(kind,"")+":"+Objects.toString(state,"")+":"+Objects.toString(paymentKind,"");
        String after="";if(cursor!=null)try{
            String decoded=new String(Base64.getUrlDecoder().decode(cursor),StandardCharsets.UTF_8);int split=decoded.indexOf('\n');
            if(split<0 || !decoded.substring(0,split).equals(binding))throw new IllegalArgumentException();after=decoded.substring(split+1);
        }catch(IllegalArgumentException bad){throw new Problem(Problem.Kind.INVALID_INPUT,"INVALID_CURSOR");}
        String query;var args=new ArrayList<Object>();
        if(resource.equals("requests"))query="SELECT *,to_char(created_at AT TIME ZONE 'UTC','YYYY-MM-DD HH24:MI:SS.US')||':'||id::text AS page_key FROM app.operation_requests WHERE true";
        else if(resource.equals("partitions"))query="SELECT *,to_char(created_at AT TIME ZONE 'UTC','YYYY-MM-DD HH24:MI:SS.US')||':'||consumer_group||':'||topic||':'||partition::text AS page_key FROM app.inbox_partition_states WHERE state<>'ACTIVE'";
        else {Work w=work(kind,paymentKind);query="SELECT *,to_char(recovery_created_at AT TIME ZONE 'UTC','YYYY-MM-DD HH24:MI:SS.US')||':'||"+w.id()+"::text AS page_key FROM app."+w.table()+" WHERE true"+w.where();}
        String column=resource.equals("requests")?"status":resource.equals("partitions")?"state":work(kind,paymentKind).state();
        if(state!=null){query+=" AND "+column+"=?";args.add(state);}
        else if(resource.equals("work-items")){query+=" AND "+column+" NOT IN ('PUBLISHED','FINISHED','ACCEPTED','EXPIRED','DLT_STORED','NOT_REQUIRED')";}
        query="SELECT * FROM ("+query+") page WHERE page_key>? ORDER BY page_key LIMIT ?";args.add(after);args.add(limit+1);
        var rows=sql.queryForList(query,args.toArray());boolean more=rows.size()>limit;if(more)rows.removeLast();
        String next=more?Base64.getUrlEncoder().withoutPadding().encodeToString((binding+"\n"+rows.getLast().get("page_key")).getBytes(StandardCharsets.UTF_8)):null;
        rows.forEach(r->{redact(r);r.remove("page_key");});return new Page(rows,next);
    }
}

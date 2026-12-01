package com.example.grouppurchase.operations.infrastructure;

import com.example.grouppurchase.operations.infrastructure.OperationsStore;
import com.example.grouppurchase.operations.domain.RecoveryCommand.Problem;
import com.example.grouppurchase.inbox.infrastructure.*;
import com.example.grouppurchase.infrastructure.messaging.InboxMetadata;
import java.time.Duration;
import java.util.*;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.common.TopicPartition;

/** Called only by the assigned consumer's poll thread. Each call executes one durable phase. */
public final class RecoverPartition {
    private final OperationsStore operations;
    private final Map<UUID,OperationsStore.Claim> dependencies=new HashMap<>();
    public RecoverPartition(OperationsStore operations) {this.operations=operations;}
    public boolean one(Consumer<byte[],byte[]> consumer,InboxMetadata metadata,JdbcInbox.Partition owner,
                    InboxProcessor processor,String expectedTopicId,int partitionCount) {
        var id=operations.sourceRequest(owner);if(id.isEmpty())return false;
        var claimed=operations.claim(id.get(),owner.token(),owner,dependencies.get(id.get()));if(claimed.isEmpty())return false;
        var c=claimed.get();dependencies.remove(id.get());
        var p=new TopicPartition(owner.key().topic(),owner.key().partition());
        try {
            if(!operations.reserve(c))return true;
            operations.assertCurrent(c);
            if(!consumer.assignment().contains(p))throw new Problem(Problem.Kind.CONFLICT,"ASSIGNMENT_LOST");
            var range=metadata.range(consumer,p);var t=c.command().target();
            if(!range.topicId().equals(expectedTopicId) || !range.topicId().equals(t.topicId()) || range.partitionCount()!=partitionCount
                    || range.beginning()>t.offset() || range.end()<=t.offset())throw new Problem(Problem.Kind.CONFLICT,"OFFSET_GAP");
            switch(c.phase()) {
                case "PENDING" -> operations.applySource(c,owner,processor);
                case "DB_APPLIED" -> {
                    long next=Objects.requireNonNull(c.safeOffset());
                    if(next!=Math.addExact(t.offset(),1))throw new Problem(Problem.Kind.CONFLICT,"OFFSET_GAP");
                    // A greater commit without continuous completion evidence remains held; never rewind it.
                    if(range.committed()!=null && range.committed()>next)throw new Problem(Problem.Kind.CONFLICT,"OFFSET_GAP");
                    operations.assertCurrent(c);
                    if(range.committed()==null || range.committed()<next)consumer.commitSync(Map.of(p,new OffsetAndMetadata(next)),Duration.ofSeconds(5));
                    var committed=consumer.committed(Set.of(p),Duration.ofSeconds(5)).get(p);
                    if(committed==null || committed.offset()!=next)throw new org.apache.kafka.common.KafkaException("Commit unconfirmed");
                    operations.advance(c,"OFFSET_CONFIRMED");
                }
                case "OFFSET_CONFIRMED","RESUMED" -> {
                    long next=Objects.requireNonNull(c.safeOffset());
                    if(range.committed()==null || range.committed()!=next)throw new Problem(Problem.Kind.CONFLICT,"OFFSET_GAP");
                    operations.assertCurrent(c);
                    if(!consumer.assignment().contains(p))throw new Problem(Problem.Kind.CONFLICT,"ASSIGNMENT_LOST");
                    consumer.seek(p,next);consumer.resume(List.of(p));
                    if(!c.phase().equals("RESUMED"))operations.advance(c,"RESUMED");
                    // Always repeat the memory effects on a new assignment, including persisted RESUMED.
                    operations.completeSource(c);
                }
                default -> throw new Problem(Problem.Kind.CONFLICT,"PHASE_CONFLICT");
            }
        }catch(Problem e) {failed(c,e.code,false);}
        catch(org.springframework.dao.DataAccessException | org.springframework.transaction.TransactionException e) {
            if(com.example.grouppurchase.inbox.infrastructure.ConsumptionFailurePolicy.classify(e).kind()==com.example.grouppurchase.inbox.infrastructure.ConsumptionFailurePolicy.Kind.DATABASE_UNAVAILABLE)dependencies.put(c.requestId(),c);
            throw e;
        }
        catch(org.apache.kafka.common.errors.WakeupException e) {throw e;}
        catch(org.apache.kafka.common.KafkaException e) {failed(c,"KAFKA_UNAVAILABLE",true);}
        catch(RuntimeException e) {
            var decision=com.example.grouppurchase.inbox.infrastructure.ConsumptionFailurePolicy.classify(e);
            failed(c,decision.kind()==com.example.grouppurchase.inbox.infrastructure.ConsumptionFailurePolicy.Kind.PERMANENT?"INPUT_CONFLICT_"+decision.code():decision.code(),
                decision.kind()==com.example.grouppurchase.inbox.infrastructure.ConsumptionFailurePolicy.Kind.DATABASE_UNAVAILABLE);
        }
        return true;
    }
    private void failed(OperationsStore.Claim claim,String code,boolean dependency) {
        if(code.equals("EXECUTION_FENCED") || code.equals("ASSIGNMENT_LOST"))return;
        try{operations.fail(claim,code,dependency);}catch(Problem fenced){if(!fenced.code.equals("EXECUTION_FENCED"))throw fenced;}
    }
}

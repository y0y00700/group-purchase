package com.example.grouppurchase.operations.application;
import com.example.grouppurchase.operations.domain.*;
import java.util.*;
import org.springframework.stereotype.Service;

/** Operator use cases depend on the domain repository and operational query port. */
@Service
public final class RecoveryOperations {
    public record Input(RecoveryCommand.Action action,RecoveryCommand.Target target,long expectedVersion,String reasonCode,String reason,RecoveryCommand.Evidence evidence) {
        RecoveryCommand command() {return new RecoveryCommand(action,target,expectedVersion,reasonCode,reason,evidence);}
    }
    public record Manual(long requestVersion,int cycle,String reason,RecoveryCommand.Evidence evidence) { }
    public record Accepted(UUID requestId,UUID cycleId,String location) { }
    private final RecoveryRepository repository;private final RecoveryQueries queries;
    public RecoveryOperations(RecoveryRepository repository,RecoveryQueries queries){this.repository=repository;this.queries=queries;}
    public Accepted accept(UUID actor,String key,Input input){
        if(input==null)throw new RecoveryCommand.Problem(RecoveryCommand.Problem.Kind.INVALID_INPUT,"INVALID_REQUEST");
        var command=input.command();command.validate(repository.serviceName());return receipt(repository.accept(actor,key,command));
    }
    public Accepted manual(UUID actor,String key,UUID id,Manual input,boolean withdraw){
        if(input==null)throw new RecoveryCommand.Problem(RecoveryCommand.Problem.Kind.INVALID_INPUT,"INVALID_REQUEST");
        return receipt(repository.manual(actor,key,id,new RecoveryRepository.Manual(input.requestVersion(),input.cycle(),input.reason(),input.evidence()),withdraw));
    }
    private Accepted receipt(RecoveryRepository.Accepted r){return new Accepted(r.requestId(),r.cycleId(),r.location());}
    public Map<String,Object> request(UUID id){return queries.request(id);}
    public Map<String,Object> failure(UUID id){return queries.failure(id);}
    public Map<String,Object> download(UUID actor,UUID id){return queries.download(actor,id);}
    public Map<String,Object> workItem(String kind,UUID id,String paymentKind){return queries.workItem(kind,id,paymentKind);}
    public RecoveryQueries.Page list(String resource,String kind,String state,String cursor,int limit,String paymentKind){return queries.list(resource,kind,state,cursor,limit,paymentKind);}
}

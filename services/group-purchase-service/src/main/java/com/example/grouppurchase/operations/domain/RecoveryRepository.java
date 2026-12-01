package com.example.grouppurchase.operations.domain;
import java.util.UUID;

/** Atomic command persistence owned by this domain; fixed receipts survive response loss. */
public interface RecoveryRepository {
    record Accepted(UUID requestId,UUID cycleId,String location) { }
    record Manual(long requestVersion,int cycle,String reason,RecoveryCommand.Evidence evidence) { }
    String serviceName();
    Accepted accept(UUID actor,String key,RecoveryCommand command);
    Accepted manual(UUID actor,String key,UUID id,Manual input,boolean withdraw);
}

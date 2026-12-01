package com.example.grouppurchase.operations.infrastructure;

import com.example.grouppurchase.operations.infrastructure.RecoverPartition;
import com.example.grouppurchase.operations.domain.RecoveryCommand.Problem;
import com.example.grouppurchase.infrastructure.messaging.InboxConsumerLoop;
import java.util.UUID;
import java.util.concurrent.*;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods=false)
public class OperationsConfiguration {
    @Bean org.springframework.boot.actuate.info.InfoContributor operationsInfo(OperationsStore store,io.micrometer.core.instrument.MeterRegistry metrics) {
        for(String status:java.util.List.of("QUEUED","RUNNING","RETRY_WAIT","WAITING_DEPENDENCY","SUSPENDED"))
            metrics.gauge("operations.requests",io.micrometer.core.instrument.Tags.of("status",status),store,s->s.statusCount(status));
        return builder->builder.withDetail("operations",java.util.Map.of("service",OperationsStore.SERVICE,"leaseSeconds",60,"failureLimit",5,"takeoverLimit",5,"runnableLimitSeconds",600));
    }
    @Bean RecoverPartition recoverPartition(OperationsStore store,InboxConsumerLoop loop) {
        var recovery=new RecoverPartition(store);loop.operations(recovery,store);return recovery;
    }
    @Bean(initMethod="start",destroyMethod="close") WorkRecovery workRecovery(OperationsStore store,Environment env) {
        return new WorkRecovery(store,env.getProperty("app.operations.worker-enabled",Boolean.class,true));
    }
    static final class WorkRecovery implements AutoCloseable {
        private final java.util.Map<UUID,OperationsStore.Claim> dependencies=new java.util.HashMap<>();
        private final OperationsStore store;private final boolean enabled;private final UUID owner=UUID.randomUUID();
        private final ScheduledExecutorService executor=Executors.newSingleThreadScheduledExecutor(r->new Thread(r,"operations-work"));
        WorkRecovery(OperationsStore store,boolean enabled){this.store=store;this.enabled=enabled;}
        void start(){if(enabled)executor.scheduleWithFixedDelay(this::one,1,1,TimeUnit.SECONDS);}
        private void one(){try{
            for(var id:store.workCandidates())store.claim(id,owner,null,dependencies.get(id)).ifPresent(c->{dependencies.remove(id);
                try{if(!store.reserve(c))return;store.scheduleWork(c);}catch(Problem e){store.fail(c,e.code,false);}
                catch(org.springframework.dao.DataAccessException | org.springframework.transaction.TransactionException e){
                    if(com.example.grouppurchase.inbox.infrastructure.ConsumptionFailurePolicy.classify(e).kind()==com.example.grouppurchase.inbox.infrastructure.ConsumptionFailurePolicy.Kind.DATABASE_UNAVAILABLE)dependencies.put(c.requestId(),c);throw e;
                }
                catch(RuntimeException e){store.fail(c,"WORK_RECOVERY_FAILED",false);}});
        }catch(RuntimeException e){org.slf4j.LoggerFactory.getLogger(getClass()).atWarn().addKeyValue("errorCode",e.getClass().getSimpleName()).log("operations_work_waiting");}}
        public void close(){executor.shutdown();try{if(!executor.awaitTermination(10,TimeUnit.SECONDS))executor.shutdownNow();}catch(InterruptedException e){Thread.currentThread().interrupt();}}
    }
}

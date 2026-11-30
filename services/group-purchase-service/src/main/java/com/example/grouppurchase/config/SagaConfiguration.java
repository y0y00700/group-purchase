package com.example.grouppurchase.config;

import com.example.grouppurchase.saga.application.*;
import com.example.grouppurchase.saga.interfaces.PaymentResultHandler;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.*;

@Configuration(proxyBeanMethods=false)
public class SagaConfiguration {
    @Bean PaymentResultHandler approvalResultHandler(Payments payments) { return new PaymentResultHandler("PaymentApprovalResultReported",payments); }
    @Bean PaymentResultHandler refundResultHandler(Payments payments) { return new PaymentResultHandler("PaymentRefundResultReported",payments); }
    @Bean(initMethod="start",destroyMethod="close") SagaWorker sagaWorker(SagaStore store,@Value("${app.saga.recovery-enabled:true}") boolean enabled) {
        return new SagaWorker(store,enabled);
    }
    static final class SagaWorker implements AutoCloseable,org.springframework.context.ApplicationListener<org.springframework.context.event.ContextClosedEvent> {
        private final SagaStore store; private final boolean enabled;
        private final ScheduledExecutorService executor=Executors.newSingleThreadScheduledExecutor(r->new Thread(r,"purchase-saga"));
        SagaWorker(SagaStore store,boolean enabled) { this.store=store; this.enabled=enabled; }
        public void start() {
            if(enabled)executor.scheduleWithFixedDelay(()->{
                try { store.recover(); }
                catch(RuntimeException e) { org.slf4j.LoggerFactory.getLogger(getClass()).atWarn().addKeyValue("errorCode",e.getClass().getSimpleName()).log("saga_round_failed"); }
            },1000,1000,TimeUnit.MILLISECONDS);
        }
        @Override public void onApplicationEvent(org.springframework.context.event.ContextClosedEvent event) { executor.shutdown(); }
        @Override public void close() {
            executor.shutdown();
            try { if(!executor.awaitTermination(15,TimeUnit.SECONDS))executor.shutdownNow(); }
            catch(InterruptedException e) { executor.shutdownNow(); Thread.currentThread().interrupt(); }
        }
    }
}

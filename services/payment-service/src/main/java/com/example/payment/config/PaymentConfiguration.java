package com.example.payment.config;

import com.example.payment.application.*;
import com.example.payment.application.inbox.IncomingMessageHandler;
import com.example.payment.infrastructure.HttpPgGateway;
import com.example.payment.interfaces.PaymentCommandHandler;
import java.time.Duration;
import java.util.concurrent.*;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods=false)
public class PaymentConfiguration {
    @Bean IncomingMessageHandler approvalCommands(PaymentStore store) { return new PaymentCommandHandler("PaymentApprovalRequested",store); }
    @Bean IncomingMessageHandler stopCommands(PaymentStore store) { return new PaymentCommandHandler("PaymentApprovalStopRequested",store); }
    @Bean IncomingMessageHandler refundCommands(PaymentStore store) { return new PaymentCommandHandler("PaymentRefundRequested",store); }
    @Bean PgGateway pgGateway(Environment e) {
        return new HttpPgGateway(e.getRequiredProperty("app.pg.base-url"),e.getRequiredProperty("app.pg.api-credential"),1000,5000);
    }
    @Bean RunPayments runPayments(PaymentStore store,PgGateway pg) { return new RunPayments(store,pg,Duration.ofSeconds(60)); }
    @Bean(initMethod="start",destroyMethod="close") PaymentWorker paymentWorker(RunPayments runner,Environment e) {
        return new PaymentWorker(runner,e.getProperty("app.payment.worker-enabled",Boolean.class,true));
    }
    static final class PaymentWorker implements AutoCloseable,org.springframework.context.ApplicationListener<org.springframework.context.event.ContextClosedEvent> {
        private final RunPayments runner; private final boolean enabled;
        private final ScheduledExecutorService executor=Executors.newSingleThreadScheduledExecutor(r->new Thread(r,"payment-recovery"));
        PaymentWorker(RunPayments runner,boolean enabled) { this.runner=runner; this.enabled=enabled; }
        public void start() {
            if(enabled) executor.scheduleWithFixedDelay(()->{
                try { runner.poll(Duration.ofSeconds(10)); }
                catch(RuntimeException e) { org.slf4j.LoggerFactory.getLogger(getClass()).atWarn().addKeyValue("errorCode",e.getClass().getSimpleName()).log("payment_round_failed"); }
            },1000,1000,TimeUnit.MILLISECONDS);
        }
        public void onApplicationEvent(org.springframework.context.event.ContextClosedEvent e) { runner.stop(); executor.shutdown(); }
        public void close() {
            runner.stop(); executor.shutdown();
            try { if(!executor.awaitTermination(20,TimeUnit.SECONDS)) executor.shutdownNow(); }
            catch(InterruptedException e) { executor.shutdownNow(); Thread.currentThread().interrupt(); }
        }
    }
}

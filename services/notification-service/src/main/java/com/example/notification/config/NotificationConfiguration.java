package com.example.notification.config;

import com.example.notification.application.*;
import com.example.notification.infrastructure.*;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.concurrent.*;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods=false)
public class NotificationConfiguration {
    @Bean(destroyMethod="close") HttpReceiver receiver(Environment e) {
        return new HttpReceiver(e.getRequiredProperty("app.receiver.base-url"),e.getRequiredProperty("app.receiver.api-credential"));
    }
    @Bean RunNotifications runNotifications(NotificationStore store,HttpReceiver receiver,MeterRegistry metrics) {
        Receiver timed=(c,action,end)->{
            long start=System.nanoTime();try{return receiver.call(c,action,end);}
            finally{metrics.timer("notification.http.duration","action",action,"channel","TEST_HTTP").record(System.nanoTime()-start,TimeUnit.NANOSECONDS);}
        };
        return new RunNotifications(store,timed,(c,o)->{
            String type=tools.jackson.databind.json.JsonMapper.builder().build().readTree(c.request()).get("notificationType").asString();
            metrics.counter("notification.delivery.results","type",type,"channel","TEST_HTTP","state",o.state(),"cause",com.example.notification.observation.application.ObservationLabels.cause(o.code())).increment();
        });
    }
    @Bean(initMethod="start",destroyMethod="close") Worker notificationsWorker(Environment e,RunNotifications run,JdbcTemplate sql,MeterRegistry metrics) {
        return new Worker(e.getProperty("app.delivery.enabled",Boolean.class,true),run);
    }
    public static final class Worker implements AutoCloseable,org.springframework.context.ApplicationListener<org.springframework.context.event.ContextClosedEvent> {
        private final boolean enabled; private final RunNotifications run; private volatile boolean stopping;
        private final ScheduledExecutorService executor=Executors.newSingleThreadScheduledExecutor(r->new Thread(r,"notification-delivery"));
        Worker(boolean enabled,RunNotifications run) { this.enabled=enabled;this.run=run; }
        public void start() { if(enabled) executor.scheduleWithFixedDelay(this::round,1000,1000,TimeUnit.MILLISECONDS); }
        private void round() {
            long end=System.nanoTime()+Duration.ofSeconds(10).toNanos();
            try { for(int i=0;i<50 && !stopping && System.nanoTime()<end;i++) if(!run.one(end,()->stopping)) break; }
            catch(RuntimeException e) { org.slf4j.LoggerFactory.getLogger(getClass()).atWarn().addKeyValue("errorCode",e.getClass().getSimpleName()).log("notification_round_failed"); }
        }
        @Override public void onApplicationEvent(org.springframework.context.event.ContextClosedEvent e) { stopping=true;executor.shutdown(); }
        @Override public void close() {
            stopping=true;executor.shutdown();
            try { if(!executor.awaitTermination(15,TimeUnit.SECONDS)) executor.shutdownNow(); }
            catch(InterruptedException e) { executor.shutdownNow();Thread.currentThread().interrupt(); }
        }
    }
}

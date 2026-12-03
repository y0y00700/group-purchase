package com.example.verification020;

import com.example.payment.PaymentApplication;
import com.example.payment.infrastructure.messaging.OutboxTransport;
import com.example.payment.infrastructure.outbox.JdbcOutbox;
import com.example.payment.infrastructure.inbox.JdbcInbox;
import com.example.payment.application.inbox.IncomingRecord;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.json.JsonMapper;

/** Explicit verification artifact: launches the unmodified application with finite crash barriers.
 * Control and evidence live on the dedicated run's bind mount, never in the product JAR.
 */
public final class SystemProbe {
    public static void main(String[] args) { new SpringApplicationBuilder(PaymentApplication.class, Barriers.class).run(args); }
    static Properties control() {
        var p = new Properties();
        try (var in = Files.newInputStream(Path.of("/verification020/control.properties"))) { p.load(in); }
        catch (java.nio.file.NoSuchFileException absent) { }
        catch (java.io.IOException e) { throw new IllegalStateException(e); }
        return p;
    }
    static boolean selected(String point, String target) {
        var p = control(); return point.equals(p.getProperty("point")) && (target.equals(p.getProperty("target")) || p.getProperty("target", "").equals("*"));
    }
    static void reached(String point, String target, Map<String,Object> facts) {
        var p = control();
        if (!point.equals(p.getProperty("point")) || !(target.equals(p.getProperty("target")) || (p.getProperty("target", "").equals("*") && !target.equals("null")))) return;
        try {
            var data = new LinkedHashMap<String,Object>(facts);
            data.put("point", point); data.put("target", target); data.put("at", Instant.now().toString());
            data.put("pid", ProcessHandle.current().pid());
            String nonce = p.getProperty("nonce");
            if (!nonce.matches("[a-zA-Z0-9-]+")) throw new IllegalArgumentException("invalid nonce");
            Path marker = Path.of("/verification020/" + nonce + ".reached.json");
            Files.writeString(marker, JsonMapper.builder().build().writeValueAsString(data), StandardOpenOption.CREATE_NEW);
            System.out.println("VERIFICATION020_REACHED " + point + " " + target); System.out.flush();
            if (p.getProperty("behavior", "halt").equals("hold")) {
                long end=System.nanoTime()+java.time.Duration.ofSeconds(180).toNanos();
                while (!Files.exists(Path.of(marker + ".release")) && System.nanoTime()<end) Thread.sleep(20);
                if (!Files.exists(Path.of(marker + ".release"))) throw new IllegalStateException("barrier release deadline");
            } else Runtime.getRuntime().halt(86);
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
    @Configuration(proxyBeanMethods=false)
    public static class Barriers {
        @Bean static BeanPostProcessor barriers(ObjectProvider<JdbcTemplate> sql, ObjectProvider<PlatformTransactionManager> tm) {
            return new BeanPostProcessor() {
                @Override public Object postProcessAfterInitialization(Object bean, String name) {
                    if (bean instanceof OutboxTransport delegate) return new OutboxTransport() {
                        public Ack send(JdbcOutbox.Claim m) throws Exception {
                            String target=String.valueOf(m.paymentAttemptId());
                            var facts=new LinkedHashMap<String,Object>();
                            facts.put("messageId",m.messageId()); facts.put("sequence",m.sequence()); facts.put("topic",m.topic());
                            reached("before-send",target,facts);
                            Ack ack=delegate.send(m);
                            facts.put("partition",ack.partition()); facts.put("offset",ack.offset());
                            reached("after-ack",target,facts);
                            return ack;
                        }
                        public void close() { delegate.close(); }
                    };
                    if (bean instanceof com.example.payment.application.PgGateway delegate) {
                        return (com.example.payment.application.PgGateway) claim -> {
                            reached("before-pg",claim.paymentAttemptId().toString(),Map.of("businessId",claim.businessId(),"action",claim.action()));
                            return delegate.execute(claim);
                        };
                    }
                    if (bean instanceof com.example.payment.application.PaymentStore delegate) {
                        return java.lang.reflect.Proxy.newProxyInstance(delegate.getClass().getClassLoader(),
                            new Class[]{com.example.payment.application.PaymentStore.class}, (proxy, method, args) -> {
                                if (method.getName().equals("save")) {
                                    var claim=(com.example.payment.application.PaymentStore.Claim)args[0];
                                    var outcome=(com.example.payment.application.PaymentStore.Outcome)args[1];
                                    if (Set.of("APPROVED","REFUNDED").contains(outcome.result()))
                                        reached("pg-before-save",claim.businessId().toString(),Map.of(
                                            "paymentAttemptId",claim.paymentAttemptId(),"businessId",claim.businessId(),
                                            "kind",claim.kind(),"key",claim.key(),"operationId",outcome.operationId(),
                                            "completedAt",outcome.completedAt(),"result",outcome.result()));
                                }
                                try { return method.invoke(delegate,args); }
                                catch (java.lang.reflect.InvocationTargetException failure) {
                                    if (method.getName().equals("save")) {
                                        var claim=(com.example.payment.application.PaymentStore.Claim)args[0];
                                        var outcome=(com.example.payment.application.PaymentStore.Outcome)args[1];
                                        reached("save-failed",claim.businessId().toString(),Map.of(
                                            "paymentAttemptId",claim.paymentAttemptId(),"businessId",claim.businessId(),
                                            "kind",claim.kind(),"key",claim.key(),"result",outcome.result(),
                                            "errorClass",failure.getCause().getClass().getName()));
                                    }
                                    throw failure.getCause();
                                }
                            });
                    }
                    if (bean instanceof JdbcInbox) return new JdbcInbox(sql.getObject(),tm.getObject()) {
                        private final ThreadLocal<Map<String,Object>> completed=new ThreadLocal<>();
                        @Override public long succeed(Partition owner, IncomingRecord r, Attempt a) {
                            long next=super.succeed(owner,r,a);
                            String target=new String(r.key(),StandardCharsets.UTF_8);
                            if (!target.isEmpty() && new String(r.value(),StandardCharsets.UTF_8).contains(target)
                                    && (selected("after-inbox",target) || selected("before-inbox-commit",target))
                                    && new String(r.value(),StandardCharsets.UTF_8).contains(control().getProperty("match", ""))) {
                                var facts=new LinkedHashMap<String,Object>();
                                facts.put("topic",r.topic()); facts.put("topicId",r.topicId()); facts.put("partition",r.partition());
                                facts.put("offset",r.offset()); facts.put("next",next); facts.put("owner",owner.token());
                                facts.put("target",target);
                                reached("before-inbox-commit",target,facts);
                                completed.set(facts);
                            }
                            return next;
                        }
                        @Override public <T> T transaction(java.util.function.Supplier<T> work) {
                            T result=super.transaction(work); // actual transaction has committed before the barrier
                            var facts=completed.get();
                            if (facts!=null) { completed.remove(); reached("after-inbox",(String)facts.get("target"),facts); }
                            return result;
                        }
                    };
                    return bean;
                }
            };
        }
    }
}

package com.example.paymentprobe;

import com.example.payment.PaymentApplication;
import com.example.payment.application.PaymentStore;
import com.example.payment.domain.PaymentCommand;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.transaction.support.*;

/** Explicit opt-in JVM artifact. No barrier, probe endpoint or failure property exists in product sources. */
public class PaymentCrashProbe {
    public static void main(String[] args) { new SpringApplicationBuilder(PaymentApplication.class,Barriers.class).run(args); }
    @Configuration(proxyBeanMethods=false)
    public static class Barriers {
        @Bean static BeanPostProcessor barriers(Environment e) {
            String target=e.getRequiredProperty("probe.payment-id"),point=e.getRequiredProperty("probe.point");
            Path marker=Path.of(e.getRequiredProperty("probe.marker"));
            return new BeanPostProcessor() {
                void halt(String at) {
                    if(!point.equals(at))return;
                    try { Files.writeString(marker,at); } catch(java.io.IOException failure) { throw new IllegalStateException(failure); }
                    Runtime.getRuntime().halt(86);
                }
                public Object postProcessAfterInitialization(Object bean,String name) {
                    if(!(bean instanceof PaymentStore))return bean;
                    return Proxy.newProxyInstance(PaymentStore.class.getClassLoader(),new Class[]{PaymentStore.class},(proxy,method,args)->{
                        boolean accept=method.getName().equals("accept") && ((PaymentCommand)args[0]).paymentAttemptId().toString().equals(target);
                        boolean save=method.getName().equals("save") && ((PaymentStore.Claim)args[0]).paymentAttemptId().toString().equals(target);
                        if(save)halt("PG_COMPLETED_BEFORE_SAVE");
                        Object result;
                        try { result=method.invoke(bean,args); } catch(InvocationTargetException failure) { throw failure.getCause(); }
                        if(accept) TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                            public void afterCommit() { halt("ACCEPTED"); }
                        });
                        if(method.getName().equals("claim") && result instanceof Optional<?> opt && opt.isPresent()
                                && ((PaymentStore.Claim)opt.get()).paymentAttemptId().toString().equals(target)) halt("START_COMMITTED_BEFORE_HTTP");
                        if(save && Boolean.TRUE.equals(result))halt("RESULT_COMMITTED_BEFORE_PUBLISH");
                        return result;
                    });
                }
            };
        }
    }
}

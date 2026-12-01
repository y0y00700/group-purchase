package com.example.notificationprobe;

import com.example.notification.application.*;
import com.example.notification.application.inbox.*;
import com.example.notification.infrastructure.*;
import com.example.notification.infrastructure.inbox.*;
import com.example.notification.infrastructure.messaging.*;
import com.example.notification.interfaces.*;
import com.example.notification.config.InboxSettings;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/** Finite, opt-in verification artifact. No controls or failpoints in product classes. */
public final class NotificationProbe {
    static Map<String,String> args=new HashMap<>();
    static void boundary(String name) {
        if(!name.equals(args.get("boundary"))) return;
        try {
            Path marker=Path.of(args.get("marker")); Files.writeString(marker,name);
            if(args.getOrDefault("behavior","halt").equals("halt")) Runtime.getRuntime().halt(71);
            while(!Files.exists(Path.of(marker+".release"))) Thread.sleep(20);
        } catch(Exception e) { throw new RuntimeException(e); }
    }
    public static void main(String[] argv) throws Exception {
        for(int i=1;i<argv.length;i+=2) args.put(argv[i].replaceFirst("^--",""),argv[i+1]);
        if(argv[0].startsWith("kafka-")) { KafkaTool.run(argv[0],args); return; }
        var ds=new DriverManagerDataSource(args.get("url"),args.getOrDefault("user","notification_app"),Files.readString(Path.of(args.get("password-file"))).strip());
        Flyway.configure().dataSource(ds).schemas("app").defaultSchema("app").locations("classpath:db/migration").load().migrate();
        var sql=new JdbcTemplate(ds); var tm=new DataSourceTransactionManager(ds);
        var store=new JdbcNotifications(sql,tm) {
            @Override public boolean start(Claim c,String action) { boolean ok=super.start(c,action); if(ok) boundary("after-start"); return ok; }
            @Override public boolean nextPost(Claim c) { boolean ok=super.nextPost(c); if(ok) boundary("after-404"); return ok; }
            @Override public boolean finish(Claim c,Outcome o) { boundary("before-result"); boolean ok=super.finish(c,o); if(ok) boundary("after-result"); return ok; }
        };
        if(argv[0].equals("consume")) {
            var inbox=new JdbcInbox(sql,tm) {
                private final ThreadLocal<Boolean> completed=ThreadLocal.withInitial(()->false);
                @Override public long succeed(Partition owner,IncomingRecord r,Attempt a) {long next=super.succeed(owner,r,a);completed.set(true);return next;}
                @Override public <T> T transaction(java.util.function.Supplier<T> work) {
                    T result=super.transaction(work);
                    if(completed.get()){completed.set(false);boundary("after-inbox");}
                    return result;
                }
            };
            var decoder=new InboxDecoder(Map.of("gp.notification.requests.v1","gp.notification.requests.v1"),List.of(new NotificationHandler(store)));
            var metrics=new SimpleMeterRegistry();
            var settings=new InboxSettings(true,args.get("bootstrap"),"gp.notification.requests.v1","notification-service.requests.v1","notification-request-handler","from-origin",args.get("topic-id"),3,1);
            try(var loop=new InboxConsumerLoop(settings,inbox,new InboxProcessor(inbox,decoder,metrics),metrics)) {
                loop.start();Thread.sleep(1000L*Long.parseLong(args.getOrDefault("seconds","60")));
            } return;
        }
        if(argv[0].equals("accept")) {
            byte[] raw=Files.readAllBytes(Path.of(args.get("file"))); var decoded=new MessageCodec().decode(raw);
            String key=decoded.envelope().get("context").get("groupPurchaseId").asString();
            var inbox=new JdbcInbox(sql,tm); var handler=new NotificationHandler(store);
            var decoder=new InboxDecoder(Map.of("gp.notification.requests.v1","gp.notification.requests.v1"),List.of(handler));
            var k=new JdbcInbox.Key("verify-"+args.getOrDefault("group","probe"),"gp.notification.requests.v1",0,"notification-request-handler");
            long offset=Long.parseLong(args.getOrDefault("offset","0"));
            var p=inbox.restorePartition(k,new JdbcInbox.Range("verify-topic",3,0,offset+1,null),true,"verify-topic",3).partition();
            var record=new IncomingRecord(k.topic(),"verify-topic",0,offset,key.getBytes(java.nio.charset.StandardCharsets.UTF_8),raw,List.of(),0,"CREATE_TIME",null);
            var result=new InboxProcessor(inbox,decoder,new SimpleMeterRegistry()).process(p,record);
            boundary("after-inbox"); System.out.println("RESULT "+result); return;
        }
        try(var receiver=new HttpReceiver(args.get("receiver"),Files.readString(Path.of(args.get("credential-file"))).strip())) {
            var run=new RunNotifications(store,receiver); long end=System.nanoTime()+Duration.ofSeconds(Long.parseLong(args.getOrDefault("seconds","30"))).toNanos();
            do { if(!run.one(Math.min(end,System.nanoTime()+Duration.ofSeconds(10).toNanos()),()->false)) Thread.sleep(100); }
            while(System.nanoTime()<end);
        }
    }
}

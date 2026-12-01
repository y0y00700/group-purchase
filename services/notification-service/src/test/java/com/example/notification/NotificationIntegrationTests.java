package com.example.notification;

import com.example.notification.application.*;
import com.example.notification.application.NotificationStore.*;
import com.example.notification.application.inbox.*;
import com.example.notification.domain.Notification;
import com.example.notification.infrastructure.*;
import com.example.notification.infrastructure.inbox.*;
import com.example.notification.infrastructure.messaging.*;
import com.example.notification.interfaces.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.images.builder.Transferable;
import tools.jackson.databind.json.JsonMapper;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(120)
class NotificationIntegrationTests {
    final JsonMapper json=JsonMapper.builder().build();
    final Path root=Path.of(System.getProperty("test.root"));
    final String api=UUID.randomUUID().toString().replace("-","")+"api", control=UUID.randomUUID().toString().replace("-","")+"control";
    Path output,passwordFile,credentialFile; PostgreSQLContainer db; JdbcTemplate sql; DataSourceTransactionManager tm;
    JdbcNotifications store; JdbcInbox inbox; InboxDecoder decoder; HttpReceiver http; Process receiver; int port;
    List<Process> children=new ArrayList<>();
    @BeforeAll void setup() throws Exception {
        output=root.resolve(".tmp/017-baseline/integration-"+UUID.randomUUID());Files.createDirectories(output);
        String password=UUID.randomUUID().toString();passwordFile=output.resolve("db-secret");credentialFile=output.resolve("api-secret");
        Files.writeString(passwordFile,password);Files.writeString(credentialFile,api);Files.writeString(output.resolve("control-secret"),control);
        db=new PostgreSQLContainer("postgres:18.6-bookworm") { protected void configure() { super.configure();getEnvMap().remove("POSTGRES_PASSWORD"); } }
            .withDatabaseName("notification").withUsername("notification_app").withPassword(password)
            .withEnv("POSTGRES_PASSWORD_FILE","/run/secrets/password").withCopyToContainer(Transferable.of(password,0600),"/run/secrets/password");db.start();
        var ds=new DriverManagerDataSource(db.getJdbcUrl(),db.getUsername(),password);
        Flyway.configure().dataSource(ds).schemas("app").defaultSchema("app").locations("classpath:db/migration").load().migrate();
        sql=new JdbcTemplate(ds);tm=new DataSourceTransactionManager(ds);store=new JdbcNotifications(sql,tm);inbox=new JdbcInbox(sql,tm);
        decoder=new InboxDecoder(Map.of("gp.notification.requests.v1","gp.notification.requests.v1"),List.of(new NotificationHandler(store)));
        try(var socket=new java.net.ServerSocket(0)){port=socket.getLocalPort();}
        startReceiver();http=new HttpReceiver("http://127.0.0.1:"+port,api);
    }
    void startReceiver() throws Exception {
        var p=new ProcessBuilder(System.getProperty("os.name").startsWith("Windows")?"python":"python3",root.resolve("scripts/notification-mock-control.py").toString());
        p.environment().putAll(Map.of("PORT",""+port,"BIND_ADDRESS","127.0.0.1","LEDGER_PATH",output.resolve("receipts.sqlite").toString(),"API_CREDENTIAL_FILE",credentialFile.toString(),"CONTROL_CREDENTIAL_FILE",output.resolve("control-secret").toString()));
        receiver=p.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(output.resolve("receiver.log").toFile())).start();
        until(()->{try{return new URL("http://127.0.0.1:"+port+"/health").openConnection().getInputStream().read()>0;}catch(Exception e){return false;}},15);
    }
    @AfterAll void close() { children.forEach(p->{if(p.isAlive())p.destroyForcibly();});if(receiver!=null)receiver.destroyForcibly();if(http!=null)http.close();if(db!=null)db.stop(); }
    @BeforeEach void clean() { sql.execute("TRUNCATE app.notifications,app.inbox_processed_messages,app.inbox_failures,app.inbox_partition_states,app.inbox_attempts CASCADE"); }
    void until(java.util.function.BooleanSupplier f,int seconds) throws Exception {
        long end=System.nanoTime()+Duration.ofSeconds(seconds).toNanos();while(System.nanoTime()<end){if(f.getAsBoolean())return;Thread.sleep(50);}fail("condition timed out; evidence "+output);
    }
    Notification sample(String type,Instant deadline) {
        UUID part=UUID.randomUUID();return new Notification(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),part,UUID.randomUUID(),type,deadline==null?null:deadline.minusSeconds(604800),deadline,100,"KRW","/api/participations/mine/"+part);
    }
    byte[] envelope(Notification n,UUID message) {
        var m=new LinkedHashMap<String,Object>();m.put("schemaVersion",1);m.put("messageType","NotificationRequested");m.put("messageId",message.toString());m.put("correlationId",n.groupPurchaseId().toString());m.put("occurredAt",Notification.time(Instant.now()));
        m.put("context",Map.of("groupPurchaseId",n.groupPurchaseId().toString(),"participationId",n.participationId().toString()));
        var payload=n.facts();payload.remove("groupPurchaseId");payload.remove("channel");m.put("payload",payload);return json.writeValueAsBytes(m);
    }
    IncomingRecord record(Notification n,byte[] raw,long offset) { return new IncomingRecord("gp.notification.requests.v1","test-topic",0,offset,n.groupPurchaseId().toString().getBytes(StandardCharsets.UTF_8),raw,List.of(),0,"CREATE_TIME",null); }
    InboxProcessor.Result process(Notification n,byte[] raw,long offset) {
        var key=new JdbcInbox.Key("notification-service.requests.v1","gp.notification.requests.v1",0,"notification-request-handler");
        var owner=inbox.restorePartition(key,new JdbcInbox.Range("test-topic",3,0,offset+1,null),true,"test-topic",3).partition();
        return new InboxProcessor(inbox,decoder,new SimpleMeterRegistry()).process(owner,record(n,raw,offset));
    }
    void accept(Notification n){new TransactionTemplate(tm).executeWithoutResult(s->store.accept(n));}
    long count(String table){return sql.queryForObject("SELECT count(*) FROM app."+table,Long.class);}
    String state(UUID id){return sql.queryForObject("SELECT state FROM app.notification_deliveries WHERE notification_id=?",String.class,id);}
    void due(){sql.update("UPDATE app.notification_deliveries SET next_at=clock_timestamp()-interval '1 second'");}
    void expire(){sql.update("UPDATE app.notification_deliveries SET claim_until=clock_timestamp()-interval '1 second' WHERE state='IN_FLIGHT'");}
    void run(){new RunNotifications(store,http).one(System.nanoTime()+Duration.ofSeconds(10).toNanos(),()->false);}
    void control(UUID id,Map<String,Object> fields) throws Exception {
        var m=new LinkedHashMap<String,Object>(fields);m.put("id",id.toString());
        var h=(HttpURLConnection)new URL("http://127.0.0.1:"+port+"/__control").openConnection();h.setRequestMethod("POST");h.setDoOutput(true);h.setRequestProperty("Authorization","Bearer "+control);
        try(var stream=h.getOutputStream()){stream.write(json.writeValueAsBytes(m));}assertEquals(200,h.getResponseCode());h.disconnect();
    }
    @Test void A01_fourKindsNullableDecoderHandlerDatabase() {
        int offset=0;for(String type:List.of("PAYMENT_OPENED","BUYER_CANCELLED","PURCHASE_CONFIRMED","PURCHASE_EXPIRED")) {
            var n=sample(type,type.equals("PAYMENT_OPENED")?Instant.now().plusSeconds(100):null);
            assertTrue(process(n,envelope(n,UUID.randomUUID()),offset++).completed());
            assertEquals(n.id(),sql.queryForObject("SELECT business_id FROM app.inbox_processed_messages WHERE business_id=?",UUID.class,n.id()));
        }
        assertEquals(4,count("notifications"));assertEquals(4,count("notification_deliveries"));
        assertEquals(3,sql.queryForObject("SELECT count(*) FROM app.notifications WHERE opened_at IS NULL AND approval_deadline IS NULL",Long.class));
        assertEquals(4,sql.queryForObject("SELECT count(*) FROM app.inbox_processed_messages WHERE sequence IS NULL",Long.class));
        for(int i=0;i<4;i++)run(); assertEquals(4,sql.queryForObject("SELECT count(*) FROM app.notification_deliveries WHERE state='ACCEPTED'",Long.class));
    }
    @Test void A02_messageAndBusinessDuplicatesKeepFirstRequest() {
        var n=sample("BUYER_CANCELLED",null);byte[] raw=envelope(n,UUID.randomUUID());assertTrue(process(n,raw,0).completed());
        byte[] saved=sql.queryForObject("SELECT request FROM app.notifications",byte[].class);
        assertTrue(process(n,raw,1).completed());assertTrue(process(n,envelope(n,UUID.randomUUID()),2).completed());
        assertEquals(1,count("notifications"));assertEquals(1,count("notification_deliveries"));assertArrayEquals(saved,sql.queryForObject("SELECT request FROM app.notifications",byte[].class));
    }
    @Test void A03_businessConflictHaltsAndPreservesRaw() {
        var n=sample("BUYER_CANCELLED",null);process(n,envelope(n,UUID.randomUUID()),0);
        var changed=new Notification(n.id(),n.groupPurchaseId(),n.roundId(),n.participationId(),n.buyerId(),n.type(),null,null,200,"KRW",n.detailPath());
        var raw=envelope(changed,UUID.randomUUID());assertEquals("HALTED",process(changed,raw,1).state());
        assertEquals(1,count("inbox_processed_messages"));assertEquals(1,count("notifications"));assertArrayEquals(raw,sql.queryForObject("SELECT raw_value FROM app.inbox_failures",byte[].class));
    }
    @Test void A04_concurrentSameInputAndBothUniqueConflicts() throws Exception {
        var n=sample("BUYER_CANCELLED",null);
        try(var pool=Executors.newFixedThreadPool(8)){var futures=new ArrayList<Future<?>>();for(int i=0;i<8;i++)futures.add(pool.submit(()->accept(n)));for(var f:futures)f.get();}
        assertEquals(1,count("notification_deliveries"));
        assertThrows(MessageRejected.class,()->accept(new Notification(UUID.randomUUID(),n.groupPurchaseId(),n.roundId(),n.participationId(),n.buyerId(),n.type(),null,null,n.amount(),n.currency(),n.detailPath())));
        assertThrows(MessageRejected.class,()->accept(new Notification(n.id(),UUID.randomUUID(),n.roundId(),n.participationId(),n.buyerId(),n.type(),null,null,n.amount(),n.currency(),n.detailPath())));
    }
    @Test void A05_atomicRollbackOfInboxNotificationDeliveryAndPosition() {
        sql.execute("CREATE FUNCTION app.reject_delivery() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'verification'; END $$");sql.execute("CREATE TRIGGER reject_delivery BEFORE INSERT ON app.notification_deliveries FOR EACH ROW EXECUTE FUNCTION app.reject_delivery()");
        var n=sample("BUYER_CANCELLED",null);try {assertFalse(process(n,envelope(n,UUID.randomUUID()),0).completed());}finally{sql.execute("DROP TRIGGER reject_delivery ON app.notification_deliveries");sql.execute("DROP FUNCTION app.reject_delivery()");}
        assertEquals(0,count("inbox_processed_messages"));assertEquals(0,count("notifications"));assertEquals(0,count("notification_deliveries"));assertEquals(0,sql.queryForObject("SELECT next_offset FROM app.inbox_partition_states",Long.class));
    }
    @Test void A06_strictEnvelopeAndBusinessInputs() {
        var n=sample("BUYER_CANCELLED",null);String raw=new String(envelope(n,UUID.randomUUID()),StandardCharsets.UTF_8);
        for(String invalid:List.of(raw.replace("\"amount\":100","\"amount\":100.0"),raw.replace("\"amount\":100","\"amount\":9223372036854775808"),raw.replace("\"openedAt\":null,",""),raw.replace("BUYER_CANCELLED","UNSUPPORTED"),raw.replace("/api/participations/mine/","https://evil/"),raw.replace("\"schemaVersion\":1","\"schemaVersion\":1,\"schemaVersion\":1"),raw.replace("\"schemaVersion\":1","\"sequence\":1,\"schemaVersion\":1"),raw+" {}")) {
            assertThrows(RuntimeException.class,()->{var message=decoder.decode(record(n,invalid.getBytes(StandardCharsets.UTF_8),0));new NotificationHandler(store).handle(message);});
        }
        assertThrows(RuntimeException.class,()->decoder.decode(record(n,new byte[65537],0)));
        assertThrows(RuntimeException.class,()->decoder.decode(record(n,new byte[]{(byte)255},0)));
    }
    @Test void B01_realCommitThenEofRecoversSameReceipt() throws Exception {
        var n=sample("PAYMENT_OPENED",Instant.now().plusSeconds(2));accept(n);control(n.id(),Map.of("dropOnce",true));run();
        assertEquals("RETRY_WAIT",state(n.id()));Thread.sleep(2100);due();run();assertEquals("ACCEPTED",state(n.id()));
        assertEquals("LOOKUP",sql.queryForObject("SELECT action FROM app.notification_delivery_attempts ORDER BY number DESC LIMIT 1",String.class));
    }
    @Test void B02_deadlineBeforeDecisionExpiresButCommitAfterDeadlinePreservesAccepted() throws Exception {
        var n=sample("PAYMENT_OPENED",Instant.now().plusMillis(500));accept(n);control(n.id(),Map.of("beforeMs",800));run();assertEquals("EXPIRED",state(n.id()));
        var before=sample("PAYMENT_OPENED",Instant.now().plusMillis(500));accept(before);control(before.id(),Map.of("commitMs",800));run();assertEquals("ACCEPTED",state(before.id()));
    }
    @Test void B03_fencingLateResultAndPersistedPostAfter404() {
        var n=sample("BUYER_CANCELLED",null);accept(n);var c=store.claim().orElseThrow();assertTrue(store.start(c,"POST"));expire();var next=store.claim().orElseThrow();assertEquals("LOOKUP",next.action());assertFalse(store.finish(c,Outcome.suspended("STALE")));
        assertTrue(store.start(next,"LOOKUP"));assertTrue(store.nextPost(next));expire();var third=store.claim().orElseThrow();assertEquals("POST",third.action());
        assertTrue(store.start(third,"POST"));assertTrue(store.finish(third,http.call(third,"POST",System.nanoTime()+Duration.ofSeconds(3).toNanos())));assertEquals("ACCEPTED",state(n.id()));
    }
    @Test void B04_receiverRestartAndDependencyLossPreserveOriginalRequest() throws Exception {
        var n=sample("BUYER_CANCELLED",null);accept(n);receiver.destroyForcibly();receiver.waitFor();run();assertEquals("RETRY_WAIT",state(n.id()));
        startReceiver();due();run();assertEquals("ACCEPTED",state(n.id()));
        String receipt=sql.queryForObject("SELECT receipt FROM app.notification_deliveries",String.class);receiver.destroyForcibly();receiver.waitFor();startReceiver();
        var c=new Claim(n.id(),UUID.randomUUID(),json.writeValueAsBytes(n.request()),"LOOKUP",1);assertEquals(receipt,http.call(c,"LOOKUP",System.nanoTime()+Duration.ofSeconds(3).toNanos()).receipt());
    }
    @Test void B05_totalHttpBudgetIncludesSlowBody() throws Exception {
        var server=com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/deliveries",exchange->{try{exchange.sendResponseHeaders(201,100);for(int i=0;i<100;i++){exchange.getResponseBody().write(' ');exchange.getResponseBody().flush();Thread.sleep(150);}}catch(Exception ignored){}finally{exchange.close();}});server.setExecutor(Executors.newCachedThreadPool(r->{var t=new Thread(r);t.setDaemon(true);return t;}));server.start();
        var n=sample("BUYER_CANCELLED",null);var c=new Claim(n.id(),UUID.randomUUID(),json.writeValueAsBytes(n.request()),"POST",1);
        try(var slow=new HttpReceiver("http://127.0.0.1:"+server.getAddress().getPort(),api)){long begin=System.nanoTime();assertEquals("RETRY_WAIT",slow.call(c,"POST",begin+Duration.ofSeconds(3).toNanos()).state());assertTrue(System.nanoTime()-begin<Duration.ofMillis(3600).toNanos());}finally{server.stop(0);}
    }
    Process probe(String mode,String... extra) throws Exception {
        var command=new ArrayList<>(List.of(Path.of(System.getProperty("java.home"),"bin",System.getProperty("os.name").startsWith("Windows")?"java.exe":"java").toString(),"-jar",System.getProperty("test.probe"),mode,"--url",db.getJdbcUrl(),"--user",db.getUsername(),"--password-file",passwordFile.toString(),"--receiver","http://127.0.0.1:"+port,"--credential-file",credentialFile.toString(),"--seconds","5"));command.addAll(List.of(extra));
        var p=new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.resolve("jvm-"+UUID.randomUUID()+".log").toFile()).start();children.add(p);return p;
    }
    @Test void B06_twoActualJvmsClaimSameDeliveryOnce() throws Exception {
        var n=sample("BUYER_CANCELLED",null);accept(n);var a=probe("work");var b=probe("work");assertTrue(a.waitFor(30,TimeUnit.SECONDS));assertTrue(b.waitFor(30,TimeUnit.SECONDS));assertEquals(0,a.exitValue());assertEquals(0,b.exitValue());assertEquals("ACCEPTED",state(n.id()));assertEquals(1,count("notification_delivery_attempts"));
    }
    @Test void B07_processTerminationAtFourDeliveryBoundaries() throws Exception {
        for(String boundary:List.of("after-start","before-result","after-result","after-404")) {
            var n=sample("BUYER_CANCELLED",null);accept(n);
            if(boundary.equals("after-404")){var c=store.claim().orElseThrow();store.start(c,"POST");expire();}
            Path marker=output.resolve("halt-"+UUID.randomUUID());var child=probe("work","--boundary",boundary,"--marker",marker.toString());assertTrue(child.waitFor(30,TimeUnit.SECONDS));assertEquals(71,child.exitValue());assertTrue(Files.exists(marker));
            expire();due();var recovery=probe("work");assertTrue(recovery.waitFor(30,TimeUnit.SECONDS));assertEquals(0,recovery.exitValue());assertEquals("ACCEPTED",state(n.id()));
            if(boundary.equals("after-404"))assertEquals("POST",sql.queryForObject("SELECT action FROM app.notification_delivery_attempts WHERE notification_id=? ORDER BY number DESC LIMIT 1",String.class,n.id()));
        }
    }
    @Test void B08_twoJvmsExpiredLeaseAndLateHttpResponseCannotOverwrite() throws Exception {
        var n=sample("BUYER_CANCELLED",null);accept(n);Path marker=output.resolve("pause-"+UUID.randomUUID());
        var old=probe("work","--boundary","before-result","--behavior","pause","--marker",marker.toString());until(()->Files.exists(marker),25);expire();var fresh=probe("work");assertTrue(fresh.waitFor(30,TimeUnit.SECONDS));assertEquals("ACCEPTED",state(n.id()));String receipt=sql.queryForObject("SELECT receipt FROM app.notification_deliveries",String.class);
        Files.writeString(Path.of(marker+".release"),"go");assertTrue(old.waitFor(30,TimeUnit.SECONDS));assertEquals(receipt,sql.queryForObject("SELECT receipt FROM app.notification_deliveries",String.class));
    }
    @Test void C01_identityRetentionAndBootstrapFailClosed() {
        var k=new JdbcInbox.Key("test","gp.notification.requests.v1",0,"notification-request-handler");
        assertEquals("OFFSET_GAP",inbox.restorePartition(k,new JdbcInbox.Range("id",3,1,2,null),true,"id",3).partition().state());
        var k2=new JdbcInbox.Key("test","gp.notification.requests.v1",1,"notification-request-handler");
        var p=inbox.restorePartition(k2,new JdbcInbox.Range("id",3,0,2,null),true,"id",3).partition();assertEquals("ACTIVE",p.state());
        assertEquals("OFFSET_GAP",inbox.restorePartition(k2,new JdbcInbox.Range("other",3,0,2,null),true,"other",3).partition().state());
    }
    @Test void B09_realSlow404BudgetEndsThenNextExecutionPosts() throws Exception {
        var n=sample("BUYER_CANCELLED",null);accept(n);var initial=store.claim().orElseThrow();store.start(initial,"POST");expire();
        control(n.id(),Map.of("lookupMs",2700));
        var delayed=new JdbcNotifications(sql,tm) {
            @Override public boolean nextPost(Claim c) {boolean ok=super.nextPost(c);try{Thread.sleep(400);}catch(InterruptedException e){Thread.currentThread().interrupt();}return ok;}
        };
        new RunNotifications(delayed,http).one(System.nanoTime()+Duration.ofSeconds(10).toNanos(),()->false);
        assertEquals("POST",sql.queryForObject("SELECT next_action FROM app.notification_deliveries",String.class));assertEquals("RETRY_WAIT",state(n.id()));
        due();run();assertEquals("ACCEPTED",state(n.id()));
        assertEquals("POST",sql.queryForObject("SELECT action FROM app.notification_delivery_attempts ORDER BY number DESC LIMIT 1",String.class));
    }
    @Test void B10_httpStatusAndInvalidReceiptAreNeverSuccess() throws Exception {
        var status=new java.util.concurrent.atomic.AtomicInteger();
        var server=com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/deliveries",e->{byte[] body="{}".getBytes(StandardCharsets.UTF_8);e.sendResponseHeaders(status.get(),status.get()==204?-1:body.length);if(status.get()!=204)e.getResponseBody().write(body);e.close();});server.start();
        var n=sample("BUYER_CANCELLED",null);var c=new Claim(n.id(),UUID.randomUUID(),json.writeValueAsBytes(n.request()),"POST",1);
        try(var h=new HttpReceiver("http://127.0.0.1:"+server.getAddress().getPort(),api)) {
            for(int code:List.of(200,201,204,302,400,401,403,404,408,409,429,500)) {
                status.set(code);var result=h.call(c,"POST",System.nanoTime()+Duration.ofSeconds(3).toNanos());
                assertEquals(Set.of(408,429,500).contains(code)?"RETRY_WAIT":"SUSPENDED",result.state(),"HTTP "+code);
            }
        }finally{server.stop(0);}
        assertEquals("SUSPENDED",HttpReceiver.receipt(c,new byte[65537]).state());
        assertEquals("SUSPENDED",HttpReceiver.receipt(c,new byte[]{(byte)255}).state());
    }
    @Test void B11_inboxCommitThenProcessHaltReplayIsIdempotent() throws Exception {
        var n=sample("BUYER_CANCELLED",null);Path file=output.resolve("inbox-"+UUID.randomUUID()+".json");Files.write(file,envelope(n,UUID.randomUUID()));Path marker=output.resolve("inbox-marker-"+UUID.randomUUID());
        var p=probe("accept","--file",file.toString(),"--boundary","after-inbox","--marker",marker.toString());assertTrue(p.waitFor(30,TimeUnit.SECONDS));assertEquals(71,p.exitValue());assertEquals(1,count("notifications"));assertEquals(1,count("inbox_processed_messages"));
        var replay=probe("accept","--file",file.toString());assertTrue(replay.waitFor(30,TimeUnit.SECONDS));assertEquals(0,replay.exitValue());assertEquals(1,count("notifications"));run();assertEquals("ACCEPTED",state(n.id()));
    }
    @Test void A07_sameMessageChangedBytesAndOldTemplateRemainImmutable() {
        var n=sample("BUYER_CANCELLED",null);UUID message=UUID.randomUUID();byte[] raw=envelope(n,message);assertTrue(process(n,raw,0).completed());
        var request=n.request();request.put("templateVersion",99);request.put("text","과거 배포에서 고정한 안내. 현재 본인 상세를 확인하세요.");byte[] saved=json.writeValueAsBytes(request);
        sql.update("UPDATE app.notifications SET request=? WHERE id=?",saved,n.id());
        assertTrue(process(n,envelope(n,UUID.randomUUID()),1).completed());assertArrayEquals(saved,sql.queryForObject("SELECT request FROM app.notifications",byte[].class));
        byte[] changed=(new String(raw,StandardCharsets.UTF_8)+" ").getBytes(StandardCharsets.UTF_8);assertEquals("HALTED",process(n,changed,2).state());
        assertEquals(1,count("notifications"));
    }
    @Test void C02_dltOversizeIsBlockedWithoutCreatingProducer() throws Exception {
        var settings=new com.example.notification.config.DltSettings(1000,50,10000,60000,"localhost:1",10000,10000,30000,35000);
        try(var transport=new KafkaDltTransport(settings,"gp.notification.requests.dlt.v1")) {
            var e=assertThrows(org.apache.kafka.common.errors.RecordTooLargeException.class,()->transport.send(UUID.randomUUID(),new byte[KafkaDltTransport.MAX_BYTES]));
            assertFalse(com.example.notification.infrastructure.messaging.DeliveryFailure.classify(e).retryable());
        }
    }

    @Test void operatorResumesUnknownDeliveryAfterActualEofAndPreservesOneOriginalReceipt() throws Exception {
        var n=sample("BUYER_CANCELLED",null);accept(n);control(n.id(),Map.of("dropOnce",true));run();assertEquals("RETRY_WAIT",state(n.id()));
        sql.update("UPDATE app.notification_deliveries SET state='SUSPENDED',error_code='VERIFICATION_INTERRUPTED' WHERE notification_id=? AND state='RETRY_WAIT'",n.id());
        var before=sql.queryForMap("SELECT * FROM app.notification_deliveries WHERE notification_id=?",n.id());assertEquals("LOOKUP",before.get("next_action"));
        var operations=new com.example.notification.operations.infrastructure.OperationsStore(sql,tm);
        var command=new com.example.notification.operations.domain.RecoveryCommand(com.example.notification.operations.domain.RecoveryCommand.Action.RESUME_NOTIFICATION,
            new com.example.notification.operations.domain.RecoveryCommand.Target("NOTIFICATION",n.id(),null,null,null,null,null,null,null,null),((Number)before.get("recovery_version")).longValue(),"CAUSE_FIXED","resume existing receipt lookup",null);
        var accepted=operations.accept(UUID.randomUUID(),UUID.randomUUID().toString(),command);var execution=operations.claim(accepted.requestId(),UUID.randomUUID(),null).orElseThrow();assertTrue(operations.reserve(execution));operations.scheduleWork(execution);
        var after=sql.queryForMap("SELECT * FROM app.notification_deliveries WHERE notification_id=?",n.id());
        for(String field:List.of("next_action","attempts","first_failed_at"))assertEquals(before.get(field),after.get(field));
        run();assertEquals("ACCEPTED",state(n.id()));
        assertEquals(2,sql.queryForObject("SELECT count(*) FROM app.notification_delivery_attempts WHERE notification_id=?",Integer.class,n.id()));
        assertEquals("LOOKUP",sql.queryForObject("SELECT action FROM app.notification_delivery_attempts WHERE notification_id=? ORDER BY number DESC LIMIT 1",String.class,n.id()));
        var receipt=sql.queryForObject("SELECT receipt FROM app.notification_deliveries WHERE notification_id=?",String.class,n.id());
        assertNotNull(receipt);assertThrows(com.example.notification.operations.domain.RecoveryCommand.Problem.class,()->operations.accept(UUID.randomUUID(),UUID.randomUUID().toString(),command));
    }
}

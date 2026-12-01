package com.example.notification.infrastructure;

import com.example.notification.application.*;
import com.example.notification.application.NotificationStore.*;
import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.charset.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.*;
import tools.jackson.databind.json.JsonMapper;

public final class HttpReceiver implements Receiver,AutoCloseable {
    private final URI base;
    private final String credential;
    private final ExecutorService io=Executors.newVirtualThreadPerTaskExecutor();
    private static final JsonMapper JSON=JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    public HttpReceiver(String url,String credential) {
        base=URI.create(url); this.credential=credential;
        if(!Set.of("http","https").contains(base.getScheme()) || base.getHost()==null || base.getUserInfo()!=null
                || base.getQuery()!=null || base.getFragment()!=null || !Set.of("","/").contains(base.getPath())
                || credential==null || !credential.matches("[A-Za-z0-9_-]{32,128}")) throw new IllegalArgumentException("Receiver address/credential");
    }
    @Override public Outcome call(Claim c,String action,long deadline) {
        if(TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("HTTP outside transaction");
        var connection=new AtomicReference<HttpURLConnection>();
        var started=new AtomicInteger(); // 0=not sent, 1=may have reached receiver, -1=cancelled before send
        long remaining=deadline-System.nanoTime(); if(remaining<=0) return Outcome.retry("HTTP_NOT_STARTED_BUDGET");
        Future<Outcome> task=io.submit(()->{
            var url=base.resolve(action.equals("POST")?"/deliveries":"/deliveries/"+c.id()+"?channel=TEST_HTTP");
            var h=(HttpURLConnection)url.toURL().openConnection(); connection.set(h);
            try {
                if(System.nanoTime()>=deadline) return Outcome.retry("HTTP_NOT_STARTED_BUDGET");
                h.setInstanceFollowRedirects(false); h.setConnectTimeout(millis(deadline)); h.setReadTimeout(millis(deadline));
                h.setRequestMethod(action.equals("POST")?"POST":"GET"); h.setRequestProperty("Authorization","Bearer "+credential);
                h.setRequestProperty("Accept","application/json");
                if(System.nanoTime()>=deadline || !started.compareAndSet(0,1)) return Outcome.retry("HTTP_NOT_STARTED_BUDGET");
                if(action.equals("POST")) {
                    h.setRequestProperty("Content-Type","application/json"); h.setDoOutput(true);
                    // Fixed streaming disables the implementation's automatic replay of POST.
                    h.setFixedLengthStreamingMode(c.request().length);
                    try(var out=h.getOutputStream()) { out.write(c.request()); }
                }
                h.setReadTimeout(millis(deadline)); int status=h.getResponseCode();
                if(action.equals("LOOKUP") && status==404) return new Outcome("NOT_FOUND","HTTP_404",null);
                if(status>=500 || status==408 || status==429) return Outcome.retry("HTTP_"+status);
                if(!(action.equals("POST")?(status==200 || status==201):status==200)) return Outcome.suspended("HTTP_CONTRACT_"+status);
                try(var in=h.getInputStream()) { return receipt(c,in.readNBytes(65537)); }
            } finally { h.disconnect(); }
        });
        try { return task.get(Math.max(1,deadline-System.nanoTime()),TimeUnit.NANOSECONDS); }
        catch(TimeoutException e) { return Outcome.retry(started.compareAndSet(0,-1)?"HTTP_NOT_STARTED_BUDGET":"HTTP_TIMEOUT"); }
        catch(InterruptedException e) { Thread.currentThread().interrupt(); return Outcome.retry("HTTP_INTERRUPTED"); }
        catch(ExecutionException e) { return Outcome.retry(e.getCause() instanceof SocketTimeoutException?"HTTP_TIMEOUT":"HTTP_TRANSPORT"); }
        finally { task.cancel(true); var h=connection.get(); if(h!=null) h.disconnect(); }
    }
    private static int millis(long deadline) throws SocketTimeoutException {
        long left=deadline-System.nanoTime(); if(left<=0) throw new SocketTimeoutException();
        return (int)Math.max(1,TimeUnit.NANOSECONDS.toMillis(left));
    }
    public static Outcome receipt(Claim c,byte[] raw) {
        try {
            if(raw.length>65536) throw new IllegalArgumentException();
            StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(raw));
            var n=JSON.readTree(raw); var request=JSON.readTree(c.request());
            if(n==null || !n.isObject()) throw new IllegalArgumentException();
            for(String field:List.of("notificationId","groupPurchaseId","roundId","participationId","buyerId","notificationType","channel"))
                if(!Objects.equals(n.get(field),request.get(field))) throw new IllegalArgumentException();
            String fingerprint=HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(c.request()));
            if(!fingerprint.equals(n.get("requestSha256").asString())) throw new IllegalArgumentException();
            String receipt=n.get("receiptId").asString(); if(!UUID.fromString(receipt).toString().equals(receipt)) throw new IllegalArgumentException();
            String time=n.get("decidedAt").asString(); Instant decided=Instant.parse(time);
            if(!com.example.notification.domain.Notification.time(decided).equals(time)) throw new IllegalArgumentException();
            String state=n.get("state").asString(); if(!Set.of("ACCEPTED","EXPIRED").contains(state)) throw new IllegalArgumentException();
            var limit=request.get("notAfter");
            if(limit.isNull()) { if(!state.equals("ACCEPTED")) throw new IllegalArgumentException(); }
            else if(state.equals("ACCEPTED")!=decided.isBefore(Instant.parse(limit.asString()))) throw new IllegalArgumentException();
            return new Outcome(state,null,new String(raw,StandardCharsets.UTF_8));
        } catch(Exception e) { return Outcome.suspended("RECEIPT_CONTRADICTION"); }
    }
    @Override public void close() { io.shutdownNow(); }
}

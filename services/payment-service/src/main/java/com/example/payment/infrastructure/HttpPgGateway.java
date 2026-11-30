package com.example.payment.infrastructure;

import com.example.payment.application.*;
import com.example.payment.application.PaymentStore.*;
import java.io.*;
import java.net.*;
import java.time.Instant;
import java.util.*;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.*;
import tools.jackson.databind.json.JsonMapper;

public class HttpPgGateway implements PgGateway {
    private final URI base;
    private final String credential;
    private final int connectMs,readMs;
    private final JsonMapper json=JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    public HttpPgGateway(String base,String credential,int connectMs,int readMs) {
        this.base=URI.create(base); this.credential=credential; this.connectMs=connectMs; this.readMs=readMs;
        if(!Set.of("http","https").contains(this.base.getScheme()) || this.base.getHost()==null || this.base.getUserInfo()!=null
                || this.base.getQuery()!=null || this.base.getFragment()!=null || !Set.of("","/").contains(this.base.getPath())
                || credential==null || !credential.matches("[A-Za-z0-9_-]{32,128}") || connectMs<1 || readMs<1)
            throw new IllegalArgumentException("Invalid PG address/credential/timeouts");
    }
    private record Reply(int status, byte[] body) { }
    @Override public Outcome execute(Claim c) {
        if(TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("PG HTTP cannot run in a DB transaction");
        try {
            String resource=c.kind().equals("APPROVAL")?"approvals":"refunds";
            Reply reply;
            String recovery="";
            if(c.action().equals("LOOKUP")) {
                reply=request("GET","/pg/v1/"+resource+"/"+c.businessId(),c);
                recovery="LOOKUP_404_";
                if(reply.status()!=404) {
                    Outcome observed=classify(c,reply.status(),reply.body());
                    if(!"RETRYABLE_FAILURE".equals(observed.observation())) return observed;
                    recovery="LOOKUP_RETRYABLE_FAILURE_";
                }
            }
            reply=request("POST","/pg/v1/"+resource,c);
            Outcome result=classify(c,reply.status(),reply.body());
            return new Outcome(result.result(),result.operationId(),result.completedAt(),result.errorCode(),result.suspended(),result.transientFailure(),recovery+"POST_"+result.observation());
        } catch(IOException e) {
            return Outcome.unknown(e instanceof SocketTimeoutException?"PG_TIMEOUT":"PG_TRANSPORT",false,true,"TRANSPORT_UNCERTAIN");
        }
    }
    private Reply request(String method,String path,Claim c) throws IOException {
        var connection=(HttpURLConnection)base.resolve(path).toURL().openConnection();
        connection.setInstanceFollowRedirects(false); connection.setConnectTimeout(connectMs); connection.setReadTimeout(readMs);
        connection.setRequestMethod(method); connection.setRequestProperty("Authorization","Bearer "+credential);
        connection.setRequestProperty("X-Request-Id",UUID.randomUUID().toString().replace("-",""));
        connection.setRequestProperty("Accept","application/json");
        try {
            if(method.equals("POST")) {
                var body=new LinkedHashMap<String,Object>(); body.put("paymentAttemptId",c.paymentAttemptId().toString());
                if(c.kind().equals("REFUND")) body.put("refundId",c.businessId().toString());
                body.put("amount",c.amount()); body.put("currency",c.currency());
                byte[] bytes=json.writeValueAsBytes(body);
                connection.setRequestProperty("Content-Type","application/json"); connection.setRequestProperty("Idempotency-Key",c.key());
                // Streaming mode prevents HttpURLConnection from buffering/replaying a POST on connection failure.
                connection.setDoOutput(true); connection.setFixedLengthStreamingMode(bytes.length);
                try(var stream=connection.getOutputStream()) { stream.write(bytes); }
            }
            int status=connection.getResponseCode();
            var input=status>=400?connection.getErrorStream():connection.getInputStream();
            if(input==null) return new Reply(status,new byte[0]);
            try(input) { return new Reply(status,input.readNBytes(65537)); }
        } finally { connection.disconnect(); }
    }

    public Outcome classify(Claim c,int status,byte[] body) {
        if(status>=500 || status==408 || status==429) return Outcome.unknown("PG_UNAVAILABLE",false,true,"HTTP_"+status);
        if(status!=200 && status!=202) return Outcome.unknown("PG_HTTP_CONTRACT",true,false,"HTTP_"+status);
        try {
            if(body.length>65536) throw new IllegalArgumentException();
            var n=json.readTree(body);
            if(n==null || !n.isObject()) throw new IllegalArgumentException();
            UUID operation=uuid(n,"operationId");
            if(!c.kind().equals(text(n,"kind")) || !c.paymentAttemptId().equals(uuid(n,"paymentAttemptId"))
                    || !n.path("amount").isIntegralNumber() || !n.path("amount").canConvertToLong() || c.amount()!=n.path("amount").longValue()
                    || !c.currency().equals(text(n,"currency"))) throw new IllegalArgumentException();
            boolean approval=c.kind().equals("APPROVAL");
            if(approval) { nil(n,"refundId"); nil(n,"approvalOperationId"); nil(n,"refundedAt"); }
            else if(!c.businessId().equals(uuid(n,"refundId")) || !Objects.equals(c.approvalOperationId(),uuid(n,"approvalOperationId"))) throw new IllegalArgumentException();
            if(!approval) nil(n,"approvedAt");
            Instant accepted=Instant.parse(text(n,"acceptedAt"));
            String pgStatus=text(n,"status");
            if(pgStatus.equals("SUCCEEDED")) {
                if(status!=200) throw new IllegalArgumentException();
                Instant completed=Instant.parse(text(n,approval?"approvedAt":"refundedAt"));
                if(completed.isBefore(accepted) || completed.getNano()%1000!=0) throw new IllegalArgumentException();
                nil(n,"failureCode");
                return new Outcome(approval?"APPROVED":"REFUNDED",operation,completed,null,false,false,"SUCCEEDED");
            }
            nil(n,approval?"approvedAt":"refundedAt");
            if(pgStatus.equals("DECLINED") && approval && status==200 && "APPROVAL_DECLINED".equals(text(n,"failureCode")))
                return new Outcome("DECLINED",operation,null,"APPROVAL_DECLINED",false,false,"DECLINED");
            if(pgStatus.equals("PENDING")) { nil(n,"failureCode"); return Outcome.unknown(null,false,false,"PENDING"); }
            if(pgStatus.equals("RETRYABLE_FAILURE") && "PG_TEMPORARILY_UNAVAILABLE".equals(text(n,"failureCode")))
                return Outcome.unknown("PG_RETRYABLE_FAILURE",false,true,"RETRYABLE_FAILURE");
            throw new IllegalArgumentException();
        } catch(RuntimeException e) { return Outcome.unknown("PG_RESPONSE_MISMATCH",true,false,"INVALID_RESPONSE"); }
    }
    private String text(JsonNode n,String field) {
        if(!n.has(field) || !n.get(field).isString()) throw new IllegalArgumentException(); return n.get(field).asString();
    }
    private UUID uuid(JsonNode n,String field) {
        String value=text(n,field); UUID id=UUID.fromString(value); if(!id.toString().equals(value)) throw new IllegalArgumentException(); return id;
    }
    private void nil(JsonNode n,String field) { if(!n.has(field) || !n.get(field).isNull()) throw new IllegalArgumentException(); }
}

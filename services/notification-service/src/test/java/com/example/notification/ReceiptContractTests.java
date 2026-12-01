package com.example.notification;

import com.example.notification.application.NotificationStore.Claim;
import com.example.notification.domain.Notification;
import com.example.notification.infrastructure.HttpReceiver;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import tools.jackson.databind.json.JsonMapper;

class ReceiptContractTests {
    final JsonMapper json=JsonMapper.builder().build();
    final Instant d=Instant.parse("2026-12-01T00:00:00.000000Z");
    Notification sample(String type) {
        UUID p=UUID.randomUUID();return new Notification(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),p,UUID.randomUUID(),type,
            type.equals("PAYMENT_OPENED")?d.minusSeconds(604800):null,type.equals("PAYMENT_OPENED")?d:null,100,"KRW","/api/participations/mine/"+p);
    }
    Claim claim(Notification n) { return new Claim(n.id(),UUID.randomUUID(),json.writeValueAsBytes(n.request()),"LOOKUP",1); }
    Map<String,Object> receipt(Notification n,Claim c,String state,Instant time) throws Exception {
        var r=new LinkedHashMap<String,Object>();var facts=n.facts();
        for(String k:List.of("notificationId","groupPurchaseId","roundId","participationId","buyerId","notificationType","channel"))r.put(k,facts.get(k));
        r.put("receiptId",UUID.randomUUID().toString());r.put("requestSha256",HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(c.request())));
        r.put("state",state);r.put("decidedAt",Notification.time(time));return r;
    }
    @Test void deadlineReceiptBoundariesUseReceiverDecisionRatherThanLocalClock() throws Exception {
        var n=sample("PAYMENT_OPENED");var c=claim(n);
        assertEquals("ACCEPTED",HttpReceiver.receipt(c,json.writeValueAsBytes(receipt(n,c,"ACCEPTED",d.minusNanos(1000)))).state());
        assertEquals("EXPIRED",HttpReceiver.receipt(c,json.writeValueAsBytes(receipt(n,c,"EXPIRED",d))).state());
        assertEquals("SUSPENDED",HttpReceiver.receipt(c,json.writeValueAsBytes(receipt(n,c,"ACCEPTED",d))).state());
        assertEquals("SUSPENDED",HttpReceiver.receipt(c,json.writeValueAsBytes(receipt(n,c,"EXPIRED",d.minusNanos(1000)))).state());
        var fact=sample("BUYER_CANCELLED");var other=claim(fact);
        assertEquals("SUSPENDED",HttpReceiver.receipt(other,json.writeValueAsBytes(receipt(fact,other,"EXPIRED",d))).state());
    }
    @Test void everyBusinessLinkFingerprintStateIdAndTimestampMustMatch() throws Exception {
        var n=sample("BUYER_CANCELLED");var c=claim(n);var valid=receipt(n,c,"ACCEPTED",d);
        assertEquals("ACCEPTED",HttpReceiver.receipt(c,json.writeValueAsBytes(valid)).state());
        for(String field:List.of("notificationId","groupPurchaseId","roundId","participationId","buyerId","notificationType","channel","receiptId","requestSha256","state","decidedAt")) {
            var invalid=new LinkedHashMap<>(valid);invalid.put(field,"incorrect");
            assertEquals("SUSPENDED",HttpReceiver.receipt(c,json.writeValueAsBytes(invalid)).state(),field);
        }
    }
    @Test void duplicateKeysTrailingTokensAndNonMicrosecondTimeAreRejected() throws Exception {
        var n=sample("BUYER_CANCELLED");var c=claim(n);var valid=receipt(n,c,"ACCEPTED",d);String raw=json.writeValueAsString(valid);
        for(String invalid:List.of(raw+" {}",raw.replace("\"state\":\"ACCEPTED\"","\"state\":\"ACCEPTED\",\"state\":\"ACCEPTED\""),raw.replace(".000000Z","Z")))
            assertEquals("SUSPENDED",HttpReceiver.receipt(c,invalid.getBytes(java.nio.charset.StandardCharsets.UTF_8)).state());
    }
}

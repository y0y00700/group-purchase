package com.example.notification.interfaces;

import com.example.notification.application.inbox.*;
import com.example.notification.domain.Notification;
import java.time.Instant;
import java.util.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

public final class NotificationInputs {
    private NotificationInputs() { }
    public static UUID uuid(JsonNode n) {
        if(n==null || !n.isString()) throw new MessageRejected("NOTIFICATION_UUID");
        try { var u=UUID.fromString(n.asString()); if(u.toString().equals(n.asString())) return u; }
        catch(IllegalArgumentException ignored) { }
        throw new MessageRejected("NOTIFICATION_UUID");
    }
    private static String text(JsonNode n,String k) {
        if(!n.has(k) || !n.get(k).isString()) throw new MessageRejected("NOTIFICATION_FIELD"); return n.get(k).asString();
    }
    private static Instant time(JsonNode n,String k) {
        if(!n.has(k)) throw new MessageRejected("NOTIFICATION_TIME_MISSING");
        if(n.get(k).isNull()) return null;
        try { String s=text(n,k); Instant t=Instant.parse(s);
            if(s.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\\.[0-9]{6}Z") && Notification.time(t).equals(s)) return t;
        } catch(java.time.DateTimeException ignored) { }
        throw new MessageRejected("NOTIFICATION_TIME");
    }
    public static Notification parse(IncomingMessage m) {
        var n=JsonMapper.builder().build().valueToTree(m.payload());
        try {
            var amount=n.get("amount");
            if(amount==null || !amount.isIntegralNumber() || !amount.canConvertToLong()) throw new MessageRejected("NOTIFICATION_AMOUNT");
            var p=uuid(n.get("participationId")); var id=uuid(n.get("notificationId"));
            if(!p.equals(m.participationId()) || !id.equals(m.businessId()) || m.sequence()!=null) throw new MessageRejected("NOTIFICATION_CONTEXT");
            return new Notification(id,m.groupPurchaseId(),uuid(n.get("roundId")),p,uuid(n.get("buyerId")),text(n,"notificationType"),
                    time(n,"openedAt"),time(n,"approvalDeadline"),amount.longValue(),text(n,"currency"),text(n,"detailPath"));
        } catch(IllegalArgumentException e) { throw new MessageRejected("NOTIFICATION_INPUT"); }
    }
}

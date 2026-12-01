package com.example.notification.domain;

import java.time.*;
import java.util.*;

/** Immutable producer facts. Delivery never changes purchase/payment decisions. */
public record Notification(UUID id, UUID groupPurchaseId, UUID roundId, UUID participationId,
        UUID buyerId, String type, Instant openedAt, Instant deadline, long amount, String currency, String detailPath) {
    public static final String CHANNEL="TEST_HTTP";
    public Notification {
        Objects.requireNonNull(id); Objects.requireNonNull(groupPurchaseId); Objects.requireNonNull(roundId);
        Objects.requireNonNull(participationId); Objects.requireNonNull(buyerId);
        if(!Set.of("PAYMENT_OPENED","BUYER_CANCELLED","PURCHASE_CONFIRMED","PURCHASE_EXPIRED").contains(type)
                || amount<=0 || !"KRW".equals(currency) || !("/api/participations/mine/"+participationId).equals(detailPath)
                || (openedAt==null)!=(deadline==null) || (openedAt!=null && !openedAt.isBefore(deadline))
                || (type.equals("PAYMENT_OPENED") && openedAt==null)) throw new IllegalArgumentException("NOTIFICATION_INPUT");
    }
    public Instant notAfter() { return type.equals("PAYMENT_OPENED")?deadline:null; }
    public Map<String,Object> facts() {
        var m=new LinkedHashMap<String,Object>();
        m.put("notificationId",id.toString()); m.put("groupPurchaseId",groupPurchaseId.toString());
        m.put("roundId",roundId.toString()); m.put("participationId",participationId.toString()); m.put("buyerId",buyerId.toString());
        m.put("notificationType",type); m.put("channel",CHANNEL); m.put("openedAt",time(openedAt));
        m.put("approvalDeadline",time(deadline)); m.put("amount",amount); m.put("currency",currency); m.put("detailPath",detailPath);
        return m;
    }
    public Map<String,Object> request() {
        var m=facts(); m.put("templateVersion",1); m.put("locale","ko-KR"); m.put("notAfter",time(notAfter()));
        String fact=switch(type) {
            case "PAYMENT_OPENED" -> "해당 회차의 결제가 개시되었습니다. 절대 기한: "+deadline.atZone(ZoneId.of("Asia/Seoul"))+" (KST). 현재 본인의 결제 가능 여부는 상세에서 확인하세요.";
            case "BUYER_CANCELLED" -> "참여 취소가 접수되었습니다. 본인 상세에서 현재 상태와 환불 필요 여부·진행 상황을 확인하세요.";
            case "PURCHASE_CONFIRMED" -> "공동구매가 성사되었습니다. 본인 참여의 현재 구매 상태는 상세에서 확인하세요.";
            default -> "공동구매가 무산되었습니다. 본인 상세에서 현재 참여 상태와 환불 진행 상황을 확인하세요.";
        };
        m.put("text",fact+" 이 안내는 발생한 사실을 알리며, 현재 상태는 "+detailPath+" 에서 확인하세요."); return m;
    }
    public static String time(Instant t) { return t==null?null:new java.time.format.DateTimeFormatterBuilder().appendInstant(6).toFormatter().format(t); }
}

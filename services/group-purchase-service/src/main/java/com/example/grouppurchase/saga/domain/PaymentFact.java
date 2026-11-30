package com.example.grouppurchase.saga.domain;

import java.math.*;
import java.time.*;
import java.time.format.DateTimeFormatterBuilder;
import java.util.*;

/** Validates every observation, including duplicates and observations arriving out of order. */
public record PaymentFact(String result, Long amount, String currency, UUID operationId,
        Instant completedAt, Instant deadline, UUID approvalOperationId) {
    public static PaymentFact parse(Map<String,Object> p, boolean refund) {
        String result=text(p,"result",false);
        if(!(refund?Set.of("UNKNOWN","REFUNDED"):Set.of("UNKNOWN","APPROVED","DECLINED","STOPPED_BEFORE_APPROVAL")).contains(result)) fail();
        Long amount=number(p,"amount"); String currency=text(p,"currency",true);
        boolean stopped=result.equals("STOPPED_BEFORE_APPROVAL");
        if(stopped && (amount==null)!=(currency==null)) fail();
        if((!stopped || amount!=null) && (amount==null || amount<=0 || !"KRW".equals(currency))) fail();
        UUID operation=id(p,"pgOperationId");
        Instant completed=time(p,refund?"refundedAt":"approvedAt");
        Instant deadline=refund?null:time(p,"approvalDeadline");
        UUID approval=refund?id(p,"approvalOperationId"):null;
        String failure=text(p,"failureCode",true);
        boolean success=result.equals(refund?"REFUNDED":"APPROVED");
        if(success && (operation==null || completed==null || failure!=null)) fail();
        if(!success && completed!=null) fail();
        if(result.equals("STOPPED_BEFORE_APPROVAL") && operation!=null) fail();
        if(result.equals("DECLINED") && (operation==null || failure==null)) fail();
        // 015 reports a legitimate PG PENDING observation as UNKNOWN with failureCode=null.
        if(!refund && !stopped && deadline==null) fail();
        if(stopped && (amount==null)!=(deadline==null)) fail();
        if(refund && approval==null) fail();
        return new PaymentFact(result,amount,currency,operation,completed,deadline,approval);
    }
    private static Object field(Map<String,Object> p,String key) { if(!p.containsKey(key)) fail(); return p.get(key); }
    private static String text(Map<String,Object> p,String key,boolean nullable) {
        Object v=field(p,key); if(v==null && nullable) return null;
        if(!(v instanceof String s) || s.isBlank()) { fail(); return null; } return (String)v;
    }
    private static Long number(Map<String,Object> p,String key) {
        Object v=field(p,key); if(v==null)return null;
        try {
            if(v instanceof Byte || v instanceof Short || v instanceof Integer || v instanceof Long) return ((Number)v).longValue();
            if(v instanceof BigInteger n) return n.longValueExact();
        } catch(ArithmeticException ignored) { }
        fail(); return null;
    }
    private static UUID id(Map<String,Object> p,String key) {
        String s=text(p,key,true); if(s==null)return null;
        try { UUID id=UUID.fromString(s); if(id.toString().equals(s)) return id; } catch(IllegalArgumentException ignored) { }
        fail(); return null;
    }
    private static Instant time(Map<String,Object> p,String key) {
        String s=text(p,key,true); if(s==null)return null;
        try { Instant t=Instant.parse(s); if(new DateTimeFormatterBuilder().appendInstant(6).toFormatter().format(t).equals(s))return t; }
        catch(DateTimeException ignored) { } fail(); return null;
    }
    private static void fail() { throw new Conflict("INVALID_PAYMENT_RESULT"); }
    public static final class Conflict extends RuntimeException { public Conflict(String code) { super(code); } }
}

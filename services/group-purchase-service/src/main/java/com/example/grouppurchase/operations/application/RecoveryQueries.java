package com.example.grouppurchase.operations.application;
import java.util.*;

/** Framework-free operational read models, supplied by the owner adapter. */
public interface RecoveryQueries {
    record Page(List<Map<String,Object>> items,String nextCursor,String consumerStatus) { }
    Map<String,Object> request(UUID id);
    Map<String,Object> failure(UUID id);
    Map<String,Object> download(UUID actor,UUID id);
    Map<String,Object> workItem(String kind,UUID id,String paymentKind);
    Page list(String resource,String kind,String state,String cursor,int limit,String paymentKind);
}

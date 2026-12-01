package com.example.grouppurchase.operations.infrastructure;
import com.example.grouppurchase.operations.application.RecoveryQueries;
import com.example.grouppurchase.infrastructure.messaging.InboxConsumerLoop;
import java.util.*;
import org.springframework.stereotype.Component;

@Component
public final class OperationsQueryAdapter implements RecoveryQueries {
    private final OperationsStore store;private final InboxConsumerLoop consumer;
    public OperationsQueryAdapter(OperationsStore store,InboxConsumerLoop consumer){this.store=store;this.consumer=consumer;}
    public Map<String,Object> request(UUID id){var row=clean(store.request(id));row.put("consumerStatus",consumer.status());return row;}
    public Map<String,Object> failure(UUID id){return clean(store.failure(id));}
    public Map<String,Object> download(UUID actor,UUID id){return clean(store.download(actor,id));}
    public Map<String,Object> workItem(String kind,UUID id,String paymentKind){return clean(store.workItem(kind,id,paymentKind));}
    public Page list(String resource,String kind,String state,String cursor,int limit,String paymentKind){
        var page=store.list(resource,kind,state,cursor,limit,paymentKind);return new Page(page.items().stream().map(this::clean).toList(),page.nextCursor(),consumer.status());
    }
    private Map<String,Object> clean(Map<String,Object> source){var result=new LinkedHashMap<String,Object>();source.forEach((k,v)->result.put(k,value(v)));return result;}
    private Object value(Object v){
        if(v instanceof java.sql.Timestamp timestamp)return timestamp.toInstant();
        if(v instanceof Map<?,?> map){var result=new LinkedHashMap<String,Object>();map.forEach((k,item)->result.put(k.toString(),value(item)));return result;}
        if(v instanceof List<?> list)return list.stream().map(this::value).toList();return v;
    }
}

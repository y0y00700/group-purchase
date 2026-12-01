package com.example.grouppurchase.operations.interfaces;

import com.example.grouppurchase.operations.domain.RecoveryCommand;
import com.example.grouppurchase.operations.domain.RecoveryCommand.Problem;
import com.example.grouppurchase.operations.application.RecoveryOperations;
import com.example.grouppurchase.operations.infrastructure.web.OperationsBoundary;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.URI;
import java.util.*;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping("/api/operations/group-purchase")
public final class OperationsController {
    private final RecoveryOperations operations;
    private final JsonMapper json=JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT).build();
    public OperationsController(RecoveryOperations operations){this.operations=operations;}
    private UUID actor(HttpServletRequest r){return (UUID)r.getAttribute(OperationsBoundary.ACTOR);}
    private String key(HttpServletRequest r){var headers=Collections.list(r.getHeaders("Idempotency-Key"));if(headers.size()!=1)throw new Problem(Problem.Kind.INVALID_INPUT,"INVALID_IDEMPOTENCY_KEY");return headers.getFirst();}
    private <T>T body(HttpServletRequest r,Class<T> type) throws IOException {
        if(r.getContentType()==null || !r.getContentType().split(";",2)[0].strip().equalsIgnoreCase("application/json"))throw new Problem(Problem.Kind.INVALID_INPUT,"JSON_REQUIRED");
        byte[] bytes=r.getInputStream().readNBytes(32769);if(bytes.length>32768)throw new Problem(Problem.Kind.INVALID_INPUT,"BODY_TOO_LARGE");
        try{return json.readValue(bytes,type);}catch(RuntimeException e){throw new Problem(Problem.Kind.INVALID_INPUT,"INVALID_JSON");}
    }
    @PostMapping("/requests") ResponseEntity<?> accept(HttpServletRequest r)throws IOException {
        var accepted=operations.accept(actor(r),key(r),body(r,RecoveryOperations.Input.class));return ResponseEntity.accepted().location(URI.create(accepted.location())).body(accepted);
    }
    @PostMapping("/requests/{id}/resumptions") ResponseEntity<?> resume(@PathVariable UUID id,HttpServletRequest r)throws IOException{return manual(id,r,false);}
    @PostMapping("/requests/{id}/withdrawals") ResponseEntity<?> withdraw(@PathVariable UUID id,HttpServletRequest r)throws IOException{return manual(id,r,true);}
    private ResponseEntity<?> manual(UUID id,HttpServletRequest r,boolean withdraw)throws IOException {
        var accepted=operations.manual(actor(r),key(r),id,body(r,RecoveryOperations.Manual.class),withdraw);return ResponseEntity.accepted().location(URI.create(accepted.location())).body(accepted);
    }
    @GetMapping("/requests/{id}") Object request(@PathVariable UUID id){return operations.request(id);}
    @GetMapping("/failures/{id}") Object failure(@PathVariable UUID id){return operations.failure(id);}
    @GetMapping("/failures/{id}/source") Object source(@PathVariable UUID id,HttpServletRequest r){return operations.download(actor(r),id);}
    @GetMapping("/work-items/{kind}/{id}") Object work(@PathVariable String kind,@PathVariable UUID id,@RequestParam(required=false)String paymentKind){return operations.workItem(kind,id,paymentKind);}
    @GetMapping({"/requests","/partitions","/work-items"}) Object list(HttpServletRequest r,@RequestParam(required=false)String kind,@RequestParam(required=false)String state,
            @RequestParam(required=false)String cursor,@RequestParam(defaultValue="20")int limit,@RequestParam(required=false)String paymentKind){
        var path=r.getRequestURI();var page=operations.list(path.substring(path.lastIndexOf('/')+1),kind,state,cursor,limit,paymentKind);
        return page;
    }
}

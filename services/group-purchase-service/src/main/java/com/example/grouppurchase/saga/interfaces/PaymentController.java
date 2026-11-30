package com.example.grouppurchase.saga.interfaces;

import com.example.grouppurchase.saga.application.Payments;
import com.example.grouppurchase.web.*;
import com.example.grouppurchase.web.GatewayIdentityInterceptor.*;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.*;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import static com.example.grouppurchase.application.RequestFailure.INVALID_REQUEST;

@RestController
@RequiresRole(Role.BUYER)
public class PaymentController {
    private final Payments payments;
    public PaymentController(Payments payments) { this.payments=payments; }
    @PostMapping(path="/api/participations/{id}/payment-attempts",produces=MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<byte[]> request(@RequestAttribute(GatewayIdentityInterceptor.IDENTITY) Identity identity,
            @PathVariable String id,HttpServletRequest request,@RequestBody(required=false) byte[] body) {
        if(body!=null && body.length>0) throw INVALID_REQUEST.exception();
        var receipt=payments.request(identity.memberId(),ApiInput.id(id),ApiInput.key(Collections.list(request.getHeaders("Idempotency-Key"))));
        return ResponseEntity.accepted().location(URI.create(receipt.location())).contentType(MediaType.APPLICATION_JSON)
                .body(receipt.body().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    @GetMapping(path="/api/payment-attempts/mine/{id}",produces=MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Map<String,Object>> detail(@RequestAttribute(GatewayIdentityInterceptor.IDENTITY) Identity identity,@PathVariable String id) {
        var detail=payments.detail(identity.memberId(),ApiInput.id(id));
        var response=ResponseEntity.ok();
        if(!"APPLIED".equals(detail.get("progress")) || Set.of("REQUESTED","CHECKING_RESULT").contains(Objects.toString(detail.get("refundProgress"),"")))
            response.header("Retry-After","2");
        return response.body(detail);
    }
}

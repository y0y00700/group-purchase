package com.example.payment;

import com.example.payment.application.PaymentStore;
import com.example.payment.application.inbox.*;
import com.example.payment.domain.PaymentCommand;
import com.example.payment.interfaces.PaymentCommandHandler;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

class PaymentContractTests {
    PaymentStore capture=new PaymentStore() {
        public void accept(PaymentCommand c) { }
        public List<Candidate> due(){throw new UnsupportedOperationException();}
        public Optional<Claim> claim(Candidate c,Duration d){throw new UnsupportedOperationException();}
        public boolean save(Claim c,Outcome o){throw new UnsupportedOperationException();}
    };
    IncomingMessage incoming(Map<String,Object> payload) {
        UUID id=UUID.randomUUID(); return new IncomingMessage(id,"PaymentApprovalRequested",id,id,id,id,1L,null,payload);
    }
    @Test void positiveLongMaximumAndUnknownOptionalFieldsRemainCompatible() {
        var handler=new PaymentCommandHandler("PaymentApprovalRequested",capture);
        assertDoesNotThrow(()->handler.handle(incoming(Map.of("amount",Long.MAX_VALUE,"currency","KRW","approvalDeadline","2026-01-01T00:00:00.000000Z","futureOptional",true))));
    }
    @TestFactory Collection<DynamicTest> invalidApprovalInputsAreRejected() {
        var inputs=new ArrayList<Map<String,Object>>();
        for(Object amount:List.of(0,-1,"100",100.0,new java.math.BigInteger("9223372036854775808")))
            inputs.add(Map.of("amount",amount,"currency","KRW","approvalDeadline","2026-01-01T00:00:00.000000Z"));
        inputs.add(Map.of("amount",100,"currency","USD","approvalDeadline","2026-01-01T00:00:00.000000Z"));
        inputs.add(Map.of("amount",100,"currency","KRW","approvalDeadline","2026-01-01T00:00:00Z"));
        inputs.add(Map.of("amount",100,"currency","KRW"));
        return inputs.stream().map(p->DynamicTest.dynamicTest(p.toString(),()->assertThrows(MessageRejected.class,()->new PaymentCommandHandler("PaymentApprovalRequested",capture).handle(incoming(p))))).toList();
    }
    @Test void immutableContextAndDeadlineAreComparedButStopReasonsCanDiffer() {
        UUID id=UUID.randomUUID(); Instant deadline=Instant.parse("2026-01-01T00:00:00Z");
        var c=new PaymentCommand(id,"PaymentApprovalRequested",id,id,id,null,id,100L,"KRW",deadline,null);
        assertThrows(PaymentCommand.Conflict.class,()->c.match(UUID.randomUUID(),id,100L,"KRW",deadline,null));
        assertThrows(PaymentCommand.Conflict.class,()->c.match(id,id,100L,"KRW",deadline.plusSeconds(1),null));
        assertDoesNotThrow(()->new PaymentCommand(id,"PaymentApprovalStopRequested",id,id,id,null,id,null,null,null,"ROUND_CLOSED"));
        assertThrows(PaymentCommand.Conflict.class,()->new PaymentCommand(id,"PaymentApprovalStopRequested",id,id,id,null,id,null,null,null,"ARBITRARY"));
    }
}

package com.example.payment.application;

import java.time.Duration;

/** Claims commit before HTTP; a lost save is reconciled by a future owner using the same PG key. */
public class RunPayments {
    private final PaymentStore store;
    private final PgGateway pg;
    private final Duration lease;
    private volatile boolean stopping;
    public RunPayments(PaymentStore store, PgGateway pg, Duration lease) { this.store=store; this.pg=pg; this.lease=lease; }
    public void stop() { stopping=true; }
    public int poll(Duration budget) {
        long end=System.nanoTime()+budget.toNanos(); int count=0;
        for(var candidate:store.due()) {
            if(stopping || System.nanoTime()>=end) break;
            var claimed=store.claim(candidate,lease);
            if(claimed.isEmpty()) continue;
            var claim=claimed.get();
            var outcome=pg.execute(claim);
            boolean saved=store.save(claim,outcome);
            org.slf4j.LoggerFactory.getLogger(getClass()).atInfo().addKeyValue("paymentAttemptId",claim.paymentAttemptId())
                .addKeyValue("businessId",claim.businessId()).addKeyValue("claimId",claim.claimId()).addKeyValue("action",claim.action())
                .addKeyValue("result",outcome.result()).addKeyValue("errorCode",outcome.errorCode()).addKeyValue("saved",saved).log("payment_execution");
            count++;
        }
        return count;
    }
}

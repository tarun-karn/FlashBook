package com.flashbook.billing;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@Profile("demo")
@ConditionalOnProperty(name = "flashbook.billing.automatic", matchIfMissing = true)
class BillingSchedule {
    private final BillingWorker worker;

    BillingSchedule(BillingWorker worker) { this.worker = worker; }

    @Scheduled(fixedDelay = 1000)
    void process() { worker.tick(); }
}

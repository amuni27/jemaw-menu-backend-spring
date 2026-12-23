package com.agafari.com.billing;

import com.agafari.com.jobs.JobHandler;
import com.agafari.com.service.MonetizationClock;
import org.springframework.stereotype.Component;

/** AGF SUB-R4-14: the hourly and daily reconciliation jobs, one per time bucket, so a bucket runs once. */
public final class ReconciliationJobs {

    public static final String HOURLY_TYPE = "billing.reconcile-hourly";
    public static final String DAILY_TYPE = "billing.reconcile-daily";

    public record Payload(String bucket) {
    }

    private ReconciliationJobs() {
    }

    @Component
    public static class Hourly implements JobHandler<Payload> {

        private final ReconciliationService reconciliation;
        private final RefundSettlementService refunds;
        private final MonetizationClock clock;

        public Hourly(ReconciliationService reconciliation, RefundSettlementService refunds, MonetizationClock clock) {
            this.reconciliation = reconciliation;
            this.refunds = refunds;
            this.clock = clock;
        }

        @Override
        public String type() {
            return HOURLY_TYPE;
        }

        @Override
        public Class<Payload> payloadType() {
            return Payload.class;
        }

        @Override
        public void handle(Payload payload) {
            reconciliation.hourly(clock.now());
            refunds.sweep(clock.now()); // AGF SUB-R5-07 (S-F): settlement only, never a submission
        }
    }

    @Component
    public static class Daily implements JobHandler<Payload> {

        private final ReconciliationService reconciliation;
        private final MonetizationClock clock;
        private final DiscontinuedRenewalSweepHandler discontinued; // AGF SUB-R5-04-B: a missed or failed sweep converges daily

        public Daily(ReconciliationService reconciliation, MonetizationClock clock, DiscontinuedRenewalSweepHandler discontinued) {
            this.reconciliation = reconciliation;
            this.clock = clock;
            this.discontinued = discontinued;
        }

        @Override
        public String type() {
            return DAILY_TYPE;
        }

        @Override
        public Class<Payload> payloadType() {
            return Payload.class;
        }

        @Override
        public void handle(Payload payload) {
            reconciliation.daily(clock.now());
            discontinued.sweep();
        }
    }
}

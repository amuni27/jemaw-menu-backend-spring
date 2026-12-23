package com.agafari.com.billing;

import com.agafari.com.jobs.JobHandler;
import com.agafari.com.jobs.JobQueue;
import com.agafari.com.service.GrandfatheringService;
import com.agafari.com.service.MonetizationClock;
import com.agafari.com.subscription.DiscontinuedRenewalSweep;
import com.agafari.com.subscription.HeldFunding;
import com.agafari.com.subscription.ProviderCancellationSync;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.util.List;
import java.util.Map;

/**
 * AGF SUB-R5-04-B (AD-13; PO P1, P2): finds the provider subscriptions a configuration change affects and asks the R5-04-A
 * cancellation sync to run for each. It never calls a provider and never decides the outcome: the sync job reads the intent
 * (owner cancellation, downgrade to a free plan, or a discontinued model with transitions on), re-fetches, proves ownership
 * and changes nothing it can't prove.
 *
 * <p>A row is swept when it is a current ACTIVE provider subscription with a future period end, in a market where billing is
 * active, and either its model is discontinued now (transitions on) or the latest scheduled-end change Agafari made to it was
 * this rule's own (so a re-enabled model, or transitions turned off, clears exactly that and nothing else). PAST_DUE rows are
 * left alone (PO P4: deferred). Run after each configuration change and from the daily reconciliation, so a missed run converges.
 */
@Slf4j
@Component
public class DiscontinuedRenewalSweepHandler implements JobHandler<DiscontinuedRenewalSweepHandler.Payload>, DiscontinuedRenewalSweep {

    public static final String TYPE = "billing.discontinued-renewal-sweep";

    public record Payload(int configVersion) {
    }

    private final JdbcTemplate jdbc;
    private final JobQueue jobs;
    private final GrandfatheringService grandfathering;
    private final ProviderCancellationSync sync;
    private final HeldFunding billingGate;
    private final MonetizationClock clock;
    private final TransactionTemplate transaction;

    public DiscontinuedRenewalSweepHandler(JdbcTemplate jdbc, JobQueue jobs, GrandfatheringService grandfathering, ProviderCancellationSync sync, HeldFunding billingGate,
                                           MonetizationClock clock, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.jobs = jobs;
        this.grandfathering = grandfathering;
        this.sync = sync;
        this.billingGate = billingGate;
        this.clock = clock;
        this.transaction = new TransactionTemplate(transactions);
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public Class<Payload> payloadType() {
        return Payload.class;
    }

    @Override
    public void request(int configVersion) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("The sweep is requested inside the configuration change");
        // Nothing to sweep without a provider subscription (E4-M2 AC9: such a change still writes nothing outside the configuration);
        // a row that appears later is on an enabled model, and the daily sweep re-checks every row anyway
        if (!jdbc.queryForObject("select exists (select 1 from business_subscription where source = 'PROVIDER' and provider_subscription_ref is not null and status = 'ACTIVE')",
                Boolean.class)) return;
        jobs.enqueue(TYPE, "config:" + configVersion, new Payload(configVersion));
    }

    @Override
    public void handle(Payload payload) {
        int requested = sweep();
        log.info("event=billing.discontinued_renewal_sweep configVersion={} requested={}", payload.configVersion(), requested);
    }

    /** One transaction: a sync request for each affected row. Returns how many were requested. */
    public int sweep() {
        Integer n = transaction.execute(s -> {
            int requested = 0;
            for (Map<String, Object> r : jdbc.queryForList("select id, business_id, provider_subscription_ref from business_subscription where source = 'PROVIDER' "
                    + "and provider_subscription_ref is not null and status = 'ACTIVE' and period_end > ? order by id", Timestamp.from(clock.now()))) {
                String id = (String) r.get("id");
                if (!billingGate.billingActive((String) r.get("business_id"))) continue;
                if (grandfathering.renewalStopped(id) || stoppedByThisRule((String) r.get("provider_subscription_ref"))) {
                    sync.request(id);
                    requested++;
                }
            }
            return requested;
        });
        return n == null ? 0 : n;
    }

    /** PO P2: the latest scheduled-end change Agafari made to this subscription was set for a discontinued model. */
    private boolean stoppedByThisRule(String ref) {
        List<String> details = jdbc.queryForList("select detail from admin_audit_event where action = ? and target_type = 'PROVIDER_SUBSCRIPTION' and target_id = ? "
                + "order by occurred_at desc limit 1", String.class, ProviderCancellationSyncHandler.SET, ref);
        return !details.isEmpty() && details.get(0) != null && details.get(0).startsWith("cancelAtPeriodEnd=true")
                && details.get(0).endsWith("reason=" + ProviderCancellationSyncHandler.DISCONTINUED);
    }
}

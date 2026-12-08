package com.agafari.com.billing;

import com.agafari.com.billing.port.BillingStrategy;
import com.agafari.com.billing.port.PaymentProviderClient;
import com.agafari.com.billing.port.ProviderCancellation;
import com.agafari.com.billing.port.ProviderRejectedException;
import com.agafari.com.billing.port.ProviderTimeoutException;
import com.agafari.com.jobs.JobHandler;
import com.agafari.com.jobs.JobQueue;
import com.agafari.com.jobs.PermanentJobException;
import com.agafari.com.jobs.ProviderCallGuard;
import com.agafari.com.jobs.TransientJobException;
import com.agafari.com.security.AdminAuditService;
import com.agafari.com.service.GrandfatheringService;
import com.agafari.com.service.MonetizationClock;
import com.agafari.com.service.MonetizationLocks;
import com.agafari.com.subscription.HeldFunding;
import com.agafari.com.subscription.ProviderCancellationSync;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * AGF SUB-R5-04-A (PO B5): keeps a PROVIDER subscription's {@code cancel_at_period_end} in step with the owner's cancellation.
 * The local intent is authoritative and read when the job runs: an open {@code CANCEL} change means "end at the period end",
 * none means "keep renewing". So repeated, reordered or overlapping requests converge, and a request that finds the provider
 * already right makes no call.
 *
 * <p>Every run re-fetches the subscription outside any transaction and proves, before any change: test mode; that it is the
 * restaurant's own current row's subscription with the restaurant's stored customer; that the provider's paid-through end is
 * the row's; and that nothing outside Agafari scheduled an end (a dated cancellation, or a period-end cancellation Agafari
 * never set). A failed proof is an audited finding, never a call. Resume never runs once the period has ended. The change
 * itself prorates, invoices, charges and refunds nothing. After it, the intent is read again: if the owner changed their
 * mind meanwhile, another run is queued.
 *
 * <p>AGF SUB-R5-04-B (AD-13; PO P1–P3): three local reasons stop renewal, in this order of precedence: the owner's pending
 * cancellation, the owner's pending downgrade to a free plan (Stripe renewal prevention only; the downgrade itself still
 * applies locally), and a discontinued model while transitions are on. With none, Agafari clears only a scheduled end it set
 * itself; an owner's cancellation or downgrade keeps the intent, and an end set outside Agafari is never cleared.
 */
@Slf4j
@Component
public class ProviderCancellationSyncHandler implements JobHandler<ProviderCancellationSyncHandler.Payload>, ProviderCancellationSync {

    public static final String TYPE = "billing.provider-cancellation-sync";
    static final String SET = "PROVIDER_CANCELLATION_SET";
    static final String NOT_SYNCED = "PROVIDER_CANCELLATION_NOT_SYNCED";
    private static final String TARGET = "PROVIDER_SUBSCRIPTION";
    /** Why Agafari wants the subscription to stop renewing (audited with every change). */
    static final String OWNER_CANCEL = "OWNER_CANCEL", FREE_DOWNGRADE = "FREE_DOWNGRADE", DISCONTINUED = "DISCONTINUED";

    public record Payload(String subscriptionId, String requestId) {
    }

    private record Row(String id, String businessId, String provider, String ref, String status, boolean current, Instant periodEnd) {
    }

    private final JdbcTemplate jdbc;
    private final BillingStrategyRegistry registry;
    private final HeldFunding billingGate;
    private final JobQueue jobs;
    private final MonetizationLocks locks;
    private final AdminAuditService audit;
    private final MonetizationClock clock;
    private final TransactionTemplate transaction;
    private final GrandfatheringService grandfathering;

    public ProviderCancellationSyncHandler(JdbcTemplate jdbc, BillingStrategyRegistry registry, HeldFunding billingGate, JobQueue jobs, MonetizationLocks locks,
                                           AdminAuditService audit, MonetizationClock clock, PlatformTransactionManager transactions,
                                           GrandfatheringService grandfathering) {
        this.grandfathering = grandfathering;
        this.jdbc = jdbc;
        this.registry = registry;
        this.billingGate = billingGate;
        this.jobs = jobs;
        this.locks = locks;
        this.audit = audit;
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
    public String providerSql() {
        return "(select s.provider from business_subscription s where s.id = j.payload->>'subscriptionId')";
    }

    // ---- the request, inside the caller's transaction ----

    @Override
    public void request(String subscriptionId) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("A cancellation sync is requested inside a transaction");
        List<Map<String, Object>> rows = jdbc.queryForList("select source, provider, provider_subscription_ref from business_subscription where id = ?", subscriptionId);
        if (rows.isEmpty() || !"PROVIDER".equals(rows.get(0).get("source")) || rows.get(0).get("provider_subscription_ref") == null) return;
        String requestId = UUID.randomUUID().toString();
        jobs.enqueue(TYPE, "subscription:" + subscriptionId + ":" + requestId, new Payload(subscriptionId, requestId));
    }

    // ---- the run, outside any transaction ----

    @Override
    public void handle(Payload payload) {
        ProviderCallGuard.assertNoTransaction();
        Row row = load(payload.subscriptionId());
        if (row == null) throw new PermanentJobException("No PROVIDER subscription " + payload.subscriptionId(), null);
        String reason = stopReason(row.id());
        boolean cancel = reason != null;
        BillingStrategy strategy = billingGate.billingActive(row.businessId()) ? registry.forProvider(row.provider()).orElse(null) : null;
        if (strategy == null) throw new PermanentJobException("Billing isn't active for provider " + row.provider() + "; subscription " + row.id() + " is left as it is", null);
        PaymentProviderClient client = strategy.client();

        ProviderCancellation state;
        try {
            state = client.periodEndCancellation(row.ref()); // authoritative re-fetch, every attempt
        } catch (ProviderTimeoutException e) {
            throw new TransientJobException("The provider timed out re-fetching a subscription", e);
        } catch (ProviderRejectedException | UnsupportedOperationException e) {
            finding(row, "LOOKUP_REFUSED", e.getClass().getSimpleName());
            return;
        }
        String refused = refusal(row, state, cancel);
        if (refused != null) {
            finding(row, refused, "cancelAtPeriodEnd=" + state.cancelAtPeriodEnd() + " wanted=" + cancel + " status=" + state.status());
            return;
        }
        if (state.cancelAtPeriodEnd() == cancel) {
            log.info("event=billing.provider_cancellation_in_sync subscriptionId={} cancelAtPeriodEnd={}", row.id(), cancel);
            return;
        }

        ProviderCancellation after;
        try {
            after = client.setCancelAtPeriodEnd(row.ref(), cancel, "cancel-at-period-end:" + payload.requestId() + ":" + cancel);
        } catch (ProviderTimeoutException e) {
            throw new TransientJobException("The provider timed out changing a subscription's scheduled end", e); // the next run re-fetches first
        } catch (ProviderRejectedException e) {
            finding(row, "CHANGE_REFUSED", e.getClass().getSimpleName());
            return;
        }
        transaction.executeWithoutResult(s -> {
            locks.restaurant(row.businessId());
            audit.success(SET, null, AdminAuditService.SYSTEM, TARGET, row.ref(), "cancelAtPeriodEnd=" + after.cancelAtPeriodEnd() + " subscription=" + row.id()
                    + " reason=" + (reason == null ? "NONE" : reason));
            if ((stopReason(row.id()) != null) != after.cancelAtPeriodEnd()) request(row.id()); // the intent changed meanwhile
        });
        log.info("event=billing.provider_cancellation_set subscriptionId={} cancelAtPeriodEnd={}", row.id(), after.cancelAtPeriodEnd());
    }

    /** Null when the provider may be changed toward {@code cancel}; otherwise why not. */
    private String refusal(Row row, ProviderCancellation state, boolean cancel) {
        if (state.livemode()) return "LIVE_MODE_OBJECT";
        if (!row.ref().equals(state.subscriptionRef())) return "ANOTHER_SUBSCRIPTION";
        if (state.ended()) return "PROVIDER_SUBSCRIPTION_ENDED";
        if (!ownedByRestaurant(row, state)) return "OWNERSHIP_NOT_PROVEN";
        if (state.datedCancellation()) return "DATED_CANCELLATION_SET_ELSEWHERE";
        if (state.cancelAtPeriodEnd() == cancel) return null; // already right: nothing to change
        Instant now = clock.now();
        if (!row.current() || row.periodEnd() == null || !row.periodEnd().isAfter(now)) return cancel ? "ROW_NOT_CURRENT" : "RESUME_AFTER_PERIOD_END";
        if (state.currentPeriodEnd() == null || !state.currentPeriodEnd().isAfter(now)) return cancel ? "PROVIDER_PERIOD_ENDED" : "RESUME_AFTER_PERIOD_END";
        if (!state.currentPeriodEnd().truncatedTo(ChronoUnit.SECONDS).equals(row.periodEnd().truncatedTo(ChronoUnit.SECONDS))) return "PERIOD_END_MISMATCH";
        if (cancel && !"ACTIVE".equals(row.status())) return "ROW_NOT_ACTIVE";
        if (!cancel && !setByAgafari(row.ref())) return "CANCELLATION_NOT_SET_BY_AGAFARI";
        return null;
    }

    /** The restaurant's own current row holds this subscription, and its customer is the restaurant's stored one. */
    private boolean ownedByRestaurant(Row row, ProviderCancellation state) {
        Integer holders = jdbc.queryForObject("select count(*) from business_subscription where provider = ? and provider_subscription_ref = ? and business_id <> ?", Integer.class,
                row.provider(), row.ref(), row.businessId());
        List<String> customer = jdbc.queryForList("select provider_customer_ref from billing_account where business_id = ? and provider = ?", String.class,
                row.businessId(), row.provider());
        return holders == 0 && customer.size() == 1 && customer.get(0) != null && customer.get(0).equals(state.customerRef());
    }

    /** The latest scheduled-end change Agafari made to this subscription set it. */
    private boolean setByAgafari(String ref) {
        List<String> details = jdbc.queryForList("select detail from admin_audit_event where action = ? and target_type = ? and target_id = ? order by occurred_at desc limit 1",
                String.class, SET, TARGET, ref);
        return !details.isEmpty() && details.get(0) != null && details.get(0).startsWith("cancelAtPeriodEnd=true");
    }

    /** Null when the subscription should keep renewing; otherwise the first local reason it shouldn't. Read at run time. */
    private String stopReason(String subscriptionId) {
        if (jdbc.queryForObject("select exists (select 1 from scheduled_change where from_subscription_id = ? and kind = 'CANCEL' and status = 'PENDING')", Boolean.class,
                subscriptionId)) return OWNER_CANCEL;
        // PO P3: an existing downgrade to a free plan, only to prevent the provider's renewal; eligibility and the local change are unchanged
        if (jdbc.queryForObject("select exists (select 1 from scheduled_change c join subscription_plan p on p.code = c.target_plan_code where c.from_subscription_id = ? "
                + "and c.kind = 'DOWNGRADE' and c.status = 'PENDING' and c.target_price_id is null and not p.paid)", Boolean.class, subscriptionId)) return FREE_DOWNGRADE;
        if (grandfathering.renewalStopped(subscriptionId)) return DISCONTINUED; // PO P1: only with transitions on
        return null;
    }

    private Row load(String subscriptionId) {
        List<Row> rows = jdbc.query("select id, business_id, provider, provider_subscription_ref, status, status <> 'EXPIRED' as current, period_end from business_subscription "
                        + "where id = ? and source = 'PROVIDER' and provider_subscription_ref is not null",
                (rs, n) -> new Row(rs.getString("id"), rs.getString("business_id"), rs.getString("provider"), rs.getString("provider_subscription_ref"), rs.getString("status"),
                        rs.getBoolean("current"), rs.getTimestamp("period_end") == null ? null : rs.getTimestamp("period_end").toInstant()),
                subscriptionId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private void finding(Row row, String reason, String detail) {
        transaction.executeWithoutResult(s -> audit.success(NOT_SYNCED, null, AdminAuditService.SYSTEM, TARGET, row.ref(), reason + " subscription=" + row.id() + " " + detail));
        log.warn("event=billing.provider_cancellation_not_synced subscriptionId={} reason={}", row.id(), reason);
    }
}

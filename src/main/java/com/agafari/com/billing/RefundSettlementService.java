package com.agafari.com.billing;

import com.agafari.com.billing.port.BillingStrategy;
import com.agafari.com.billing.port.ProviderRefundStatus;
import com.agafari.com.billing.port.ProviderRejectedException;
import com.agafari.com.billing.port.ProviderTimeoutException;
import com.agafari.com.billing.port.RefundTrigger;
import com.agafari.com.billing.port.VerifiedRefund;
import com.agafari.com.jobs.ProviderCallGuard;
import com.agafari.com.jobs.ProviderCallInTransactionException;
import com.agafari.com.security.AdminAuditService;
import com.agafari.com.service.MonetizationClock;
import com.agafari.com.service.MonetizationLocks;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * AGF SUB-R5-07 (PO S-A to S-H, 2026-12-03): settles Agafari's own refunds on verified provider evidence only.
 *
 * <p>A refund event or the hourly sweep names a refund; the provider is re-fetched outside any transaction
 * ({@code verifyRefund}, which proves the refund refunds the expected payment in the configured account and mode), and the
 * verified refund is matched to exactly one refund request: first by its recorded reference, else (only while the request
 * has none) by the request the event names, which the re-fetch must confirm. Refund identity, original payment, request,
 * amount and currency must all agree. Then, in one transaction under the restaurant lock:
 * <ul>
 *   <li><b>SUCCEEDED</b>: the request becomes {@code SUCCEEDED}, one {@code REFUND} ledger row is written, linked to its
 *   charge (V23.8 refuses one beyond the charge), and an {@code AUTO_HANDLING} exception is resolved
 *   {@code REFUNDED_AUTOMATICALLY}. An exception already with an operator is never changed (S-G); if it was resolved
 *   {@code FUNDS_HANDLED_EXTERNALLY}, a possible double refund is raised as {@code REFUND_DISCREPANCY}.</li>
 *   <li><b>FAILED</b>: the request becomes {@code FAILED} and its {@code AUTO_HANDLING} exception is handed back
 *   ({@code REFUND_REJECTED}); no ledger row.</li>
 *   <li><b>PENDING</b> is unresolved, never failed; a refund that can't be verified is never failed either.</li>
 * </ul>
 * Evidence that contradicts local state is a {@code REFUND_DISCREPANCY} (S-H): customer funds, the SUB-R4-11 SLA, no
 * automatic financial action. Nothing here ever submits a refund.
 */
@Slf4j
@Service
public class RefundSettlementService {

    /** S-H: verified refund evidence contradicts Agafari's records (or a possible double refund, S-G). */
    public static final String REFUND_DISCREPANCY = "REFUND_DISCREPANCY";
    static final String SETTLED_ACTION = "BILLING_REFUND_SETTLED";
    static final String SUBMITTED_ACTION = "BILLING_REFUND_SUBMITTED";
    private static final String TARGET = "REFUND_REQUEST";
    private static final int SWEEP_BATCH = 100;

    public enum Settlement {
        /** Settled now. */
        SUCCEEDED, FAILED,
        /** Already settled with the same facts: nothing changed. */
        ALREADY_SETTLED,
        /** The provider reports the refund pending, or the submitter hasn't recorded its answer yet: retry later. */
        PENDING, WAITING,
        /** The evidence matches no request Agafari can settle: nothing changed. */
        QUARANTINED,
        /** The evidence contradicts Agafari's records: nothing changed, a {@code REFUND_DISCREPANCY} is open. */
        DISCREPANCY
    }

    public record Outcome(Settlement settlement, String reason) {
    }

    public record SweepResult(int checked, int settled, int unresolved) {
    }

    private record Request(String id, String status, String providerRefundRef, long amountMinor, String paymentId, String businessId, String provider,
                           String providerPaymentRef, String currency, String checkoutId, Instant chargedAt) {
    }

    private final JdbcTemplate jdbc;
    private final BillingStrategyRegistry registry;
    private final PaymentOutcomeService outcomes;
    private final ExceptionService exceptions;
    private final MonetizationLocks locks;
    private final MonetizationClock clock;
    private final AdminAuditService audit;
    private final TransactionTemplate transaction;

    public RefundSettlementService(JdbcTemplate jdbc, BillingStrategyRegistry registry, @Lazy PaymentOutcomeService outcomes, ExceptionService exceptions,
                                   MonetizationLocks locks, MonetizationClock clock, AdminAuditService audit, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.registry = registry;
        this.outcomes = outcomes;
        this.exceptions = exceptions;
        this.locks = locks;
        this.clock = clock;
        this.audit = audit;
        this.transaction = new TransactionTemplate(transactions);
    }

    /**
     * A refund event's trigger, re-fetched and settled. {@code verification} is the approved label (S-E);
     * {@code providerEventId} links a discrepancy to its event.
     *
     * @throws ProviderTimeoutException when the provider didn't answer: nothing is decided
     */
    public Outcome settle(BillingStrategy strategy, RefundTrigger trigger, String verification, String providerEventId) {
        ProviderCallGuard.assertNoTransaction();
        Request r = byReference(strategy.provider(), trigger.providerRefundRef());
        if (r == null && trigger.refundRequestIdHint() != null) {
            r = byId(strategy.provider(), trigger.refundRequestIdHint());
            if (r != null && r.providerRefundRef() == null) {
                // matched by the request the event names: only while no reference is recorded, and the re-fetch must confirm it
                if ("REQUESTED".equals(r.status())) return quarantined("the refund names a request that was never submitted");
                if ("SUBMITTING".equals(r.status())) return new Outcome(Settlement.WAITING, "the request's submission is still in flight");
            } else if (r != null && !"FAILED_DEFINITE".equals(r.status())) {
                return verifiedAgainstAnotherReference(strategy, trigger, r, verification, providerEventId);
            }
        }
        if (r == null) return quarantined("no Agafari refund request records the refund " + trigger.providerRefundRef());

        VerifiedRefund v;
        try {
            v = strategy.client().verifyRefund(trigger.providerRefundRef(), r.providerPaymentRef());
        } catch (ProviderRejectedException | UnsupportedOperationException e) {
            return quarantined("VERIFICATION_FAILED: the refund couldn't be verified as a refund of the request's payment (" + e.getClass().getSimpleName() + ")");
        }
        String mismatch = mismatch(trigger.providerRefundRef(), r, v);
        if (mismatch != null) return discrepancy(r, providerEventId, "the verified refund contradicts the request: " + mismatch, v);
        if (v.status() == ProviderRefundStatus.PENDING) {
            if ("UNKNOWN".equals(r.status())) recordSubmitted(r, v.providerRefundRef());
            return new Outcome(Settlement.PENDING, "the provider reports the refund pending");
        }
        return apply(r, v, verification, providerEventId);
    }

    /**
     * S-F: the hourly sweep, in the reconciliation cadence. Re-fetches a bounded batch of {@code SUBMITTED} refunds of the
     * markets whose billing is active and settles them through the same path ({@code RECONCILIATION_API_FETCH}). It never
     * submits a refund; a timeout, a pending or an unverifiable refund is left as it is.
     */
    public SweepResult sweep(Instant now) {
        ProviderCallGuard.assertNoTransaction();
        int checked = 0, settled = 0, unresolved = 0;
        List<Map<String, Object>> due = jdbc.queryForList("select r.provider_refund_ref, p.provider from refund_request r join payment p on p.id = r.payment_id "
                + "where r.status = 'SUBMITTED' and r.submitted_at < ? order by r.submitted_at, r.id limit ?", Timestamp.from(now), SWEEP_BATCH);
        for (Map<String, Object> row : due) {
            BillingStrategy strategy = registry.forProvider((String) row.get("provider")).filter(s -> outcomes.billingActive(s.market())).orElse(null);
            if (strategy == null) continue;
            checked++;
            try {
                Outcome o = settle(strategy, new RefundTrigger((String) row.get("provider_refund_ref"), null), PaymentOutcomeService.RECONCILIATION_VERIFICATION, null);
                if (o.settlement() == Settlement.SUCCEEDED || o.settlement() == Settlement.FAILED) settled++;
                else unresolved++;
            } catch (ProviderCallInTransactionException e) {
                throw e;
            } catch (RuntimeException e) {
                unresolved++;
                log.warn("event=billing.refund_sweep_unresolved provider={} cause={}", strategy.provider(), e.getClass().getSimpleName());
            }
        }
        if (checked > 0) log.info("event=billing.refund_sweep checked={} settled={} unresolved={}", checked, settled, unresolved);
        return new SweepResult(checked, settled, unresolved);
    }

    // ---- matching ----

    /** The verified facts that must agree (safeguard 2); null when they all do. */
    private static String mismatch(String refundRef, Request r, VerifiedRefund v) {
        if (!refundRef.equals(v.providerRefundRef())) return "the re-fetch named another refund";
        if (!r.providerPaymentRef().equals(v.providerPaymentRef())) return "it refunds another payment";
        if (!r.id().equals(v.refundRequestId())) return "it carries another refund request (" + (v.refundRequestId() == null ? "none" : "another") + ")";
        if (v.amount().minor() != r.amountMinor() || !v.amount().currency().name().equals(r.currency())) return "its amount or currency differs";
        return null;
    }

    /**
     * The event names a request that already records another refund (or has settled): a second refund carrying the same
     * request is a discrepancy if the re-fetch confirms it; otherwise nothing is known and it is quarantined.
     */
    private Outcome verifiedAgainstAnotherReference(BillingStrategy strategy, RefundTrigger trigger, Request r, String verification, String providerEventId) {
        VerifiedRefund v;
        try {
            v = strategy.client().verifyRefund(trigger.providerRefundRef(), r.providerPaymentRef());
        } catch (ProviderRejectedException | UnsupportedOperationException e) {
            return quarantined("VERIFICATION_FAILED: the refund couldn't be verified as a refund of the request's payment (" + e.getClass().getSimpleName() + ")");
        }
        if (!r.id().equals(v.refundRequestId()) || !trigger.providerRefundRef().equals(v.providerRefundRef())) {
            return quarantined("the verified refund belongs to no request Agafari can settle");
        }
        if (v.status() == ProviderRefundStatus.FAILED) return new Outcome(Settlement.ALREADY_SETTLED, "a failed second refund of the request: no money moved");
        return discrepancy(r, providerEventId, "a second provider refund carries a request that already records the refund " + r.providerRefundRef(), v);
    }

    // ---- settlement ----

    private Outcome apply(Request loaded, VerifiedRefund v, String verification, String providerEventId) {
        Outcome outcome;
        try {
            outcome = transaction.execute(s -> applyLocked(loaded, v, verification, providerEventId));
        } catch (DataIntegrityViolationException e) {
            // V23.8: beyond the charge, an unlinkable row or a settlement without its row: never written, raised for review
            String cause = e.getMostSpecificCause().getMessage();
            return discrepancy(loaded, providerEventId, "the database refused the settlement: " + (cause == null ? "constraint" : cause.lines().findFirst().orElse("")), v);
        }
        if (outcome.settlement() == Settlement.DISCREPANCY) return discrepancy(loaded, providerEventId, outcome.reason(), v);
        return outcome;
    }

    private Outcome applyLocked(Request loaded, VerifiedRefund v, String verification, String providerEventId) {
        locks.restaurant(loaded.businessId());
        Request r = lockedRequest(loaded.id());
        boolean succeeded = v.status() == ProviderRefundStatus.SUCCEEDED;
        String ref = v.providerRefundRef();
        switch (r.status()) {
            case "REQUESTED" -> {
                return quarantined("the request was never submitted");
            }
            case "SUBMITTING" -> {
                return new Outcome(Settlement.WAITING, "the request's submission is still in flight");
            }
            case "FAILED_DEFINITE" -> {
                return succeeded ? new Outcome(Settlement.DISCREPANCY, "the provider reports a refund for a request recorded as definitely rejected")
                        : new Outcome(Settlement.ALREADY_SETTLED, "a failed refund of a rejected request: no money moved");
            }
            case "SUCCEEDED", "FAILED" -> {
                if (!ref.equals(r.providerRefundRef())) return new Outcome(Settlement.DISCREPANCY, "the request already settled another refund");
                if (succeeded == "SUCCEEDED".equals(r.status())) return new Outcome(Settlement.ALREADY_SETTLED, "already settled " + r.status());
                return new Outcome(Settlement.DISCREPANCY, "the provider now reports " + v.status() + " for a refund settled " + r.status());
            }
            case "UNKNOWN" -> {
                if (r.providerRefundRef() != null) return new Outcome(Settlement.DISCREPANCY, "an unknown request records another refund");
                // the verified refund is this request's: recorded SUBMITTED first, as the guard requires, then settled
                jdbc.update("update refund_request set status = 'SUBMITTED', provider_refund_ref = ? where id = ? and status = 'UNKNOWN'", ref, r.id());
                audit.success(SUBMITTED_ACTION, null, AdminAuditService.SYSTEM, TARGET, r.id(), "found by settlement ref=" + ref);
            }
            case "SUBMITTED" -> {
                if (!ref.equals(r.providerRefundRef())) return new Outcome(Settlement.DISCREPANCY, "the request records another refund");
            }
            default -> throw new IllegalStateException("Unknown refund status " + r.status());
        }
        Instant now = clock.now().truncatedTo(ChronoUnit.MICROS);
        if (!succeeded) {
            jdbc.update("update refund_request set status = 'FAILED' where id = ? and status = 'SUBMITTED'", r.id());
            audit.success(SETTLED_ACTION, null, AdminAuditService.SYSTEM, TARGET, r.id(), "FAILED ref=" + ref + " verification=" + verification);
            exceptions.handBack(r.id(), RefundService.REFUND_REJECTED, "FAILED");
            log.warn("event=billing.refund_settled refundId={} status=FAILED", r.id());
            return new Outcome(Settlement.FAILED, "the provider reports the refund failed");
        }
        jdbc.update("update refund_request set status = 'SUCCEEDED' where id = ? and status = 'SUBMITTED'", r.id());
        String paymentRowId = UUID.randomUUID().toString();
        jdbc.update("insert into payment (id, business_id, invoice_id, checkout_session_id, provider, provider_payment_ref, amount_minor, currency, kind, status, occurred_at, "
                        + "verified_at, verification, refund_of_payment_id) select ?, business_id, invoice_id, checkout_session_id, provider, ?, ?, ?, 'REFUND', 'SUCCEEDED', ?, ?, ?, id "
                        + "from payment where id = ?",
                paymentRowId, ref, v.amount().minor(), v.amount().currency().name(), Timestamp.from(v.refundedAt().truncatedTo(ChronoUnit.MICROS)), Timestamp.from(now),
                verification, r.paymentId());
        audit.success(SETTLED_ACTION, null, AdminAuditService.SYSTEM, TARGET, r.id(), "SUCCEEDED ref=" + ref + " payment=" + paymentRowId + " verification=" + verification);
        for (String exceptionId : jdbc.queryForList("select id from billing_exception where refund_request_id = ? and status = 'AUTO_HANDLING' for update", String.class, r.id())) {
            jdbc.update("update billing_exception set status = 'RESOLVED', resolution = 'REFUNDED_AUTOMATICALLY', resolution_note = ?, resolved_by = ?, resolved_at = ?, "
                            + "row_version = row_version + 1 where id = ? and status = 'AUTO_HANDLING'",
                    "Refunded automatically: verified provider refund " + ref, AdminAuditService.SYSTEM, Timestamp.from(now), exceptionId);
            audit.success(ExceptionService.RESOLVED, null, AdminAuditService.SYSTEM, "BILLING_EXCEPTION", exceptionId, "REFUNDED_AUTOMATICALLY refund=" + r.id() + " ref=" + ref);
        }
        // S-G: an operator who already returned the money externally, and now Agafari's refund succeeded too
        boolean handledExternally = jdbc.queryForObject("select exists (select 1 from billing_exception where (refund_request_id = ? or payment_id = ?) and status = 'RESOLVED' "
                + "and resolution = 'FUNDS_HANDLED_EXTERNALLY')", Boolean.class, r.id(), r.paymentId());
        if (handledExternally) {
            openDiscrepancy(r, providerEventId, "Agafari's refund succeeded after an operator resolved the payment as funds handled externally: a possible double refund", v, now);
        }
        log.warn("event=billing.refund_settled refundId={} status=SUCCEEDED", r.id());
        return new Outcome(Settlement.SUCCEEDED, "the provider reports the refund succeeded");
    }

    private void recordSubmitted(Request r, String ref) {
        transaction.executeWithoutResult(s -> {
            locks.restaurant(r.businessId());
            if (jdbc.update("update refund_request set status = 'SUBMITTED', provider_refund_ref = ? where id = ? and status = 'UNKNOWN' and provider_refund_ref is null", ref, r.id()) == 1) {
                audit.success(SUBMITTED_ACTION, null, AdminAuditService.SYSTEM, TARGET, r.id(), "found by settlement ref=" + ref);
            }
        });
    }

    // ---- discrepancies (S-H) ----

    private Outcome discrepancy(Request r, String providerEventId, String reason, VerifiedRefund v) {
        transaction.executeWithoutResult(s -> {
            locks.restaurant(r.businessId());
            openDiscrepancy(r, providerEventId, reason, v, clock.now().truncatedTo(ChronoUnit.MICROS));
        });
        return new Outcome(Settlement.DISCREPANCY, REFUND_DISCREPANCY + ": " + reason);
    }

    /** One per charge (the exceptions' identity); never a financial action. In the caller's transaction, under the lock. */
    private void openDiscrepancy(Request r, String providerEventId, String reason, VerifiedRefund v, Instant now) {
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("reason", reason);
        facts.put("refundRequestId", r.id());
        facts.put("refundStatus", r.status());
        facts.put("recordedRefundRef", r.providerRefundRef());
        facts.put("verifiedRefundRef", v.providerRefundRef());
        facts.put("verifiedStatus", v.status().name());
        facts.put("verifiedAmountMinor", v.amount().minor());
        facts.put("verifiedCurrency", v.amount().currency().name());
        facts.put("verifiedRefundRequestId", Objects.toString(v.refundRequestId(), null));
        boolean opened = exceptions.create(r.businessId(), REFUND_DISCREPANCY, r.paymentId(), r.checkoutId(), providerEventId, r.id(), r.amountMinor(), r.currency(),
                r.chargedAt(), true, "OPEN", facts, now);
        log.warn("event=billing.refund_discrepancy refundId={} opened={} reason={}", r.id(), opened, reason);
    }

    private static Outcome quarantined(String reason) {
        return new Outcome(Settlement.QUARANTINED, reason);
    }

    // ---- reads ----

    private static final String SELECT = "select r.id, r.status, r.provider_refund_ref, r.amount_minor, r.payment_id, p.business_id, p.provider, p.provider_payment_ref, "
            + "p.currency, p.checkout_session_id, p.occurred_at from refund_request r join payment p on p.id = r.payment_id ";

    private Request byReference(String provider, String ref) {
        return one(SELECT + "where r.provider_refund_ref = ? and p.provider = ?", ref, provider);
    }

    private Request byId(String provider, String id) {
        return one(SELECT + "where r.id = ? and p.provider = ?", id, provider);
    }

    private Request lockedRequest(String id) {
        return one(SELECT + "where r.id = ? for update of r", id);
    }

    private Request one(String sql, Object... args) {
        List<Request> rows = jdbc.query(sql, (rs, n) -> new Request(rs.getString("id"), rs.getString("status"), rs.getString("provider_refund_ref"), rs.getLong("amount_minor"),
                rs.getString("payment_id"), rs.getString("business_id"), rs.getString("provider"), rs.getString("provider_payment_ref"), rs.getString("currency"),
                rs.getString("checkout_session_id"), rs.getTimestamp("occurred_at").toInstant()), args);
        return rows.isEmpty() ? null : rows.get(0);
    }
}

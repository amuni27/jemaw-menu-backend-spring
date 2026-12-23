package com.agafari.com.billing;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * AGF D-4 (register §107, §109): what resolving an exception must account for, derived only from <b>stable</b> sources:
 * its code, {@code facts.jobType}, its refund link and the refund's status, and the structured hand-back actions
 * ({@link CancellationHandBack}). Two independent obligations:
 * <ul>
 *   <li><b>Refund</b> (D4-A): DUE for an unattributable payment, a DEAD refund job, {@code REFUND_REQUIRED_MANUAL} and a
 *   handed-back refund; HOLD for the P-R4 renewal holds, which a review may confirm valid.</li>
 *   <li><b>Cancellation</b> (K-A): REVIEW (H1, and a DEAD cancel job), FORBIDDEN (H2), NOT_FOUND (H3), or UNCLASSIFIED for a
 *   historical hand-back written before structured actions existed: kept for manual review, its text never parsed.</li>
 * </ul>
 * Nothing here calls Stripe: the checks it enables prove a format and a match with what Agafari recorded, not that a refund
 * or cancellation happened.
 */
@Component
public class ResolutionObligations {

    public enum Refund { NONE, DUE, HOLD }

    public enum Cancellation { NONE, REVIEW, FORBIDDEN, NOT_FOUND, UNCLASSIFIED }

    /** D4-B: why no refund is owed. Each is grounded in an approved outcome and needs its own evidence. */
    public enum RefundReason { ATTRIBUTED_BY_REPLAY, CHARGE_CONFIRMED_VALID, REFUNDED_BY_AGAFARI }

    /** D4-B: why no cancellation was made. */
    public enum CancellationReason { SUBSCRIPTION_ALREADY_ENDED, SUBSCRIPTION_NOT_FOUND, CANCELLATION_NOT_PERMITTED }

    /** P-R4 (register §64, N1 §69): verified renewal charges held for manual review. */
    static final Set<String> P_R4_HOLDS = Set.of(RenewalOutcome.CUSTOMER_MISMATCH, RenewalOutcome.EVIDENCE_NOT_QUALIFYING, RenewalOutcome.AMOUNT_MISMATCH,
            RenewalOutcome.PERIOD_MISMATCH, RenewalOutcome.ROW_ENDED);
    static final String REFUND_HANDED_BACK = "BILLING_EXCEPTION_REFUND_HANDED_BACK";
    static final Set<String> HISTORICAL_HAND_BACKS = Set.of(ExceptionService.HANDED_BACK, ExceptionService.PROVIDER_SUBSCRIPTION_HANDED_BACK);
    public static final String VERIFICATION_NOTE = "These checks confirm the reference's format and, when Agafari knows it, the expected subscription. They do not prove "
            + "that a refund or cancellation happened: verify it in Stripe as the runbook requires.";
    private static final Pattern STRUCTURED = Pattern.compile("^reason=([A-Z0-9_]+) subscription=(sub_[A-Za-z0-9_]+|none)$");

    public record Obligations(String code, String paymentProvider, Refund refund, String refundSource, boolean refundInProgress, boolean refundedByAgafari, Cancellation cancellation,
                              String cancellationReasonCode, String expectedSubscription, boolean historicalHandBack, String expectedInvoice, String paymentRef) {

        /** K-E (register §111): a Stripe payment's refund is evidenced by its Stripe refund id; any other by a method and reference. */
        public boolean stripe() {
            return "STRIPE".equals(paymentProvider);
        }

        public String refundEvidence() {
            return stripe() ? "STRIPE_REFUND_ID" : "EXTERNAL_METHOD_AND_REFERENCE";
        }

        public boolean any() {
            return refund != Refund.NONE || cancellation != Cancellation.NONE;
        }

        public List<String> allowedRefundReasons() {
            List<String> r = new ArrayList<>();
            if (refund == Refund.NONE) return r;
            if (UnattributedPayments.UNATTRIBUTED.equals(code)) r.add(RefundReason.ATTRIBUTED_BY_REPLAY.name());
            if (refund == Refund.HOLD) r.add(RefundReason.CHARGE_CONFIRMED_VALID.name());
            if (refundedByAgafari) r.add(RefundReason.REFUNDED_BY_AGAFARI.name());
            return r;
        }

        public List<String> allowedCancellationReasons() {
            return switch (cancellation) {
                case NONE -> List.of();
                case REVIEW -> List.of(CancellationReason.SUBSCRIPTION_ALREADY_ENDED.name(), CancellationReason.CANCELLATION_NOT_PERMITTED.name());
                case FORBIDDEN -> List.of(CancellationReason.CANCELLATION_NOT_PERMITTED.name());
                case NOT_FOUND -> List.of(CancellationReason.SUBSCRIPTION_NOT_FOUND.name());
                case UNCLASSIFIED -> List.of(CancellationReason.SUBSCRIPTION_ALREADY_ENDED.name(), CancellationReason.SUBSCRIPTION_NOT_FOUND.name(),
                        CancellationReason.CANCELLATION_NOT_PERMITTED.name());
            };
        }

        /** Cancellation evidence (a cancelled subscription and its time) is accepted only where cancelling may be right. */
        public boolean cancellationEvidenceAllowed() {
            return cancellation == Cancellation.REVIEW || cancellation == Cancellation.UNCLASSIFIED;
        }

        public String summary() {
            List<String> parts = new ArrayList<>();
            if (refund != Refund.NONE) parts.add("refund:" + refund);
            if (cancellation != Cancellation.NONE) parts.add("cancellation:" + cancellation + (cancellationReasonCode == null ? "" : "(" + cancellationReasonCode + ")"));
            return parts.isEmpty() ? "none" : String.join(",", parts);
        }
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public ResolutionObligations(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public Obligations of(String exceptionId) {
        Map<String, Object> e = jdbc.queryForMap("""
                select x.id, x.code, x.business_id, x.payment_id, x.refund_request_id, x.provider_payment_ref, x.facts::text as facts,
                       coalesce(x.payment_provider, (select p.provider from payment p where p.id = x.payment_id),
                                (select p.provider from refund_request r join payment p on p.id = r.payment_id where r.id = x.refund_request_id),
                                (select v.provider from provider_event v where v.id = x.provider_event_id)) as payment_provider
                from billing_exception x where x.id = ?""", exceptionId);
        String code = (String) e.get("code"), paymentId = (String) e.get("payment_id"), refundId = (String) e.get("refund_request_id");
        JsonNode facts = mapper.readTree(String.valueOf(e.get("facts")));
        String jobType = facts.path("jobType").asString("");

        Refund refund = Refund.NONE;
        String source = null;
        if (UnattributedPayments.UNATTRIBUTED.equals(code)) { refund = Refund.DUE; source = "UNATTRIBUTED_PAYMENT"; }
        else if (DeadJobEscalation.CODE.equals(code) && jobType.startsWith(DeadJobEscalation.REFUND_PREFIX)) { refund = Refund.DUE; source = "REFUND_JOB"; }
        else if (PaymentOutcome.REFUND_REQUIRED_MANUAL.equals(code)) { refund = Refund.DUE; source = "REFUND_REQUIRED_MANUAL"; }
        else if (P_R4_HOLDS.contains(code)) { refund = Refund.HOLD; source = "P_R4_HOLD"; }
        else if (refundId != null) { refund = Refund.DUE; source = "REFUND_HANDED_BACK"; }

        // AGF SUB-R5-05 C-R505-1 (PO option a): a refund is in progress only while Agafari is still acting on it, that is, while
        // an exception that owns it is AUTO_HANDLING. Once handed to an operator the automatic flow never acts again (R4-13 B4),
        // so the operator verifies the outcome and resolves with the usual evidence; the refund record is kept as it is.
        boolean inProgress = (refundId != null || paymentId != null) && jdbc.queryForObject("""
                select exists (select 1 from refund_request r where (r.id = ? or r.payment_id = ?) and r.status in ('REQUESTED', 'SUBMITTING', 'SUBMITTED', 'UNKNOWN')
                               and exists (select 1 from billing_exception b where b.refund_request_id = r.id and b.status = 'AUTO_HANDLING'))""",
                Boolean.class, refundId, paymentId);
        boolean refunded = refundId != null && "SUCCEEDED".equals(refundStatus(refundId))
                || paymentId != null && jdbc.queryForObject("select exists (select 1 from refund_request where payment_id = ? and status = 'SUCCEEDED')", Boolean.class, paymentId);

        Cancellation cancellation = Cancellation.NONE;
        String reasonCode = null, expected = null;
        boolean historical = false;
        if (DeadJobEscalation.CODE.equals(code) && ProviderSubscriptionCancelHandler.TYPE.equals(jobType)) {
            cancellation = Cancellation.REVIEW;
            reasonCode = "DEAD_CANCEL_JOB";
        }
        if (paymentId != null) {
            for (Map<String, Object> a : jdbc.queryForList("select action, detail from admin_audit_event where target_type = ? and target_id = ? and action in (?, ?, ?) order by occurred_at, id",
                    CancellationHandBack.TARGET_PAYMENT, paymentId, CancellationHandBack.REVIEW_ACTION, CancellationHandBack.FORBIDDEN_ACTION, CancellationHandBack.NOT_FOUND_ACTION)) {
                Cancellation c = switch ((String) a.get("action")) {
                    case CancellationHandBack.FORBIDDEN_ACTION -> Cancellation.FORBIDDEN;
                    case CancellationHandBack.NOT_FOUND_ACTION -> Cancellation.NOT_FOUND;
                    default -> Cancellation.REVIEW;
                };
                // the most restrictive wins: a forbidden cancellation stays forbidden whatever else was recorded
                if (rank(c) > rank(cancellation)) {
                    cancellation = c;
                    Matcher m = STRUCTURED.matcher(String.valueOf(a.get("detail")));
                    reasonCode = m.matches() ? m.group(1) : null;
                    if (m.matches() && !"none".equals(m.group(2))) expected = m.group(2);
                } else if (c == cancellation && expected == null) {
                    Matcher m = STRUCTURED.matcher(String.valueOf(a.get("detail")));
                    if (m.matches() && !"none".equals(m.group(2))) expected = m.group(2);
                }
            }
        }
        if (cancellation == Cancellation.NONE) {
            boolean handedBack = jdbc.queryForObject("select exists (select 1 from admin_audit_event where target_type = 'BILLING_EXCEPTION' and target_id = ? and action in (?, ?))",
                    Boolean.class, exceptionId, ExceptionService.HANDED_BACK, ExceptionService.PROVIDER_SUBSCRIPTION_HANDED_BACK);
            boolean structuredRefund = jdbc.queryForObject("select exists (select 1 from admin_audit_event where target_type = 'BILLING_EXCEPTION' and target_id = ? and action = ?)",
                    Boolean.class, exceptionId, REFUND_HANDED_BACK);
            if (handedBack && !structuredRefund) {
                cancellation = Cancellation.UNCLASSIFIED; // a historical hand-back: kept for manual review, its text never parsed
                historical = true;
            }
        }
        if (cancellation != Cancellation.NONE && expected == null) {
            String fromFacts = facts.path("providerSubscriptionRef").asString(facts.path("subscriptionRef").asString(""));
            if (fromFacts.startsWith("sub_") && !historical) expected = fromFacts;
        }
        String invoice = facts.path("providerInvoiceRef").asString("");
        return new Obligations(code, (String) e.get("payment_provider"), refund, source, inProgress, refunded, cancellation, reasonCode, expected, historical, invoice.isBlank() ? null : invoice,
                (String) e.get("provider_payment_ref"));
    }

    /** ATTRIBUTED_BY_REPLAY's system evidence: the replay recorded a verified charge for exactly this payment. */
    boolean chargeRecorded(String providerPaymentRef) {
        return providerPaymentRef != null && jdbc.queryForObject("select exists (select 1 from payment where provider_payment_ref = ? and kind = 'CHARGE' and status = 'SUCCEEDED' "
                + "and verified_at is not null)", Boolean.class, providerPaymentRef);
    }

    private String refundStatus(String refundId) {
        return jdbc.queryForList("select status from refund_request where id = ?", String.class, refundId).stream().findFirst().orElse(null);
    }

    private static int rank(Cancellation c) {
        return switch (c) {
            case NONE -> 0;
            case REVIEW -> 1;
            case NOT_FOUND -> 2;
            case UNCLASSIFIED -> 3;
            case FORBIDDEN -> 4;
        };
    }
}

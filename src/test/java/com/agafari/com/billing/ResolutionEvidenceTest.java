package com.agafari.com.billing;

import com.agafari.com.billing.port.CheckoutKind;
import com.agafari.com.billing.port.ProviderPaymentStatus;
import com.agafari.com.billing.port.VerifiedPayment;
import com.agafari.com.jobs.DeadJobListener;
import com.agafari.com.security.AdminAuditService;
import com.agafari.com.support.TestDataFactory.Tenant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * AGF D-4 (register §107, §109; `AGAFARI_D4_SCOPE_CONFLICT_AND_PROPOSAL.md`) on PostgreSQL: a resolution must satisfy
 * <b>each</b> open obligation of the exception with appropriate, structured evidence. Refund obligations: the five D4-A
 * categories. Cancellation obligations: H1 review (investigate; never an authorisation), H2 forbidden (U2/U3: never
 * cancellation evidence), H3 not found, and historical hand-backs kept for manual review. No resolution while a refund is in
 * progress; {@code NO_ACTION_REQUIRED} only with an allowed, evidenced reason and never for a refund that is due. Checks
 * are on format and the expected subscription only; they don't prove anything happened in Stripe.
 */
class ResolutionEvidenceTest extends PaymentOutcomeTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final String RE = "re_3SyntheticRefund" + "0001";
    private static final String SUB = "sub_SyntheticSubscr0001";
    /** K-E (register §111): a non-Stripe payment's refund evidence: a structured method and reference. */
    private static final Map<String, String> BANK = Map.of("externalRefundMethod", "BANK_TRANSFER", "externalRefundReference", "BANK-REF-2026-0001");

    @Autowired private com.agafari.com.billing.ResolutionObligations obligations;
    @Autowired private ExceptionService exceptions;
    @Autowired private RefundService refunds;
    @Autowired private DeadJobEscalation deadJobs;
    @Autowired private AdminAuditService audit;
    @Autowired private ObjectMapper mapper;

    // ---- refund obligations (D4-A) ----

    @Test
    void aStripeUnattributedPaymentNeedsTheStructuredStripeRefundIdToBeHandledExternally() throws Exception {
        String id = stripeUnattributed();
        assertThat(resolve(id, "FUNDS_HANDLED_EXTERNALLY", BANK).getStatus()).as("K-E: a Stripe payment needs the Stripe refund id").isEqualTo(400);
        assertThat(resolve(id, "FUNDS_HANDLED_EXTERNALLY", Map.of()).getStatus()).as("a note alone is not evidence").isEqualTo(400);
        MockHttpServletResponse wrongKind = resolve(id, "FUNDS_HANDLED_EXTERNALLY", Map.of("stripeRefundRef", SUB));
        assertThat(wrongKind.getStatus()).as("a subscription id is not a refund id").isEqualTo(400);
        assertThat(wrongKind.getContentAsString()).contains("stripeRefundRef");
        assertThat(resolve(id, "FUNDS_HANDLED_EXTERNALLY", Map.of("stripeRefundRef", RE)).getStatus()).isEqualTo(200);
        assertThat(resolvedAudit(id)).contains("stripeRefund=" + RE).contains("obligations=refund:DUE").contains("formatChecksOnly");
    }

    @Test
    void anUnattributedPaymentIsNoActionOnlyWhenReplayHasRecordedItsCharge() throws Exception {
        String c = checkout(owner, CheckoutKind.NEW, null);
        Instant tPay = micros(Instant.now());
        String ref = "pay_d4_" + SEQ.incrementAndGet();
        fakeEt.payment(new VerifiedPayment(ref, ProviderPaymentStatus.SUCCEEDED, new Money(ET_AMOUNT, Currency.ETB), tPay, Map.of()));
        process(event(ref));
        String id = jdbc.queryForObject("select id from billing_exception where code = 'UNATTRIBUTED_PAYMENT'", String.class);

        assertThat(resolve(id, "NO_ACTION_REQUIRED", Map.of()).getStatus()).as("no reason category").isEqualTo(400);
        assertThat(obligations(id).path("allowedRefundReasons").toString()).as("the reason exists for this exception").contains("ATTRIBUTED_BY_REPLAY");
        MockHttpServletResponse notYet = resolve(id, "NO_ACTION_REQUIRED", Map.of("refundReason", "ATTRIBUTED_BY_REPLAY"));
        assertThat(notYet.getStatus()).as("NC-D4-03: no verified charge is recorded yet, so the refund is still due").isEqualTo(400);
        assertThat(notYet.getContentAsString()).contains("No verified charge is recorded for this payment");
        assertThat(status(id)).isEqualTo("OPEN");

        fakeEt.payment(new VerifiedPayment(ref, ProviderPaymentStatus.SUCCEEDED, new Money(ET_AMOUNT, Currency.ETB), tPay, metadata(c)));
        assertThat(act(id, "replay", "{\"rowVersion\":" + version(id) + "}").getStatus()).isEqualTo(200);
        assertThat(resolve(id, "NO_ACTION_REQUIRED", Map.of("refundReason", "CHARGE_CONFIRMED_VALID", "stripeInvoiceRef", ref)).getStatus())
                .as("CHARGE_CONFIRMED_VALID is only for P-R4 holds").isEqualTo(400);
        assertThat(resolve(id, "NO_ACTION_REQUIRED", Map.of("refundReason", "ATTRIBUTED_BY_REPLAY", "stripeInvoiceRef", ref)).getStatus())
                .as("the evidence must name this payment").isEqualTo(400);
        assertThat(resolve(id, "NO_ACTION_REQUIRED", Map.of("refundReason", "ATTRIBUTED_BY_REPLAY")).getStatus()).isEqualTo(200);
        assertThat(resolvedAudit(id)).contains("refundReason=ATTRIBUTED_BY_REPLAY");
    }

    @Test
    void aRefundThatIsDueCanNeverBeResolvedWithoutRefundEvidence() throws Exception {
        String manual = restaurantException(PaymentOutcome.REFUND_REQUIRED_MANUAL, Map.of(), null);
        String handedBack = handedBackRefund("FAILED_DEFINITE");
        String job = deadRefundJob();
        for (String id : List.of(manual, handedBack, job)) {
            // NC-D4-02: ATTRIBUTED_BY_REPLAY belongs to an unattributable payment only; refused here by that restriction, even though
            // this restaurant's payment does have a verified charge in the ledger
            assertThat(obligations(id).path("allowedRefundReasons").toString()).as(id).doesNotContain("ATTRIBUTED_BY_REPLAY");
            assertThat(count("select count(*) from payment where id = (select coalesce(e.payment_id, r.payment_id) from billing_exception e "
                    + "left join refund_request r on r.id = e.refund_request_id where e.id = ?) and kind = 'CHARGE' and verified_at is not null", id)).as("a recorded charge exists").isEqualTo(1);
            MockHttpServletResponse replayReason = resolve(id, "NO_ACTION_REQUIRED", Map.of("refundReason", "ATTRIBUTED_BY_REPLAY"));
            assertThat(replayReason.getStatus()).as(id).isEqualTo(400);
            assertThat(replayReason.getContentAsString()).as(id).contains("Not allowed here: the refund is due");
            // NC-D4-08: nothing given at all is refused by the evidence rule itself, naming the evidence this payment needs
            MockHttpServletResponse nothing = resolve(id, "FUNDS_HANDLED_EXTERNALLY", Map.of());
            assertThat(nothing.getStatus()).as(id).isEqualTo(400);
            assertThat(nothing.getContentAsString()).as(id).contains("This exception needs the refund method and its reference");
            assertThat(resolve(id, "NO_ACTION_REQUIRED", Map.of("refundReason", "CHARGE_CONFIRMED_VALID", "stripeInvoiceRef", "in_" + "SyntheticInvoice01")).getStatus())
                    .as(id).isEqualTo(400);
            assertThat(resolve(id, "NO_ACTION_REQUIRED", Map.of("refundReason", "ATTRIBUTED_BY_REPLAY")).getStatus()).as(id).isEqualTo(400);
            assertThat(resolve(id, "FUNDS_HANDLED_EXTERNALLY", Map.of()).getStatus()).as(id).isEqualTo(400);
            assertThat(resolve(id, "FUNDS_HANDLED_EXTERNALLY", Map.of("stripeRefundRef", RE)).getStatus()).as("K-E: not a Stripe payment").isEqualTo(400);
            assertThat(resolve(id, "FUNDS_HANDLED_EXTERNALLY", BANK).getStatus()).as(id).isEqualTo(200);
        }
    }

    @Test
    void aP_R4HoldMayBeConfirmedValidOnlyWithItsOwnInvoice() throws Exception {
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("providerInvoiceRef", "in_SyntheticHoldInvoice1");
        String id = restaurantException(RenewalOutcome.CUSTOMER_MISMATCH, facts, null);
        assertThat(resolve(id, "NO_ACTION_REQUIRED", Map.of("refundReason", "CHARGE_CONFIRMED_VALID", "stripeInvoiceRef", "in_SyntheticOtherInvoic")).getStatus()).isEqualTo(400);
        assertThat(resolve(id, "NO_ACTION_REQUIRED", Map.of("refundReason", "CHARGE_CONFIRMED_VALID")).getStatus()).as("evidence required").isEqualTo(400);
        assertThat(resolve(id, "NO_ACTION_REQUIRED", Map.of("refundReason", "CHARGE_CONFIRMED_VALID", "stripeInvoiceRef", "in_SyntheticHoldInvoice1")).getStatus())
                .isEqualTo(200);
        assertThat(resolvedAudit(id)).contains("obligations=refund:HOLD").contains("stripeInvoice=in_SyntheticHoldInvoice1");
    }

    @Test
    void noResolutionWhileAgafarisOwnRefundIsStillInProgress() throws Exception {
        // AGF SUB-R5-05 C-R505-1 (PO option a): a refund is in progress only while Agafari is still acting on it, that is,
        // while an exception that owns it is AUTO_HANDLING. Another exception about the same payment then can't be resolved.
        String handedBack = handedBackRefund("SUBMITTED");
        String payment = jdbc.queryForObject("select payment_id from billing_exception where id = ?", String.class, handedBack);
        String refund = jdbc.queryForObject("select refund_request_id from billing_exception where id = ?", String.class, handedBack);
        String business = jdbc.queryForObject("select business_id from billing_exception where id = ?", String.class, handedBack);
        jdbc.update("update billing_exception set status = 'AUTO_HANDLING' where id = ?", handedBack); // Agafari still acting
        new TransactionTemplate(transactions).executeWithoutResult(s -> exceptions.create(business, PaymentOutcome.STATE_CHANGED, payment, null, null, null, ET_AMOUNT, "ETB",
                Instant.now(), true, "OPEN", Map.of(), clock.now()));
        String other = jdbc.queryForObject("select id from billing_exception where payment_id = ? and code = ?", String.class, payment, PaymentOutcome.STATE_CHANGED);

        assertThat(resolve(other, "FUNDS_HANDLED_EXTERNALLY", BANK).getStatus()).isEqualTo(409);
        assertThat(resolve(other, "NO_ACTION_REQUIRED", Map.of()).getStatus()).isEqualTo(409);
        assertThat(status(other)).isEqualTo("OPEN");
        assertThat(obligations.of(other).refundInProgress()).isTrue();
        assertThat(refund).isNotNull();
    }

    @Test
    void aRefundHandedBackToAnOperatorNoLongerBlocksItsResolution() throws Exception {
        // AGF SUB-R5-05 C-R505-1 (PO option a): after a hand-back the automatic flow never acts again (R4-13 B4), so the
        // operator verifies the outcome and resolves with the usual evidence; the refund record is kept as it is
        for (String refundStatus : new String[] {"REQUESTED", "UNKNOWN", "SUBMITTED"}) {
            String id = handedBackRefund(refundStatus);
            String refund = jdbc.queryForObject("select refund_request_id from billing_exception where id = ?", String.class, id);
            if ("UNKNOWN".equals(refundStatus)) jdbc.update("update refund_request set status = 'UNKNOWN' where id = ?", refund);
            assertThat(obligations.of(id).refundInProgress()).as(refundStatus).isFalse();
            assertThat(resolve(id, "NO_ACTION_REQUIRED", Map.of("refundReason", "REFUNDED_BY_AGAFARI")).getStatus()).as(refundStatus + ": a due refund still needs evidence").isEqualTo(400);
            assertThat(resolve(id, "FUNDS_HANDLED_EXTERNALLY", BANK).getStatus()).as(refundStatus).isEqualTo(200);
            assertThat(jdbc.queryForObject("select status from refund_request where id = ?", String.class, refund)).as(refundStatus + ": the record is kept").isEqualTo(refundStatus);
        }
    }

    @Test
    void aRefundAgafariCompletedSatisfiesTheRefundObligation() throws Exception {
        String failed = handedBackRefund("FAILED_DEFINITE");
        assertThat(resolve(failed, "NO_ACTION_REQUIRED", Map.of("refundReason", "REFUNDED_BY_AGAFARI")).getStatus()).as("not refunded by Agafari").isEqualTo(400);
        String done = handedBackRefund("SUCCEEDED");
        assertThat(resolve(done, "NO_ACTION_REQUIRED", Map.of("refundReason", "REFUNDED_BY_AGAFARI")).getStatus()).isEqualTo(200);
        assertThat(resolvedAudit(done)).contains("refundReason=REFUNDED_BY_AGAFARI");
    }

    // ---- cancellation obligations (K-A, U2/U3) ----

    @Test
    void anH1ReviewNeedsTheExpectedSubscriptionWhenItIsCancelledAndNeverForcesACancellation() throws Exception {
        String id = handedBackCancellation("CAPABILITY_NOT_CONFIRMED", SUB);
        assertThat(resolve(id, "FUNDS_HANDLED_EXTERNALLY", Map.of("stripeSubscriptionRef", "sub_SyntheticSomeOther01", "cancelledAt", past())).getStatus())
                .as("not the expected subscription").isEqualTo(400);
        assertThat(resolve(id, "FUNDS_HANDLED_EXTERNALLY", Map.of("stripeSubscriptionRef", SUB)).getStatus()).as("the time is required").isEqualTo(400);
        assertThat(resolve(id, "FUNDS_HANDLED_EXTERNALLY", Map.of("stripeSubscriptionRef", RE, "cancelledAt", past())).getStatus()).as("a refund id is not a subscription").isEqualTo(400);
        assertThat(resolve(id, "FUNDS_HANDLED_EXTERNALLY", Map.of("stripeSubscriptionRef", SUB, "cancelledAt", future())).getStatus()).as("not in the future").isEqualTo(400);
        assertThat(resolve(id, "FUNDS_HANDLED_EXTERNALLY", Map.of("stripeSubscriptionRef", SUB, "cancelledAt", past())).getStatus()).isEqualTo(200);
        assertThat(resolvedAudit(id)).contains("stripeSubscription=" + SUB).contains("cancelledAt=").contains("expectedSubscription=" + SUB);

        String ended = handedBackCancellation("CAPABILITY_NOT_CONFIRMED", SUB);
        MockHttpServletResponse wrongEnded = resolve(ended, "NO_ACTION_REQUIRED", Map.of("cancellationReason", "SUBSCRIPTION_ALREADY_ENDED", "stripeSubscriptionRef", "sub_SyntheticSomeOther01"));
        assertThat(wrongEnded.getStatus()).as("NC-D4-07: 'already ended' naming another subscription").isEqualTo(400);
        assertThat(wrongEnded.getContentAsString()).contains("Not the subscription this exception concerns");
        assertThat(resolve(ended, "NO_ACTION_REQUIRED", Map.of("cancellationReason", "SUBSCRIPTION_ALREADY_ENDED", "stripeSubscriptionRef", SUB)).getStatus()).isEqualTo(200);

        String investigated = handedBackCancellation("CANCELLATION_OUTCOME_UNCERTAIN", SUB);
        assertThat(resolve(investigated, "NO_ACTION_REQUIRED", Map.of("cancellationReason", "CANCELLATION_NOT_PERMITTED", "stripeSubscriptionRef", SUB)).getStatus())
                .as("H1 is an investigation: it may conclude that cancelling is not safe").isEqualTo(200);
    }

    @Test
    void anH2HandBackForbidsCancellationEvidence() throws Exception {
        String id = handedBackCancellation("C4_SUBSCRIPTION_IS_ACTIVATED", SUB);
        assertThat(resolve(id, "FUNDS_HANDLED_EXTERNALLY", Map.of("stripeSubscriptionRef", SUB, "cancelledAt", past())).getStatus())
                .as("U2/U3: never resolved by cancelling the restaurant's active subscription").isEqualTo(400);
        assertThat(resolve(id, "NO_ACTION_REQUIRED", Map.of("cancellationReason", "SUBSCRIPTION_ALREADY_ENDED", "stripeSubscriptionRef", SUB)).getStatus()).isEqualTo(400);
        MockHttpServletResponse wrong = resolve(id, "NO_ACTION_REQUIRED", Map.of("cancellationReason", "CANCELLATION_NOT_PERMITTED", "stripeSubscriptionRef", "sub_SyntheticSomeOther01"));
        assertThat(wrong.getStatus()).as("NC-D4-07: a no-action outcome naming another subscription").isEqualTo(400);
        assertThat(wrong.getContentAsString()).contains("Not the subscription this exception concerns");
        assertThat(resolve(id, "NO_ACTION_REQUIRED", Map.of("cancellationReason", "CANCELLATION_NOT_PERMITTED", "stripeSubscriptionRef", SUB)).getStatus()).isEqualTo(200);
        assertThat(resolvedAudit(id)).contains("obligations=cancellation:FORBIDDEN(C4_SUBSCRIPTION_IS_ACTIVATED)").contains("cancellationReason=CANCELLATION_NOT_PERMITTED");
    }

    @Test
    void anH3HandBackIsResolvedAsNotFound() throws Exception {
        String id = handedBackCancellation("PROVIDER_SUBSCRIPTION_NOT_FOUND", null);
        assertThat(resolve(id, "NO_ACTION_REQUIRED", Map.of("cancellationReason", "CANCELLATION_NOT_PERMITTED")).getStatus()).isEqualTo(400);
        assertThat(resolve(id, "NO_ACTION_REQUIRED", Map.of("cancellationReason", "SUBSCRIPTION_NOT_FOUND")).getStatus()).isEqualTo(200);
    }

    @Test
    void refundAndCancellationObligationsAreSatisfiedIndependently() throws Exception {
        String id = restaurantException(PaymentOutcome.REFUND_REQUIRED_MANUAL, Map.of(), null);
        handBack(paymentOf(id), "C5_OTHER_OPEN_INVOICES", SUB);
        assertThat(resolve(id, "FUNDS_HANDLED_EXTERNALLY", BANK).getStatus()).as("the cancellation side is open").isEqualTo(400);
        assertThat(resolve(id, "NO_ACTION_REQUIRED", Map.of("cancellationReason", "SUBSCRIPTION_ALREADY_ENDED", "stripeSubscriptionRef", SUB)).getStatus())
                .as("the refund side is open").isEqualTo(400);
        Map<String, String> both = new LinkedHashMap<>(BANK);
        both.put("cancellationReason", "SUBSCRIPTION_ALREADY_ENDED");
        both.put("stripeSubscriptionRef", SUB);
        assertThat(resolve(id, "FUNDS_HANDLED_EXTERNALLY", both).getStatus()).isEqualTo(200);
        assertThat(resolvedAudit(id)).contains("refund:DUE").contains("cancellation:REVIEW(C5_OTHER_OPEN_INVOICES)");
    }

    @Test
    void aDeadCancelJobWithNoLocalSubscriptionIsCheckedForFormatOnly() throws Exception {
        String payment = paymentOf(restaurantException(PaymentOutcome.STATE_CHANGED, Map.of(), null));
        String id = deadJob(ProviderSubscriptionCancelHandler.TYPE, "{\"paymentId\":\"" + payment + "\"}");
        assertThat(resolve(id, "FUNDS_HANDLED_EXTERNALLY", Map.of("stripeSubscriptionRef", "sub_SyntheticAnyFormat01", "cancelledAt", past())).getStatus()).isEqualTo(200);
        assertThat(resolvedAudit(id)).contains("expectedSubscription=unknown");
    }

    @Test
    void aHistoricalHandBackWithoutAStructuredActionIsKeptForManualReview() throws Exception {
        String id = restaurantException(PaymentOutcome.STATE_CHANGED, Map.of(), null);
        audit.success("PROVIDER_SUBSCRIPTION_HANDED_BACK", null, AdminAuditService.SYSTEM, "BILLING_EXCEPTION", id, "reason=C2_OWNERSHIP_NOT_PROVEN payment=x subscription=" + SUB);
        JsonNode o = obligations(id);
        assertThat(o.path("cancellation").asString()).isEqualTo("UNCLASSIFIED");
        assertThat(o.path("historicalHandBack").asBoolean()).isTrue();
        assertThat(o.path("expectedSubscription").isNull()).as("historical text is never parsed").isTrue();
        assertThat(resolve(id, "NO_ACTION_REQUIRED", Map.of()).getStatus()).isEqualTo(400);
        assertThat(resolve(id, "NO_ACTION_REQUIRED", Map.of("cancellationReason", "CANCELLATION_NOT_PERMITTED")).getStatus()).isEqualTo(200);
        assertThat(resolvedAudit(id)).contains("historicalHandBack=manualReview");
    }

    // ---- rows with no obligation, consistency, formats ----

    @Test
    void anExceptionWithoutObligationsIsUnchangedAndRefusesEvidence() throws Exception {
        String plain = restaurantException(PaymentOutcome.STATE_CHANGED, Map.of(), null);
        assertThat(resolve(plain, "NO_ACTION_REQUIRED", Map.of("stripeRefundRef", RE)).getStatus()).as("not applicable").isEqualTo(400);
        assertThat(resolve(plain, "NO_ACTION_REQUIRED", Map.of()).getStatus()).isEqualTo(200);
        assertThat(obligations(plain).path("refund").asString()).isEqualTo("NONE");
    }

    @Test
    void theResolutionMustMatchWhatWasDone() throws Exception {
        String id = stripeUnattributed();
        assertThat(resolve(id, "NO_ACTION_REQUIRED", Map.of("stripeRefundRef", RE)).getStatus()).as("a refund was made: handled externally").isEqualTo(400);
        String hold = restaurantException(RenewalOutcome.AMOUNT_MISMATCH, Map.of("providerInvoiceRef", "in_SyntheticHoldInvoice2"), null);
        assertThat(resolve(hold, "FUNDS_HANDLED_EXTERNALLY", Map.of("refundReason", "CHARGE_CONFIRMED_VALID", "stripeInvoiceRef", "in_SyntheticHoldInvoice2")).getStatus())
                .as("nothing was done in Stripe: no action").isEqualTo(400);
    }

    @Test
    void aNonStripeRefundIsEvidencedByAStructuredMethodAndReference() throws Exception {
        String id = restaurantException(PaymentOutcome.REFUND_REQUIRED_MANUAL, Map.of(), null);
        JsonNode o = obligations(id);
        assertThat(o.path("paymentProvider").asString()).isEqualTo(PROVIDER);
        assertThat(o.path("refundEvidence").asString()).isEqualTo("EXTERNAL_METHOD_AND_REFERENCE");
        assertThat(resolve(id, "FUNDS_HANDLED_EXTERNALLY", Map.of("externalRefundMethod", "BANK_TRANSFER")).getStatus()).as("the reference is required").isEqualTo(400);
        assertThat(resolve(id, "FUNDS_HANDLED_EXTERNALLY", Map.of("externalRefundMethod", "BANK_TRANSFER", "externalRefundReference", "   ")).getStatus()).isEqualTo(400);
        assertThat(resolve(id, "FUNDS_HANDLED_EXTERNALLY", Map.of("externalRefundMethod", "BANK_TRANSFER", "externalRefundReference", RE)).getStatus())
                .as("never Stripe-formatted").isEqualTo(400);
        assertThat(resolve(id, "FUNDS_HANDLED_EXTERNALLY", Map.of("externalRefundMethod", "CASH", "externalRefundReference", "R-1")).getStatus()).as("a known method").isEqualTo(400);
        assertThat(resolve(id, "FUNDS_HANDLED_EXTERNALLY", Map.of("externalRefundReference", "BANK-REF-1")).getStatus()).as("the method is required").isEqualTo(400);
        assertThat(resolve(id, "FUNDS_HANDLED_EXTERNALLY", Map.of("externalRefundMethod", "OTHER_PROVIDER", "externalRefundReference", "CHAPA-TX-778812")).getStatus()).isEqualTo(200);
        assertThat(resolvedAudit(id)).contains("externalRefund=OTHER_PROVIDER reference=CHAPA-TX-778812").contains("paymentProvider=" + PROVIDER);
    }

    @Test
    void aStripePaymentRefusesTheExternalMethod() throws Exception {
        String id = stripeUnattributed();
        assertThat(obligations(id).path("refundEvidence").asString()).isEqualTo("STRIPE_REFUND_ID");
        Map<String, String> both = new LinkedHashMap<>(BANK);
        both.put("stripeRefundRef", RE);
        assertThat(resolve(id, "FUNDS_HANDLED_EXTERNALLY", both).getStatus()).as("one kind of refund evidence").isEqualTo(400);
        MockHttpServletResponse nothing = resolve(id, "FUNDS_HANDLED_EXTERNALLY", Map.of());
        assertThat(nothing.getStatus()).isEqualTo(400);
        assertThat(nothing.getContentAsString()).as("NC-D4-08: the Stripe evidence rule itself refuses").contains("This exception needs the Stripe refund id of the money returned");
        assertThat(resolve(id, "FUNDS_HANDLED_EXTERNALLY", Map.of("stripeRefundRef", RE)).getStatus()).isEqualTo(200);
    }

    // ---- structured hand-back actions (K-B) ----

    @Test
    void newHandBacksWriteStructuredActionsForEveryReason() {
        Map<String, String> expected = new LinkedHashMap<>();
        for (String r : List.of("CAPABILITY_NOT_CONFIRMED", "CANCELLATION_OUTCOME_UNCERTAIN", "PROVIDER_REFUSED_LOOKUP", "PROVIDER_REFUSED_CANCELLATION", "C5_OTHER_OPEN_INVOICES"))
            expected.put(r, "PROVIDER_SUBSCRIPTION_CANCELLATION_REVIEW");
        for (String r : List.of("C1_NOT_A_TERMINAL_VERIFIED_CHARGE", "C2_OWNERSHIP_NOT_PROVEN", "C3_LIVE_MODE_OBJECT", "C4_SUBSCRIPTION_IS_ACTIVATED", "C6_STATUS_NOT_CANCELLABLE",
                "N6_OWNERSHIP_NOT_PROVEN"))
            expected.put(r, "PROVIDER_SUBSCRIPTION_CANCELLATION_FORBIDDEN");
        expected.put("PROVIDER_SUBSCRIPTION_NOT_FOUND", "PROVIDER_SUBSCRIPTION_CANCELLATION_NOT_FOUND");
        expected.forEach((reason, action) -> assertThat(CancellationHandBack.actionFor(reason)).as(reason).isEqualTo(action));
        assertThat(CancellationHandBack.actionFor("SOMETHING_NEW")).as("an unknown reason is an investigation, never permission").isEqualTo("PROVIDER_SUBSCRIPTION_CANCELLATION_REVIEW");

        String payment = paymentOf(restaurantException(PaymentOutcome.STATE_CHANGED, Map.of(), null));
        handBack(payment, "C4_SUBSCRIPTION_IS_ACTIVATED", SUB);
        assertThat(jdbc.queryForObject("select detail from admin_audit_event where action = 'PROVIDER_SUBSCRIPTION_CANCELLATION_FORBIDDEN' and target_type = 'PAYMENT' and target_id = ?",
                String.class, payment)).isEqualTo("reason=C4_SUBSCRIPTION_IS_ACTIVATED subscription=" + SUB);

        String refund = handedBackRefund("FAILED_DEFINITE");
        assertThat(count("select count(*) from admin_audit_event where action = 'BILLING_EXCEPTION_REFUND_HANDED_BACK' and target_id = ?", refund)).isEqualTo(1);
    }

    @Test
    void everyReasonTheCancelJobHandsBackIsClassifiedExplicitly() throws Exception {
        String source = java.nio.file.Files.readString(java.nio.file.Path.of("src/main/java/com/agafari/com/billing/ProviderSubscriptionCancelHandler.java"));
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"((?:C\\d|N\\d)_[A-Z0-9_]+|CAPABILITY_[A-Z_]+|CANCELLATION_[A-Z_]+|PROVIDER_(?:REFUSED|SUBSCRIPTION_NOT)[A-Z_]*)\"").matcher(source);
        java.util.Set<String> reasons = new java.util.TreeSet<>();
        while (m.find()) reasons.add(m.group(1));
        assertThat(reasons).as("the hand-back reasons found").hasSizeGreaterThanOrEqualTo(12);
        assertThat(reasons).allSatisfy(r -> assertThat(CancellationHandBack.isKnown(r)).as(r + " must be classified (REVIEW, FORBIDDEN or NOT_FOUND)").isTrue());
    }

    // ---- the obligations API ----

    @Test
    void theObligationsApiIsSuperAdminOnlyAndSaysChecksAreFormatOnly() throws Exception {
        String id = handedBackCancellation("C2_OWNERSHIP_NOT_PROVEN", SUB);
        JsonNode o = obligations(id);
        assertThat(o.path("cancellation").asString()).isEqualTo("FORBIDDEN");
        assertThat(o.path("cancellationReasonCode").asString()).isEqualTo("C2_OWNERSHIP_NOT_PROVEN");
        assertThat(o.path("expectedSubscription").asString()).isEqualTo(SUB);
        assertThat(o.path("allowedCancellationReasons").toString()).isEqualTo("[\"CANCELLATION_NOT_PERMITTED\"]");
        assertThat(o.path("cancellationEvidenceAllowed").asBoolean()).isFalse();
        assertThat(o.path("verificationNote").asString()).contains("do not prove").contains("Stripe");
        assertThat(mockMvc.perform(get("/api/admin/billing/exceptions/" + id + "/obligations").header("Authorization", data.bearer(owner))).andReturn().getResponse().getStatus())
                .isEqualTo(403);
        assertThat(mockMvc.perform(get("/api/admin/billing/exceptions/" + id + "/obligations")).andReturn().getResponse().getStatus()).isEqualTo(401);
    }

    // ---- fixtures ----

    /** A restaurant-less unattributable payment whose provider is Stripe (V23_7 identity), as gate 3 records it. */
    private String stripeUnattributed() {
        String event = UUID.randomUUID().toString(), invoice = "in_SyntheticStripe" + SEQ.incrementAndGet() + "x";
        jdbc.update("insert into provider_event (id, provider, event_id, type, payload, status) values (?, 'STRIPE', ?, 'invoice.paid', '{}'::jsonb, 'QUARANTINED')", event,
                "evt_d4_" + SEQ.incrementAndGet());
        new TransactionTemplate(transactions).executeWithoutResult(s -> exceptions.createForPayment(UnattributedPayments.UNATTRIBUTED, event, 2500L, "USD", Instant.now(),
                Map.of("fundsStatus", "COLLECTED_VERIFIED"), clock.now(), "STRIPE", invoice));
        return jdbc.queryForObject("select id from billing_exception where provider_event_id = ?", String.class, event);
    }

    /** A verified charge of a fresh restaurant (a clean activation), with one exception of {@code code} on it. */
    private String restaurantException(String code, Map<String, Object> facts, String refundRequestId) {
        Tenant t = data.tenant("d4-" + SEQ.incrementAndGet());
        activate(t, micros(Instant.now()));
        String payment = jdbc.queryForObject("select id from payment where business_id = ? and kind = 'CHARGE'", String.class, t.businessId());
        new TransactionTemplate(transactions).executeWithoutResult(s -> exceptions.create(t.businessId(), code, payment, null, null, refundRequestId, ET_AMOUNT, "ETB",
                Instant.now(), true, "OPEN", facts, clock.now()));
        return jdbc.queryForObject("select id from billing_exception where payment_id = ? and code = ?", String.class, payment, code);
    }

    /** A refund request for a fresh restaurant's charge, moved to {@code status}, linked to an OPEN exception. */
    private String handedBackRefund(String status) {
        Tenant t = data.tenant("d4r-" + SEQ.incrementAndGet());
        activate(t, micros(Instant.now()));
        String payment = jdbc.queryForObject("select id from payment where business_id = ? and kind = 'CHARGE'", String.class, t.businessId());
        String refund = new TransactionTemplate(transactions).execute(s -> {
            locks.configShared();
            locks.restaurant(t.businessId());
            return refunds.request(t.businessId(), payment, "TEST", "d4");
        });
        jdbc.update("delete from job where type = ? and key = ?", RefundService.JOB_TYPE, refund);
        if (!"REQUESTED".equals(status)) jdbc.update("update refund_request set status = 'SUBMITTING', idempotency_key = ?, submitted_at = now() where id = ?", "k-" + refund, refund);
        if ("SUBMITTED".equals(status) || "SUCCEEDED".equals(status)) jdbc.update("update refund_request set status = 'SUBMITTED', provider_refund_ref = ? where id = ?", "re_fake_" + refund.substring(0, 8), refund);
        if ("SUCCEEDED".equals(status)) {
            // AGF SUB-R5-07 (V23.8): a SUCCEEDED request needs its verified, linked REFUND row, as settlement writes it
            jdbc.update("insert into payment (id, business_id, provider, provider_payment_ref, amount_minor, currency, kind, status, occurred_at, verified_at, verification, refund_of_payment_id) "
                    + "select ?, business_id, provider, ?, amount_minor, currency, 'REFUND', 'SUCCEEDED', now(), now(), 'SIGNED_WEBHOOK+API_FETCH', id from payment where id = ?",
                    java.util.UUID.randomUUID().toString(), "re_fake_" + refund.substring(0, 8), payment);
            jdbc.update("update refund_request set status = 'SUCCEEDED' where id = ?", refund);
        }
        if ("FAILED_DEFINITE".equals(status)) jdbc.update("update refund_request set status = 'FAILED_DEFINITE' where id = ?", refund);
        new TransactionTemplate(transactions).executeWithoutResult(s -> exceptions.create(t.businessId(), PaymentOutcome.LATE_PAYMENT, payment, null, null, refund, ET_AMOUNT, "ETB",
                Instant.now(), true, "AUTO_HANDLING", Map.of(), clock.now()));
        new TransactionTemplate(transactions).executeWithoutResult(s -> exceptions.handBack(refund, "SYNTHETIC_HAND_BACK", status));
        return jdbc.queryForObject("select id from billing_exception where refund_request_id = ?", String.class, refund);
    }

    private String deadRefundJob() {
        Tenant t = data.tenant("d4j-" + SEQ.incrementAndGet());
        activate(t, micros(Instant.now()));
        String payment = jdbc.queryForObject("select id from payment where business_id = ? and kind = 'CHARGE'", String.class, t.businessId());
        String refund = new TransactionTemplate(transactions).execute(s -> {
            locks.configShared();
            locks.restaurant(t.businessId());
            return refunds.request(t.businessId(), payment, "TEST", "d4j");
        });
        jdbc.update("update refund_request set status = 'SUBMITTING', idempotency_key = ?, submitted_at = now() where id = ?", "k-" + refund, refund);
        jdbc.update("update refund_request set status = 'FAILED_DEFINITE' where id = ?", refund);
        jdbc.update("delete from job where type = ? and key = ?", RefundService.JOB_TYPE, refund);
        return deadJob(RefundService.JOB_TYPE, "{\"refundRequestId\":\"" + refund + "\"}");
    }

    private String deadJob(String type, String payload) {
        String job = UUID.randomUUID().toString();
        jdbc.update("insert into job (id, type, key, payload, payload_hash, status, claims, first_attempt_at, finished_at, last_error, last_error_kind) "
                + "values (?, ?, ?, ?::jsonb, ?, 'DEAD', 8, now() - interval '20 hours', now(), 'synthetic failure', 'PERMANENT')", job, type, "d4-" + SEQ.incrementAndGet(), payload, "h" + SEQ.get());
        Map<String, Object> j = jdbc.queryForMap("select key, payload::text as payload, first_attempt_at from job where id = ?", job);
        DeadJobListener.DeadJob dead = new DeadJobListener.DeadJob(job, type, (String) j.get("key"), (String) j.get("payload"), 8, ((Timestamp) j.get("first_attempt_at")).toInstant(),
                "synthetic failure", "PERMANENT", DeadJobListener.Path.LOST_WORKER);
        new TransactionTemplate(transactions).executeWithoutResult(s -> deadJobs.onDead(dead));
        return jdbc.queryForObject("select id from billing_exception where source_job_id = ?", String.class, job);
    }

    /** An OPEN exception on a fresh restaurant's charge, handed back by the cancel job for {@code reason}. */
    private String handedBackCancellation(String reason, String subscription) {
        String id = restaurantException(PaymentOutcome.STATE_CHANGED, Map.of(), null);
        handBack(paymentOf(id), reason, subscription);
        return id;
    }

    private void handBack(String payment, String reason, String subscription) {
        String business = jdbc.queryForObject("select business_id from payment where id = ?", String.class, payment);
        new TransactionTemplate(transactions).executeWithoutResult(s -> {
            locks.restaurant(business);
            exceptions.handBackPayment(payment, reason, subscription == null ? "" : "subscription=" + subscription, subscription);
        });
    }

    private String paymentOf(String exceptionId) {
        return jdbc.queryForObject("select payment_id from billing_exception where id = ?", String.class, exceptionId);
    }

    private MockHttpServletResponse resolve(String id, String resolution, Map<String, String> fields) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>(fields);
        body.put("rowVersion", version(id));
        body.put("resolution", resolution);
        body.put("note", "Checked in Stripe per the runbook");
        return act(id, "resolve", mapper.writeValueAsString(body));
    }

    private MockHttpServletResponse act(String id, String action, String body) throws Exception {
        return mockMvc.perform(post("/api/admin/billing/exceptions/" + id + "/" + action).contentType(MediaType.APPLICATION_JSON).content(body)
                .header("Authorization", data.adminBearer(admin))).andReturn().getResponse();
    }

    private JsonNode obligations(String id) throws Exception {
        MockHttpServletResponse r = mockMvc.perform(get("/api/admin/billing/exceptions/" + id + "/obligations").header("Authorization", data.adminBearer(admin))).andReturn().getResponse();
        assertThat(r.getStatus()).isEqualTo(200);
        return mapper.readTree(r.getContentAsString());
    }

    private String resolvedAudit(String id) {
        return jdbc.queryForObject("select detail from admin_audit_event where action = 'BILLING_EXCEPTION_RESOLVED' and target_id = ?", String.class, id);
    }

    private int version(String id) {
        return jdbc.queryForObject("select row_version from billing_exception where id = ?", Integer.class, id);
    }

    private String status(String id) {
        return jdbc.queryForObject("select status from billing_exception where id = ?", String.class, id);
    }

    private static String past() {
        return Instant.now().minus(2, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS).toString();
    }

    private static String future() {
        return Instant.now().plus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS).toString();
    }
}

package com.agafari.com.billing;

import com.agafari.com.billing.RefundService.Outcome;
import com.agafari.com.billing.fake.FakeProviderClient;
import com.agafari.com.billing.port.InboundEvent;
import com.agafari.com.billing.port.ProviderRefundStatus;
import com.agafari.com.billing.port.VerifiedRefund;
import com.agafari.com.billing.port.CheckoutKind;
import com.agafari.com.jobs.TransientJobException;
import com.agafari.com.support.TestDataFactory.Tenant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * AGF SUB-R5-07 (PO S-A to S-H, safeguards 1–9): verified refund settlement with the fake provider on PostgreSQL. Every
 * outcome comes from a re-fetch; the event body only names what to re-fetch. All data is SYNTHETIC.
 */
class RefundSettlementTest extends PaymentOutcomeTestBase {

    @Autowired private RefundService refunds;
    @Autowired private RefundSettlementService settlement;
    @Autowired private ResolutionObligations obligations;

    @AfterEach
    void resetClock() {
        clock.reset();
    }

    // ---- fixtures ----

    /** Row 3 (a late payment): one REQUESTED refund and its AUTO_HANDLING exception. */
    private String lateRefund(Tenant t) {
        Instant expires = micros(Instant.now().plus(1, ChronoUnit.HOURS));
        process(event(paid(checkout(t, CheckoutKind.NEW, null, price, ET_AMOUNT, expires), expires.plusSeconds(1))));
        return jdbc.queryForObject("select r.id from refund_request r join payment p on p.id = r.payment_id where p.business_id = ?", String.class, t.businessId());
    }

    private String submitted(Tenant t) {
        String id = lateRefund(t);
        assertThat(refunds.execute(id)).isEqualTo(Outcome.SUBMITTED);
        return id;
    }

    private Map<String, Object> refund(String id) {
        return jdbc.queryForMap("select * from refund_request where id = ?", id);
    }

    private String refundRef(String id) {
        return (String) refund(id).get("provider_refund_ref");
    }

    private Map<String, Object> exceptionFor(String refundId) {
        return jdbc.queryForMap("select * from billing_exception where refund_request_id = ? and code <> ?", refundId, RefundSettlementService.REFUND_DISCREPANCY);
    }

    private String chargeRef(String id) {
        return jdbc.queryForObject("select p.provider_payment_ref from refund_request r join payment p on p.id = r.payment_id where r.id = ?", String.class, id);
    }

    /** A signed refund event naming {@code refundRef} (and optionally a request), stored as the webhook stores it. */
    private String refundEvent(String refundRef, String requestHint) {
        String eventId = "evt_refund_" + UUID.randomUUID();
        String body = "{\"id\":\"" + eventId + "\",\"type\":\"refund.updated\",\"refund_ref\":\"" + refundRef + "\""
                + (requestHint == null ? "" : ",\"refund_request_id\":\"" + requestHint + "\"") + "}";
        inbox.store(PROVIDER, new InboundEvent(eventId, "refund.updated"), body.getBytes(StandardCharsets.UTF_8));
        return jdbc.queryForObject("select id from provider_event where provider = ? and event_id = ?", String.class, PROVIDER, eventId);
    }

    private int refundRows(String id) {
        return count("select count(*) from payment where kind = 'REFUND' and refund_of_payment_id = ?", refund(id).get("payment_id"));
    }

    private int discrepancies(String id) {
        return count("select count(*) from billing_exception where code = ? and payment_id = ?", RefundSettlementService.REFUND_DISCREPANCY, refund(id).get("payment_id"));
    }

    private void assertUnsettled(String id, String status) {
        assertThat(refund(id).get("status")).isEqualTo(status);
        assertThat(refundRows(id)).as("no REFUND row without matching verified evidence").isZero();
        assertThat(count("select count(*) from billing_exception where resolution = 'REFUNDED_AUTOMATICALLY'")).isZero();
    }

    private VerifiedRefund answer(String id, String ref, ProviderRefundStatus status, Money amount, String paymentRef, String requestId) {
        return new VerifiedRefund(ref, paymentRef, status, amount, FakeProviderClient.PAID_AT.plusSeconds(60), requestId);
    }

    // ---- AC1: a verified success ----

    @Test
    void ac1AVerifiedSuccessSettlesOnceWithOneLinkedRefundRowAndResolvesTheException() {
        String id = submitted(owner);
        String ref = refundRef(id);
        fakeEt.refundOutcome(ref, ProviderRefundStatus.SUCCEEDED);
        String eventId = refundEvent(ref, null);

        assertThat(process(eventId)).isEqualTo(PaymentOutcomeService.Result.PROCESSED);

        Map<String, Object> r = refund(id);
        assertThat(r.get("status")).isEqualTo("SUCCEEDED");
        Map<String, Object> row = jdbc.queryForMap("select * from payment where kind = 'REFUND' and provider_payment_ref = ?", ref);
        Map<String, Object> charge = jdbc.queryForMap("select * from payment where id = ?", r.get("payment_id"));
        assertThat(row).containsEntry("status", "SUCCEEDED").containsEntry("amount_minor", ET_AMOUNT).containsEntry("currency", "ETB")
                .containsEntry("refund_of_payment_id", charge.get("id")).containsEntry("business_id", owner.businessId()).containsEntry("provider", PROVIDER)
                .containsEntry("verification", PaymentOutcomeService.VERIFICATION);
        assertThat(row.get("verified_at")).isNotNull();
        assertThat(refundRows(id)).isEqualTo(1);
        assertThat(exceptionFor(id)).containsEntry("status", "RESOLVED").containsEntry("resolution", "REFUNDED_AUTOMATICALLY").containsEntry("resolved_by", "system");
        assertThat(eventRow(eventId).get("status")).isEqualTo("PROCESSED");
        assertThat(count("select count(*) from admin_audit_event where action = 'BILLING_REFUND_SETTLED' and target_id = ?", id)).isEqualTo(1);
        assertThat(fakeEt.verifyRefundRanInTransaction()).as("the re-fetch runs outside any transaction").isFalse();
        assertThat(fakeEt.refundSubmitCalls()).isEqualTo(1);
    }

    // ---- AC2: a verified failure ----

    @Test
    void ac2AVerifiedFailureFailsHandsBackAndWritesNoLedgerRow() {
        String id = submitted(owner);
        String ref = refundRef(id);
        fakeEt.refundOutcome(ref, ProviderRefundStatus.FAILED);

        assertThat(process(refundEvent(ref, null))).isEqualTo(PaymentOutcomeService.Result.PROCESSED);

        assertUnsettled(id, "FAILED");
        assertThat(exceptionFor(id).get("status")).isEqualTo("OPEN");
        assertThat(count("select count(*) from admin_audit_event where action = 'BILLING_EXCEPTION_HANDED_BACK' and detail like ?", "%reason=REFUND_REJECTED%refund=" + id + "%"))
                .isEqualTo(1);
        assertThat(refunds.execute(id)).as("never resubmitted").isEqualTo(Outcome.NOTHING_TO_DO);
        assertThat(fakeEt.refundSubmitCalls()).isEqualTo(1);
    }

    // ---- AC3: early and out-of-order events ----

    @Test
    void ac3AnEventDuringTheSubmissionWaitsAndSettlesOnlyAfterTheSubmitterRecordsItsAnswer() {
        String id = lateRefund(owner);
        String charge = chargeRef(id);
        fakeEt.refundOutcome(answer(id, "fake_refund_1", ProviderRefundStatus.SUCCEEDED, new Money(ET_AMOUNT, Currency.ETB), charge, id));
        String eventId = refundEvent("fake_refund_1", id);
        Throwable[] during = new Throwable[1];
        fakeEt.onRefund(() -> {
            try {
                process(eventId);
            } catch (Throwable t) {
                during[0] = t;
            }
        });

        assertThat(refunds.execute(id)).isEqualTo(Outcome.SUBMITTED);

        assertThat(during[0]).as("SUBMITTING is never overwritten: the event waits").isInstanceOf(TransientJobException.class);
        assertThat(eventRow(eventId).get("status")).isEqualTo("PENDING");
        assertThat(refund(id)).containsEntry("status", "SUBMITTED").containsEntry("provider_refund_ref", "fake_refund_1");
        assertThat(refundRows(id)).isZero();

        assertThat(process(eventId)).isEqualTo(PaymentOutcomeService.Result.PROCESSED);
        assertThat(refund(id).get("status")).isEqualTo("SUCCEEDED");
        assertThat(refundRows(id)).isEqualTo(1);
    }

    @Test
    void ac3AnEventForAnUnknownRefundRecordsItSubmittedThenSettlesItAndNothingIsResubmitted() {
        fakeEt.script(FakeProviderClient.Script.TIMEOUT_AFTER_ACCEPT);
        String id = lateRefund(owner);
        assertThatThrownBy(() -> refunds.execute(id)).isInstanceOf(TransientJobException.class);
        assertThat(refund(id).get("status")).isEqualTo("UNKNOWN");
        fakeEt.script(FakeProviderClient.Script.SUCCESS).refundOutcome("fake_refund_1", ProviderRefundStatus.SUCCEEDED);

        assertThat(process(refundEvent("fake_refund_1", id))).isEqualTo(PaymentOutcomeService.Result.PROCESSED);

        assertThat(refund(id)).containsEntry("status", "SUCCEEDED").containsEntry("provider_refund_ref", "fake_refund_1");
        assertThat(refundRows(id)).isEqualTo(1);
        assertThat(exceptionFor(id).get("resolution")).isEqualTo("REFUNDED_AUTOMATICALLY");
        assertThat(refunds.execute(id)).isEqualTo(Outcome.NOTHING_TO_DO);
        assertThat(fakeEt.refundSubmitCalls()).as("one submission").isEqualTo(1);
    }

    @Test
    void ac3AnEventNamingARequestThatWasNeverSubmittedIsQuarantined() {
        String id = lateRefund(owner);
        fakeEt.refundOutcome(answer(id, "fake_refund_9", ProviderRefundStatus.SUCCEEDED, new Money(ET_AMOUNT, Currency.ETB), chargeRef(id), id));
        String eventId = refundEvent("fake_refund_9", id);

        assertThat(process(eventId)).isEqualTo(PaymentOutcomeService.Result.QUARANTINED);

        assertUnsettled(id, "REQUESTED");
        assertThat(eventRow(eventId).get("status")).isEqualTo("QUARANTINED");
    }

    // ---- AC4: settled once ----

    @Test
    void ac4ARepeatedEventAndTheSweepSettleOnce() {
        String id = submitted(owner);
        String ref = refundRef(id);
        fakeEt.refundOutcome(ref, ProviderRefundStatus.SUCCEEDED);
        assertThat(process(refundEvent(ref, null))).isEqualTo(PaymentOutcomeService.Result.PROCESSED);

        String again = refundEvent(ref, id);
        assertThat(process(again)).isEqualTo(PaymentOutcomeService.Result.PROCESSED);
        assertThat((String) eventRow(again).get("last_error")).startsWith("REFUND_ALREADY_SETTLED");
        assertThat(settlement.sweep(clock.now().plusSeconds(1)).checked()).as("nothing left to sweep").isZero();

        assertThat(refundRows(id)).isEqualTo(1);
        assertThat(count("select count(*) from admin_audit_event where action = 'BILLING_REFUND_SETTLED' and target_id = ?", id)).isEqualTo(1);
        assertThat(discrepancies(id)).isZero();
    }

    @Test
    void ac4TwoConcurrentEventsSettleOnce() throws Exception {
        for (int round = 0; round < 4; round++) {
            Tenant t = data.tenant("refund-settle-race-" + round);
            String id = submitted(t);
            String ref = refundRef(id);
            fakeEt.refundOutcome(ref, ProviderRefundStatus.SUCCEEDED);
            String[] events = {refundEvent(ref, null), refundEvent(ref, id)};

            race(2, i -> () -> {
                process(events[i]);
                return 0;
            });

            assertThat(refundRows(id)).as("round %d", round).isEqualTo(1);
            assertThat(refund(id).get("status")).isEqualTo("SUCCEEDED");
            assertThat(discrepancies(id)).isZero();
        }
    }

    @Test
    void ac4AnEventRacingTheSweepSettlesOnce() throws Exception {
        for (int round = 0; round < 4; round++) {
            Tenant t = data.tenant("refund-sweep-race-" + round);
            String id = submitted(t);
            String ref = refundRef(id);
            fakeEt.refundOutcome(ref, ProviderRefundStatus.SUCCEEDED);
            String eventId = refundEvent(ref, null);
            Instant now = clock.now().plusSeconds(1);

            race(2, i -> () -> {
                if (i == 0) process(eventId);
                else settlement.sweep(now);
                return 0;
            });

            assertThat(refundRows(id)).as("round %d", round).isEqualTo(1);
            assertThat(count("select count(*) from admin_audit_event where action = 'BILLING_REFUND_SETTLED' and target_id = ?", id)).isEqualTo(1);
        }
    }

    // ---- AC5: evidence that doesn't match ----

    @Test
    void ac5ARefundOfAnotherPaymentIsQuarantinedWithNoStateChange() {
        String id = submitted(owner);
        String ref = refundRef(id);
        fakeEt.refundOutcome(answer(id, ref, ProviderRefundStatus.SUCCEEDED, new Money(ET_AMOUNT, Currency.ETB), "pay_of_someone_else", id));
        String eventId = refundEvent(ref, null);

        assertThat(process(eventId)).isEqualTo(PaymentOutcomeService.Result.QUARANTINED);

        assertUnsettled(id, "SUBMITTED");
        assertThat(exceptionFor(id).get("status")).isEqualTo("AUTO_HANDLING");
        assertThat(discrepancies(id)).as("S-H").isEqualTo(1);
    }

    @Test
    void ac5AnotherAmountCurrencyOrRequestIsADiscrepancyAndNeverSettles() {
        record Wrong(String name, Money amount, String request) { }
        int round = 0;
        for (Wrong w : new Wrong[]{new Wrong("amount", new Money(ET_AMOUNT - 1, Currency.ETB), null), new Wrong("currency", new Money(ET_AMOUNT, Currency.USD), null),
                new Wrong("request", new Money(ET_AMOUNT, Currency.ETB), UUID.randomUUID().toString()), new Wrong("no request", new Money(ET_AMOUNT, Currency.ETB), "")}) {
            Tenant t = data.tenant("refund-wrong-" + round++);
            String id = submitted(t);
            String ref = refundRef(id);
            fakeEt.refundOutcome(answer(id, ref, ProviderRefundStatus.SUCCEEDED, w.amount(), chargeRef(id), w.request() == null ? id : w.request()));

            assertThat(process(refundEvent(ref, null))).as(w.name()).isEqualTo(PaymentOutcomeService.Result.QUARANTINED);

            assertUnsettled(id, "SUBMITTED");
            assertThat(discrepancies(id)).as(w.name()).isEqualTo(1);
            Map<String, Object> d = jdbc.queryForMap("select * from billing_exception where code = 'REFUND_DISCREPANCY' and payment_id = ?", refund(id).get("payment_id"));
            assertThat(d).containsEntry("status", "OPEN").containsEntry("involves_customer_funds", true).containsEntry("business_id", t.businessId());
            assertThat(d.get("due_at")).as("the SUB-R4-11 SLA").isNotNull();
        }
    }

    @Test
    void ac5AnEventNamingNoKnownRefundIsQuarantinedWithoutAProviderCall() {
        String id = submitted(owner);
        String eventId = refundEvent("fake_refund_unknown", null);

        assertThat(process(eventId)).isEqualTo(PaymentOutcomeService.Result.QUARANTINED);

        assertThat(fakeEt.verifyRefundCalls()).isZero();
        assertUnsettled(id, "SUBMITTED");
    }

    // ---- AC6: pending is not succeeded; an empty lookup is not failure ----

    @Test
    void ac6APendingRefundStaysUnresolvedAndIsRetriedNeverFailed() {
        String id = submitted(owner);
        String ref = refundRef(id);
        String eventId = refundEvent(ref, null); // unscripted, the fake reports the refund PENDING

        assertThatThrownBy(() -> process(eventId)).isInstanceOf(TransientJobException.class);
        assertThat(eventRow(eventId).get("status")).isEqualTo("PENDING");
        assertThat(settlement.sweep(clock.now().plusSeconds(1)).settled()).isZero();
        assertUnsettled(id, "SUBMITTED");
        assertThat(exceptionFor(id).get("status")).isEqualTo("AUTO_HANDLING");

        fakeEt.refundOutcome(ref, ProviderRefundStatus.SUCCEEDED);
        assertThat(process(eventId)).isEqualTo(PaymentOutcomeService.Result.PROCESSED);
        assertThat(refund(id).get("status")).isEqualTo("SUCCEEDED");
    }

    @Test
    void ac6ATimeoutOrAnUnverifiableRefundIsNeverAFailure() {
        String id = submitted(owner);
        String ref = refundRef(id);
        fakeEt.script(FakeProviderClient.Script.VERIFY_TIMEOUT);
        String eventId = refundEvent(ref, null);

        assertThatThrownBy(() -> process(eventId)).isInstanceOf(TransientJobException.class);
        assertThat(settlement.sweep(clock.now().plusSeconds(1)).unresolved()).isEqualTo(1);

        assertUnsettled(id, "SUBMITTED");
        assertThat(exceptionFor(id).get("status")).isEqualTo("AUTO_HANDLING");
    }

    // ---- AC7: the database ----

    @Test
    void ac7TheDatabaseRefusesAnUnlinkedOrExcessRefundRowAndASettlementWithoutItsRow() {
        String id = submitted(owner);
        Map<String, Object> charge = jdbc.queryForMap("select * from payment where id = ?", refund(id).get("payment_id"));
        String insert = "insert into payment (id, business_id, provider, provider_payment_ref, amount_minor, currency, kind, status, occurred_at, verified_at, verification, "
                + "refund_of_payment_id) values (?, ?, ?, ?, ?, ?, 'REFUND', 'SUCCEEDED', now(), now(), 'SIGNED_WEBHOOK+API_FETCH', ?)";

        assertThatThrownBy(() -> jdbc.update(insert, UUID.randomUUID().toString(), owner.businessId(), PROVIDER, "r_unlinked", 10L, "ETB", null))
                .hasMessageContaining("ck_payment_refund_link");
        assertThatThrownBy(() -> jdbc.update(insert, UUID.randomUUID().toString(), owner.businessId(), PROVIDER, "r_excess", ET_AMOUNT + 1, "ETB", charge.get("id")))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("payment_refund_ceiling");
        assertThatThrownBy(() -> jdbc.update(insert, UUID.randomUUID().toString(), owner.businessId(), PROVIDER, "r_currency", 10L, "USD", charge.get("id")))
                .hasMessageContaining("payment_refund_guard");
        jdbc.update(insert, UUID.randomUUID().toString(), owner.businessId(), PROVIDER, "r_part_1", ET_AMOUNT - 1, "ETB", charge.get("id"));
        assertThatThrownBy(() -> jdbc.update(insert, UUID.randomUUID().toString(), owner.businessId(), PROVIDER, "r_part_2", 2L, "ETB", charge.get("id")))
                .as("cumulative").hasMessageContaining("payment_refund_ceiling");

        assertThatThrownBy(() -> new TransactionTemplate(transactions).executeWithoutResult(s ->
                jdbc.update("update refund_request set status = 'SUCCEEDED' where id = ?", id))).hasMessageContaining("refund_request_settled_evidence");
        assertThat(refund(id).get("status")).isEqualTo("SUBMITTED");
    }

    @Test
    void ac7ASettlementBeyondTheChargeIsRefusedAndRaisedNeverWritten() {
        String id = submitted(owner);
        String ref = refundRef(id);
        Map<String, Object> charge = jdbc.queryForMap("select * from payment where id = ?", refund(id).get("payment_id"));
        // an earlier verified refund of the same charge already returned part of it
        jdbc.update("insert into payment (id, business_id, provider, provider_payment_ref, amount_minor, currency, kind, status, occurred_at, verified_at, verification, "
                + "refund_of_payment_id) values (?, ?, ?, 'r_earlier', 1, 'ETB', 'REFUND', 'SUCCEEDED', now(), now(), 'SIGNED_WEBHOOK+API_FETCH', ?)",
                UUID.randomUUID().toString(), owner.businessId(), PROVIDER, charge.get("id"));
        fakeEt.refundOutcome(ref, ProviderRefundStatus.SUCCEEDED);

        assertThat(process(refundEvent(ref, null))).isEqualTo(PaymentOutcomeService.Result.QUARANTINED);

        assertThat(refund(id).get("status")).isEqualTo("SUBMITTED");
        assertThat(count("select count(*) from payment where provider_payment_ref = ?", ref)).isZero();
        assertThat(exceptionFor(id).get("status")).isEqualTo("AUTO_HANDLING");
        assertThat(discrepancies(id)).isEqualTo(1);
    }

    // ---- S-G: an exception already with an operator ----

    /** Handed back after an uncertain outcome (R4-13 B4): UNKNOWN with its exception OPEN. */
    private String handedBack(Tenant t) {
        fakeEt.script(FakeProviderClient.Script.TIMEOUT_AFTER_ACCEPT);
        String id = lateRefund(t);
        assertThatThrownBy(() -> refunds.execute(id)).isInstanceOf(TransientJobException.class);
        fakeEt.script(FakeProviderClient.Script.LOOKUP_LAG).laggedLookups(100);
        clock.setOffset(Duration.ofHours(25));
        assertThat(refunds.execute(id)).isEqualTo(Outcome.HANDED_BACK);
        fakeEt.script(FakeProviderClient.Script.SUCCESS);
        return id;
    }

    @Test
    void sgALaterVerifiedSuccessSettlesButNeverChangesAnOperatorsException() {
        String id = handedBack(owner);
        String ref = "fake_refund_1"; // the refund the timed-out submission made
        fakeEt.refundOutcome(ref, ProviderRefundStatus.SUCCEEDED);
        Map<String, Object> before = exceptionFor(id);

        assertThat(process(refundEvent(ref, id))).isEqualTo(PaymentOutcomeService.Result.PROCESSED);

        assertThat(refund(id).get("status")).isEqualTo("SUCCEEDED");
        assertThat(refundRows(id)).isEqualTo(1);
        Map<String, Object> after = exceptionFor(id);
        assertThat(after.get("status")).isEqualTo("OPEN");
        assertThat(after.get("row_version")).isEqualTo(before.get("row_version"));
        assertThat(obligations.of((String) after.get("id")).allowedRefundReasons()).as("D-4 then offers it").contains("REFUNDED_BY_AGAFARI");
        assertThat(discrepancies(id)).isZero();
    }

    @Test
    void sgASuccessAfterTheOperatorRefundedExternallyIsAPossibleDoubleRefund() {
        String id = handedBack(owner);
        Map<String, Object> x = exceptionFor(id);
        jdbc.update("update billing_exception set status = 'RESOLVED', resolution = 'FUNDS_HANDLED_EXTERNALLY', resolution_note = 'refunded by hand', resolved_by = ?, "
                + "resolved_at = now(), row_version = row_version + 1 where id = ?", admin.getId(), x.get("id"));
        fakeEt.refundOutcome("fake_refund_1", ProviderRefundStatus.SUCCEEDED);

        assertThat(process(refundEvent("fake_refund_1", id))).isEqualTo(PaymentOutcomeService.Result.PROCESSED);

        assertThat(refund(id).get("status")).isEqualTo("SUCCEEDED");
        assertThat(refundRows(id)).isEqualTo(1);
        assertThat(exceptionFor(id)).containsEntry("status", "RESOLVED").containsEntry("resolution", "FUNDS_HANDLED_EXTERNALLY");
        assertThat(discrepancies(id)).isEqualTo(1);
    }

    @Test
    void shAProviderRefundForADefinitelyRejectedRequestIsADiscrepancy() {
        String id = lateRefund(owner);
        fakeEt.script(FakeProviderClient.Script.DECLINE);
        assertThat(refunds.execute(id)).isEqualTo(Outcome.FAILED_DEFINITE);
        fakeEt.script(FakeProviderClient.Script.SUCCESS);
        fakeEt.refundOutcome(answer(id, "fake_refund_7", ProviderRefundStatus.SUCCEEDED, new Money(ET_AMOUNT, Currency.ETB), chargeRef(id), id));

        assertThat(process(refundEvent("fake_refund_7", id))).isEqualTo(PaymentOutcomeService.Result.QUARANTINED);

        assertUnsettled(id, "FAILED_DEFINITE");
        assertThat(discrepancies(id)).isEqualTo(1);
    }

    @Test
    void shASettledRefundTheProviderLaterReportsFailedIsADiscrepancyAndTheLedgerIsKept() {
        String id = submitted(owner);
        String ref = refundRef(id);
        fakeEt.refundOutcome(ref, ProviderRefundStatus.SUCCEEDED);
        process(refundEvent(ref, null));
        fakeEt.refundOutcome(ref, ProviderRefundStatus.FAILED);

        assertThat(process(refundEvent(ref, null))).isEqualTo(PaymentOutcomeService.Result.QUARANTINED);

        assertThat(refund(id).get("status")).isEqualTo("SUCCEEDED");
        assertThat(refundRows(id)).isEqualTo(1);
        assertThat(discrepancies(id)).isEqualTo(1);
    }

    // ---- S-F: the sweep ----

    @Test
    void sfTheSweepSettlesWithTheReconciliationLabelAndNeverSubmits() {
        String id = submitted(owner);
        String waiting = lateRefund(data.tenant("refund-sweep-requested"));
        String ref = refundRef(id);
        fakeEt.refundOutcome(ref, ProviderRefundStatus.SUCCEEDED);
        int submits = fakeEt.refundSubmitCalls();

        RefundSettlementService.SweepResult result = settlement.sweep(clock.now().plusSeconds(1));

        assertThat(result.settled()).isEqualTo(1);
        assertThat(jdbc.queryForObject("select verification from payment where provider_payment_ref = ? and kind = 'REFUND'", String.class, ref))
                .isEqualTo(PaymentOutcomeService.RECONCILIATION_VERIFICATION);
        assertThat(fakeEt.refundSubmitCalls()).as("the sweep never submits").isEqualTo(submits);
        assertThat(refund(waiting).get("status")).isEqualTo("REQUESTED");
    }

    @Test
    void sfWithTheMarketsBillingOffTheSweepDoesNothing() {
        String id = submitted(owner);
        fakeEt.refundOutcome(refundRef(id), ProviderRefundStatus.SUCCEEDED);
        outcomes.setBillingEnabled(Market.ET, false);

        assertThat(settlement.sweep(clock.now().plusSeconds(1)).checked()).isZero();

        assertThat(fakeEt.verifyRefundCalls()).isZero();
        assertUnsettled(id, "SUBMITTED");
    }

    @Test
    void settlementRefusesToRunInsideATransaction() {
        String id = submitted(owner);

        assertThatThrownBy(() -> new TransactionTemplate(transactions).executeWithoutResult(s -> settlement.sweep(clock.now().plusSeconds(1))))
                .isInstanceOf(com.agafari.com.jobs.ProviderCallInTransactionException.class);
        assertUnsettled(id, "SUBMITTED");
    }
}

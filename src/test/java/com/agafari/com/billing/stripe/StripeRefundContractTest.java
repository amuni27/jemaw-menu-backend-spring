package com.agafari.com.billing.stripe;

import com.agafari.com.billing.Currency;
import com.agafari.com.billing.Money;
import com.agafari.com.billing.port.ProviderCapabilities;
import com.agafari.com.billing.port.ProviderRefund;
import com.agafari.com.billing.port.ProviderRejectedException;
import com.agafari.com.billing.port.ProviderTimeoutException;
import com.agafari.com.billing.port.RefundSubmission;
import com.agafari.com.billing.stripe.StripeFixtures.Paid;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * AGF SUB-R5-05 (PO R5-05-A/B): Stripe refund submission and lookup against the real SDK over a stubbed HTTP layer.
 * <b>The fixtures are SYNTHETIC</b> ({@link StripeFixtures#SYNTHETIC}): shaped after Stripe's API reference, <b>not
 * authentic Stripe test-mode responses</b>. A separate authentic test-mode refund validation is required before production
 * readiness. No network call; no refund is ever executed.
 *
 * <p>Before any refund is created the adapter proves, from Stripe's current objects: the account (gate 8), test mode, the
 * original invoice, its single PaymentIntent and charge, the captured amount and currency, a refundable balance of the whole
 * amount (nothing refunded or disputed), and the request's own key and metadata. Settlement is out of scope: a submission
 * is never success.
 */
class StripeRefundContractTest {

    private static final String KEY = "sk_" + "test_" + "SyntheticR505Unit000000000001";
    private static final String WEBHOOK = "whsec_" + "SyntheticR505Unit000000000002";
    private static final String REQUEST = "11111111-2222-3333-4444-555555555555";
    private static final Money AMOUNT = new Money(2500, Currency.USD);

    private final StripeStub stub = new StripeStub();
    private StripeProviderClient client;

    @BeforeEach
    void setUp() {
        stub.reset();
        StripeCredentials credentials = StripeCredentials.fromEnvironment(Map.of(StripeCredentials.ENV_SECRET_KEY, KEY, StripeCredentials.ENV_WEBHOOK_SECRET, WEBHOOK)::get);
        client = new StripeProviderClient(credentials, new StripeSettings(null, null, null), StripeStub.ACCOUNT, stub, Clock.systemUTC());
    }

    private Paid paid() {
        Instant start = Instant.now().minus(1, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS);
        Paid p = new Paid("chk-1", "biz-1", StripeFixtures.id("cs"), "price_synthetic_m4", 2500, start, start.plusSeconds(20));
        StripeFixtures.register(stub, p);
        return p;
    }

    private RefundSubmission submit(Paid p) {
        return client.submitRefund(p.invoiceRef, AMOUNT, "refund:" + REQUEST, Map.of("refund_request_id", REQUEST));
    }

    private int posts() {
        return stub.calls("POST", "/v1/refunds").size();
    }

    // ---- capabilities ----

    @Test
    void stripeNowDeclaresIdempotentRefundsAndLookupWithItsDocumented24HourWindow() {
        assertThat(client.capabilities()).isEqualTo(new ProviderCapabilities(true, true, true, Duration.ofHours(24), true, true));
    }

    // ---- submission ----

    @Test
    void aQualifyingPaymentIsRefundedInFullThroughItsPaymentIntentWithTheRequestsKeyAndMetadata() {
        Paid p = paid();
        RefundSubmission s = submit(p);

        assertThat(s.providerRefundRef()).startsWith("re_").isEqualTo(p.refunds.get(0).get("id"));
        assertThat(stub.calls("POST", "/v1/refunds")).singleElement().satisfies(c -> {
            assertThat(c.idempotencyKey()).isEqualTo("refund:" + REQUEST);
            assertThat(c.params()).containsEntry("payment_intent", p.paymentIntentRef).containsEntry("amount", 2500L).containsEntry("metadata", Map.of("refund_request_id", REQUEST));
            assertThat(c.params()).doesNotContainKeys("charge", "reverse_transfer", "refund_application_fee");
        });
        assertThat(stub.calls("GET", "/v1/account")).as("gate 8 before the first Stripe call").hasSize(1);
        assertThat(stub.calls("GET", "/v1/invoices/" + p.invoiceRef)).as("the original invoice is re-fetched").isNotEmpty();
        assertThat(stub.calls("GET", "/v1/payment_intents/" + p.paymentIntentRef)).as("the captured charge is re-fetched").isNotEmpty();
    }

    @Test
    void mt04ATimeoutThenASameKeyRetryReturnsTheSameRefundAndNeverASecondOne() {
        Paid p = paid();
        StripeFixtures.registerRefunds(stub, p);
        stub.on("POST", "/v1/refunds", c -> {
            // Stripe created the refund, but the answer was lost
            p.refundsByKey.computeIfAbsent(c.idempotencyKey(), k -> {
                Map<String, Object> r = p.refund(REQUEST, 2500, "pending");
                p.refunded(r);
                return r;
            });
            return StripeStub.timeout();
        });
        assertThatThrownBy(() -> submit(p)).isInstanceOf(ProviderTimeoutException.class);
        String created = (String) p.refunds.get(0).get("id");

        RefundSubmission retry = submit(p); // the core retries only with the same key, inside the window (BD-22)

        assertThat(retry.providerRefundRef()).as("the same refund").isEqualTo(created);
        assertThat(p.refunds).as("never a second refund").hasSize(1);
        assertThat(posts()).as("our refund is found before anything is resubmitted").isEqualTo(1);
    }

    @Test
    void aSameKeyReplayByStripeIsAcceptedAsTheSameRefund() {
        Paid p = paid();
        RefundSubmission first = submit(p);
        p.refunds.clear(); // Stripe's list is eventually consistent: only the idempotent replay answers
        p.charge().put("refunded", false);
        p.charge().put("amount_refunded", 0);

        assertThat(submit(p).providerRefundRef()).isEqualTo(first.providerRefundRef());
        assertThat(stub.calls("POST", "/v1/refunds")).hasSize(2).allSatisfy(c -> assertThat(c.idempotencyKey()).isEqualTo("refund:" + REQUEST));
    }

    private void assertRefusedBeforeAnyRefund(String label, Consumer<Paid> change) {
        stub.reset();
        Paid p = paid();
        change.accept(p);
        assertThatThrownBy(() -> submit(p)).as(label).isInstanceOf(ProviderRejectedException.class);
        assertThat(posts()).as(label + ": no refund is created").isZero();
    }

    @Test
    void everyMandatoryRefundFactIsProvenFromStripeBeforeARefundIsCreated() {
        assertRefusedBeforeAnyRefund("live-mode invoice", p -> p.invoice.put("livemode", true));
        assertRefusedBeforeAnyRefund("another invoice", p -> p.invoice.put("id", "in_someone_else0001"));
        assertRefusedBeforeAnyRefund("invoice not paid", p -> p.invoice.put("status", "open"));
        assertRefusedBeforeAnyRefund("another amount", p -> { p.invoice.put("total", 3000); p.invoice.put("amount_paid", 3000); });
        assertRefusedBeforeAnyRefund("another currency", p -> p.paymentIntent.put("currency", "eur"));
        assertRefusedBeforeAnyRefund("not captured", p -> p.charge().put("captured", false));
        assertRefusedBeforeAnyRefund("charge failed", p -> p.charge().put("status", "failed"));
        assertRefusedBeforeAnyRefund("not a card", p -> p.charge().put("payment_method_details", Map.of("type", "us_bank_account")));
        assertRefusedBeforeAnyRefund("live-mode charge", p -> p.paymentIntent.put("livemode", true));
        assertRefusedBeforeAnyRefund("already refunded", p -> { p.charge().put("refunded", true); p.charge().put("amount_refunded", 2500); });
        assertRefusedBeforeAnyRefund("partly refunded", p -> p.charge().put("amount_refunded", 1));
        assertRefusedBeforeAnyRefund("disputed", p -> p.charge().put("disputed", true));
        assertRefusedBeforeAnyRefund("two paid records", p -> p.paymentRecords().add(new java.util.LinkedHashMap<>(p.paymentRecords().get(0))));
        assertRefusedBeforeAnyRefund("a refund someone else made", p -> p.refunded(p.refund(null, 2500, "succeeded")));
    }

    @Test
    void theAccountIsVerifiedFirstAndAMismatchRefusesTheRefund() {
        Paid p = paid();
        stub.on("GET", "/v1/account", c -> StripeStub.account("acct_SomeoneElse000001"));
        assertThatThrownBy(() -> submit(p)).isInstanceOf(ProviderRejectedException.class);
        assertThat(posts()).isZero();
        assertThat(stub.calls("GET", "/v1/invoices/" + p.invoiceRef)).as("nothing else reaches Stripe unverified").isEmpty();
    }

    @Test
    void theRequestMustCarryItsOwnKeyAndMetadata() {
        Paid p = paid();
        assertThatThrownBy(() -> client.submitRefund(p.invoiceRef, AMOUNT, "refund:other", Map.of("refund_request_id", REQUEST))).isInstanceOf(ProviderRejectedException.class);
        assertThatThrownBy(() -> client.submitRefund(p.invoiceRef, AMOUNT, "refund:" + REQUEST, Map.of())).isInstanceOf(ProviderRejectedException.class);
        assertThatThrownBy(() -> client.submitRefund(p.invoiceRef, AMOUNT, "refund:" + REQUEST, Map.of("refund_request_id", REQUEST, "x", "y"))).isInstanceOf(ProviderRejectedException.class);
        assertThatThrownBy(() -> client.submitRefund(p.paymentIntentRef, AMOUNT, "refund:" + REQUEST, Map.of("refund_request_id", REQUEST))).as("a payment is refunded by its invoice")
                .isInstanceOf(ProviderRejectedException.class);
        assertThat(stub.calls()).as("refused locally, before any Stripe call").isEmpty();
    }

    @Test
    void stripesAnswerMustBeOurRefundOrTheOutcomeIsUncertainNeverSuccess() {
        Paid p = paid();
        stub.on("POST", "/v1/refunds", c -> StripeStub.ok(StripeFixtures.json(p.refund(REQUEST, 100, "succeeded"))));
        assertThatThrownBy(() -> submit(p)).as("another amount").isNotInstanceOf(ProviderRejectedException.class).isInstanceOf(IllegalStateException.class);

        stub.on("POST", "/v1/refunds", c -> {
            Map<String, Object> r = p.refund(REQUEST, 2500, "succeeded");
            r.put("payment_intent", "pi_someone_else0001");
            return StripeStub.ok(StripeFixtures.json(r));
        });
        assertThatThrownBy(() -> submit(p)).as("another PaymentIntent").isInstanceOf(IllegalStateException.class);

        stub.on("POST", "/v1/refunds", c -> StripeStub.ok(StripeFixtures.json(p.refund("another-request", 2500, "succeeded"))));
        assertThatThrownBy(() -> submit(p)).as("another request's metadata").isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aRefundStripeReportsFailedIsADefiniteRefusal() {
        Paid p = paid();
        stub.on("POST", "/v1/refunds", c -> StripeStub.ok(StripeFixtures.json(p.refund(REQUEST, 2500, "failed"))));
        assertThatThrownBy(() -> submit(p)).isInstanceOf(ProviderRejectedException.class);
    }

    @Test
    void aTimeoutOrServerErrorIsUncertainAndARefusalIsDefinite() {
        Paid p = paid();
        stub.on("POST", "/v1/refunds", c -> StripeStub.timeout());
        assertThatThrownBy(() -> submit(p)).isInstanceOf(ProviderTimeoutException.class);
        stub.on("POST", "/v1/refunds", c -> StripeStub.error(500, "api_error", "server_error"));
        assertThatThrownBy(() -> submit(p)).isInstanceOf(ProviderTimeoutException.class);
        stub.on("POST", "/v1/refunds", c -> StripeStub.error(400, "invalid_request_error", "charge_already_refunded"));
        assertThatThrownBy(() -> submit(p)).isInstanceOf(ProviderRejectedException.class);
    }

    // ---- lookup (presence only: nothing found proves nothing) ----

    @Test
    void lookupFindsOnlyThisRequestsRefund() {
        Paid p = paid();
        assertThat(client.findRefund(p.invoiceRef, REQUEST)).as("nothing yet").isEmpty();
        p.refunded(p.refund(null, 1000, "succeeded")); // someone else's refund isn't ours
        p.refunded(p.refund("another-request", 1500, "succeeded"));
        assertThat(client.findRefund(p.invoiceRef, REQUEST)).isEmpty();
        Map<String, Object> ours = p.refund(REQUEST, 2500, "pending");
        p.refunds.add(ours);
        assertThat(client.findRefund(p.invoiceRef, REQUEST)).map(ProviderRefund::providerRefundRef).contains((String) ours.get("id"));
        assertThat(stub.calls("GET", "/v1/refunds")).allSatisfy(c -> assertThat(c.params()).containsEntry("payment_intent", p.paymentIntentRef));
        assertThat(posts()).as("a lookup never submits").isZero();
    }

    @Test
    void anAmbiguousOrIncompleteLookupIsUncertainNeverEmpty() {
        Paid p = paid();
        p.refunds.add(p.refund(REQUEST, 2500, "pending"));
        p.refunds.add(p.refund(REQUEST, 2500, "pending"));
        assertThatThrownBy(() -> client.findRefund(p.invoiceRef, REQUEST)).as("two refunds for one request").isInstanceOf(IllegalStateException.class);

        p.refunds.clear();
        stub.on("GET", "/v1/refunds", c -> {
            Map<String, Object> page = StripeFixtures.list(new java.util.ArrayList<>());
            page.put("has_more", true);
            return StripeStub.ok(StripeFixtures.json(page));
        });
        assertThatThrownBy(() -> client.findRefund(p.invoiceRef, REQUEST)).as("more refunds than one page").isInstanceOf(IllegalStateException.class);

        StripeFixtures.registerRefunds(stub, p);
        p.paymentRecords().clear();
        assertThatThrownBy(() -> client.findRefund(p.invoiceRef, REQUEST)).as("no PaymentIntent to look under").isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aLookupRefusesLiveModeAndAnotherAccountAndATimeoutIsUncertain() {
        Paid p = paid();
        p.invoice.put("livemode", true);
        assertThatThrownBy(() -> client.findRefund(p.invoiceRef, REQUEST)).isInstanceOf(ProviderRejectedException.class);
        p.invoice.put("livemode", false);
        stub.on("GET", "/v1/refunds", c -> StripeStub.timeout());
        assertThatThrownBy(() -> client.findRefund(p.invoiceRef, REQUEST)).isInstanceOf(ProviderTimeoutException.class);
    }

    @Test
    void aFoundRefundThatFailedIsNeverReportedAsPresent() {
        Paid p = paid();
        p.refunds.add(p.refund(REQUEST, 2500, "failed"));
        assertThatThrownBy(() -> client.findRefund(p.invoiceRef, REQUEST)).isInstanceOf(IllegalStateException.class).hasMessageContaining("failed");
    }

    // ---- AGF SUB-R5-07 (S-B, S-C): the refund re-fetch behind settlement (SYNTHETIC fixtures) ----

    /** A refund Stripe holds for this payment, served by {@code GET /v1/refunds/<id>}. */
    private Map<String, Object> held(Paid p, String status) {
        Map<String, Object> refund = p.refund(REQUEST, 2500, status);
        p.refunded(refund);
        stub.on("GET", "/v1/refunds/" + refund.get("id"), c -> StripeStub.ok(StripeFixtures.json(refund)));
        return refund;
    }

    @Test
    void aSucceededRefundOfTheInvoicesPaymentIntentIsVerifiedWithItsFacts() {
        Paid p = paid();
        String id = (String) held(p, "succeeded").get("id");

        var v = client.verifyRefund(id, p.invoiceRef);

        assertThat(v.providerRefundRef()).isEqualTo(id);
        assertThat(v.providerPaymentRef()).isEqualTo(p.invoiceRef);
        assertThat(v.status()).isEqualTo(com.agafari.com.billing.port.ProviderRefundStatus.SUCCEEDED);
        assertThat(v.amount()).isEqualTo(AMOUNT);
        assertThat(v.refundRequestId()).isEqualTo(REQUEST);
        assertThat(v.refundedAt()).isNotNull();
        assertThat(posts()).as("a re-fetch never submits").isZero();
        assertThat(stub.calls().stream().map(StripeStub.Call::path).toList()).as("gate 8 first").first().isEqualTo("/v1/account");
    }

    @Test
    void stripeStatusesMapToSucceededFailedOrPendingAndAnyOtherIsUncertain() {
        Map<String, com.agafari.com.billing.port.ProviderRefundStatus> expected = Map.of("succeeded", com.agafari.com.billing.port.ProviderRefundStatus.SUCCEEDED,
                "failed", com.agafari.com.billing.port.ProviderRefundStatus.FAILED, "canceled", com.agafari.com.billing.port.ProviderRefundStatus.FAILED,
                "pending", com.agafari.com.billing.port.ProviderRefundStatus.PENDING, "requires_action", com.agafari.com.billing.port.ProviderRefundStatus.PENDING);
        expected.forEach((status, mapped) -> {
            Paid p = paid();
            assertThat(client.verifyRefund((String) held(p, status).get("id"), p.invoiceRef).status()).as(status).isEqualTo(mapped);
        });
        Paid p = paid();
        String odd = (String) held(p, "reversed_by_magic").get("id");
        assertThatThrownBy(() -> client.verifyRefund(odd, p.invoiceRef)).as("never guessed").isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aRefundOfAnotherPaymentIntentIsRefusedNeverReportedAsThisPaymentsRefund() {
        Paid p = paid();
        Map<String, Object> refund = held(p, "succeeded");
        refund.put("payment_intent", "pi_synthetic_someone_else");

        assertThatThrownBy(() -> client.verifyRefund((String) refund.get("id"), p.invoiceRef)).isInstanceOf(ProviderRejectedException.class);
    }

    @Test
    void aReFetchRefusesLiveModeForeignReferencesAndAnotherRefundAndATimeoutDecidesNothing() {
        Paid p = paid();
        Map<String, Object> refund = held(p, "succeeded");
        String id = (String) refund.get("id");

        assertThatThrownBy(() -> client.verifyRefund("ch_synthetic", p.invoiceRef)).as("not a refund").isInstanceOf(ProviderRejectedException.class);
        assertThatThrownBy(() -> client.verifyRefund(id, "pi_synthetic")).as("a Stripe payment is recorded by its invoice").isInstanceOf(ProviderRejectedException.class);
        assertThat(stub.calls()).as("refused before any Stripe call").isEmpty();
        p.invoice.put("livemode", true);
        assertThatThrownBy(() -> client.verifyRefund(id, p.invoiceRef)).isInstanceOf(ProviderRejectedException.class);
        p.invoice.put("livemode", false);
        refund.put("id", "re_synthetic_another");
        assertThatThrownBy(() -> client.verifyRefund(id, p.invoiceRef)).isInstanceOf(IllegalStateException.class);
        stub.on("GET", "/v1/refunds/" + id, c -> StripeStub.timeout());
        assertThatThrownBy(() -> client.verifyRefund(id, p.invoiceRef)).isInstanceOf(ProviderTimeoutException.class);
    }

    @Test
    void aRefundEventNamesOnlyTheRefundToReFetchAndChargeRefundedNamesNothing() {
        Paid p = paid();
        Map<String, Object> refund = p.refund(REQUEST, 2500, "succeeded");
        var verifier = client.signatureVerifier();

        for (String type : java.util.List.of("refund.created", "refund.updated", "refund.failed")) {
            var trigger = verifier.refundTrigger(StripeFixtures.event(type, refund).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            assertThat(trigger).as(type).contains(new com.agafari.com.billing.port.RefundTrigger((String) refund.get("id"), REQUEST));
        }
        assertThat(verifier.refundTrigger(StripeFixtures.event("charge.refunded", Map.of("id", "ch_synthetic", "object", "charge")).getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .isEmpty();
        assertThat(verifier.paymentReference(StripeFixtures.event("refund.updated", refund).getBytes(java.nio.charset.StandardCharsets.UTF_8))).as("never a payment").isEmpty();
    }
}

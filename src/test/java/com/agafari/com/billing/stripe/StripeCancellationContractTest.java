package com.agafari.com.billing.stripe;

import com.agafari.com.billing.port.ProviderCancellation;
import com.agafari.com.billing.port.ProviderRejectedException;
import com.agafari.com.billing.port.ProviderSubscriptionState;
import com.agafari.com.billing.port.ProviderTimeoutException;
import com.agafari.com.billing.stripe.StripeFixtures.Paid;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * AGF SUB-R5-04-A (PO B5): Stripe {@code cancel_at_period_end} through the real SDK over a stubbed HTTP layer. <b>The
 * subscription objects are SYNTHETIC</b> ({@link StripeFixtures#SYNTHETIC}), shaped after Stripe's API reference: not captured
 * sandbox responses. No network call. The change only sets the scheduled end: no proration, invoice, charge or refund.
 */
class StripeCancellationContractTest {

    private static final String KEY = "sk_" + "test_" + "SyntheticR504Unit000000000001";
    private static final String WEBHOOK = "whsec_" + "SyntheticR504Unit000000000002";

    private final StripeStub stub = new StripeStub();
    private StripeProviderClient client;
    private Paid p;

    @BeforeEach
    void setUp() {
        stub.reset();
        StripeCredentials credentials = StripeCredentials.fromEnvironment(Map.of(StripeCredentials.ENV_SECRET_KEY, KEY, StripeCredentials.ENV_WEBHOOK_SECRET, WEBHOOK)::get);
        client = new StripeProviderClient(credentials, new StripeSettings(null, null, null), StripeStub.ACCOUNT, stub, Clock.systemUTC());
        Instant start = Instant.now().minus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        p = new Paid("chk-1", "biz-1", StripeFixtures.id("cs"), "price_synthetic_m4", 2500, start, start.plusSeconds(20));
        StripeFixtures.register(stub, p);
        stub.on("POST", "/v1/subscriptions/" + p.subscriptionRef, c -> {
            boolean cancel = Boolean.TRUE.equals(c.params().get("cancel_at_period_end"));
            p.subscription.put("cancel_at_period_end", cancel);
            p.subscription.put("cancel_at", cancel ? p.periodEnd : null);
            return StripeStub.ok(StripeFixtures.json(p.subscription));
        });
    }

    @Test
    void theReFetchReportsTheScheduledEndAndThePaidThroughEndFromTheItems() {
        ProviderCancellation state = client.periodEndCancellation(p.subscriptionRef);

        assertThat(state).isEqualTo(new ProviderCancellation(p.subscriptionRef, p.customerRef, ProviderSubscriptionState.Status.ACTIVE, false, null,
                Instant.ofEpochSecond(p.periodEnd), false));
        assertThat(stub.calls()).extracting(c -> c.method() + " " + c.path()).containsExactly("GET /v1/account", "GET /v1/subscriptions/" + p.subscriptionRef);
    }

    @Test
    void cancellingSetsOnlyTheScheduledEndWithNoProrationAndTheCallersKey() {
        ProviderCancellation after = client.setCancelAtPeriodEnd(p.subscriptionRef, true, "cancel-at-period-end:r1:true");

        assertThat(after.cancelAtPeriodEnd()).isTrue();
        assertThat(after.cancelAt()).isEqualTo(Instant.ofEpochSecond(p.periodEnd));
        assertThat(stub.calls("POST", "/v1/subscriptions/" + p.subscriptionRef)).singleElement().satisfies(c -> {
            assertThat(c.idempotencyKey()).isEqualTo("cancel-at-period-end:r1:true");
            assertThat(c.params()).containsOnlyKeys("cancel_at_period_end", "proration_behavior")
                    .containsEntry("cancel_at_period_end", true).containsEntry("proration_behavior", "none");
        });
        assertThat(stub.calls()).as("nothing is invoiced, charged, cancelled now or refunded").noneMatch(c -> c.path().startsWith("/v1/refunds") || c.path().startsWith("/v1/invoices")
                || "DELETE".equals(c.method()));
    }

    @Test
    void resumingClearsIt() {
        client.setCancelAtPeriodEnd(p.subscriptionRef, true, "k1");
        ProviderCancellation after = client.setCancelAtPeriodEnd(p.subscriptionRef, false, "k2");

        assertThat(after.cancelAtPeriodEnd()).isFalse();
        assertThat(after.cancelAt()).isNull();
        assertThat(stub.calls("POST", "/v1/subscriptions/" + p.subscriptionRef).get(1).params()).containsEntry("cancel_at_period_end", false);
    }

    @Test
    void anAnswerThatDoesNotShowTheRequestedStateIsRefused() {
        stub.on("POST", "/v1/subscriptions/" + p.subscriptionRef, c -> StripeStub.ok(StripeFixtures.json(p.subscription))); // unchanged
        assertThatThrownBy(() -> client.setCancelAtPeriodEnd(p.subscriptionRef, true, "k")).isInstanceOf(ProviderRejectedException.class);
    }

    @Test
    void anotherSubscriptionInTheAnswerIsRefused() {
        stub.on("GET", "/v1/subscriptions/" + p.subscriptionRef, c -> {
            Map<String, Object> other = new java.util.LinkedHashMap<>(p.subscription);
            other.put("id", "sub_synthetic_other");
            return StripeStub.ok(StripeFixtures.json(other));
        });
        assertThatThrownBy(() -> client.periodEndCancellation(p.subscriptionRef)).isInstanceOf(ProviderRejectedException.class);
    }

    @Test
    void aDatedCancellationSetElsewhereIsVisible() {
        p.subscription.put("cancel_at", p.periodEnd - 86_400);
        assertThat(client.periodEndCancellation(p.subscriptionRef).datedCancellation()).isTrue();
    }

    @Test
    void aTimeoutOrRateLimitIsUncertainNeverDone() {
        stub.on("POST", "/v1/subscriptions/" + p.subscriptionRef, c -> StripeStub.timeout());
        assertThatThrownBy(() -> client.setCancelAtPeriodEnd(p.subscriptionRef, true, "k")).isInstanceOf(ProviderTimeoutException.class);
        stub.on("POST", "/v1/subscriptions/" + p.subscriptionRef, c -> StripeStub.error(429, "rate_limit_error", "rate_limit"));
        assertThatThrownBy(() -> client.setCancelAtPeriodEnd(p.subscriptionRef, true, "k")).isInstanceOf(ProviderTimeoutException.class);
    }

    @Test
    void localChecksAndTheAccountCheckComeBeforeAnyChange() {
        assertThatThrownBy(() -> client.setCancelAtPeriodEnd("cus_synthetic", true, "k")).isInstanceOf(ProviderRejectedException.class);
        assertThatThrownBy(() -> client.setCancelAtPeriodEnd(p.subscriptionRef, true, " ")).isInstanceOf(ProviderRejectedException.class);
        assertThat(stub.calls()).isEmpty();

        stub.on("GET", "/v1/account", c -> StripeStub.account("acct_" + "SyntheticOther000001"));
        assertThatThrownBy(() -> client.setCancelAtPeriodEnd(p.subscriptionRef, true, "k")).isInstanceOf(ProviderRejectedException.class);
        assertThat(stub.calls("POST", "/v1/subscriptions/" + p.subscriptionRef)).isEmpty();
    }
}

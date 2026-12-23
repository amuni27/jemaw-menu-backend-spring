package com.agafari.com.billing.stripe;

import com.agafari.com.billing.port.ListingIncompleteException;
import com.agafari.com.billing.port.ProviderRecord;
import com.agafari.com.billing.port.ProviderRejectedException;
import com.agafari.com.billing.port.ProviderTimeoutException;
import com.agafari.com.billing.port.RecordType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * AGF SUB-R5-06 (PO option A): Stripe payment discovery from {@code invoice.paid} events, against the real SDK over a stubbed
 * HTTP layer. <b>The listings are SYNTHETIC</b> ({@link StripeFixtures#SYNTHETIC}), shaped after Stripe's API reference: not
 * captured sandbox responses. The authentic event-listing capture is required before production readiness. No network call.
 *
 * <p>The listing is discovery only: it reads each event's invoice id, never re-fetches or trusts anything else, and reports a
 * listing it couldn't finish as incomplete, never as complete.
 */
class StripeListingContractTest {

    private static final String KEY = "sk_" + "test_" + "SyntheticR506Unit000000000001";
    private static final String WEBHOOK = "whsec_" + "SyntheticR506Unit000000000002";
    private static final Instant NOW = Instant.parse("2026-12-03T12:00:00Z");
    private static final Instant SINCE = NOW.minus(3, ChronoUnit.DAYS);

    private final StripeStub stub = new StripeStub();
    private StripeProviderClient client;

    @BeforeEach
    void setUp() {
        stub.reset();
        StripeCredentials credentials = StripeCredentials.fromEnvironment(Map.of(StripeCredentials.ENV_SECRET_KEY, KEY, StripeCredentials.ENV_WEBHOOK_SECRET, WEBHOOK)::get);
        client = new StripeProviderClient(credentials, new StripeSettings(null, null, null), StripeStub.ACCOUNT, stub, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private List<ProviderRecord> list() {
        return client.listSince(SINCE, RecordType.PAYMENT);
    }

    private void onePage(List<Map<String, Object>> events) {
        stub.on("GET", "/v1/events", c -> StripeStub.ok(StripeFixtures.eventPage(events, false)));
    }

    private static List<String> refs(List<ProviderRecord> records) {
        return records.stream().map(ProviderRecord::providerRef).toList();
    }

    /** Pages of {@code size} events each, the last with has_more as given; pages follow starting_after. */
    private List<List<Map<String, Object>>> pages(int pages, int size, boolean lastHasMore) {
        List<List<Map<String, Object>>> all = new ArrayList<>();
        for (int p = 0; p < pages; p++) {
            List<Map<String, Object>> page = new ArrayList<>();
            for (int i = 0; i < size; i++) page.add(StripeFixtures.paidEvent("in_synthetic_p" + p + "_" + i, "subscription_cycle", NOW.minusSeconds(p * 1000L + i)));
            all.add(page);
        }
        stub.on("GET", "/v1/events", c -> {
            Object after = c.params().get("starting_after");
            int index = 0;
            if (after != null) {
                for (int p = 0; p < all.size(); p++) if (all.get(p).get(size - 1).get("id").equals(after)) index = p + 1;
            }
            return StripeStub.ok(StripeFixtures.eventPage(all.get(index), index < all.size() - 1 || lastHasMore));
        });
        return all;
    }

    // ---- discovery ----

    @Test
    void invoicePaidEventsInTheWindowAreListedByTheirInvoiceIdOnly() {
        onePage(List.of(
                StripeFixtures.paidEvent("in_synthetic_initial", "subscription_create", NOW.minusSeconds(60)),
                StripeFixtures.paidEvent("in_synthetic_renewal", "subscription_cycle", NOW.minusSeconds(120))));

        List<ProviderRecord> listed = list();

        assertThat(refs(listed)).containsExactly("in_synthetic_initial", "in_synthetic_renewal");
        assertThat(listed).allSatisfy(r -> assertThat(r.type()).isEqualTo(RecordType.PAYMENT));
        assertThat(stub.calls("GET", "/v1/events")).singleElement().satisfies(c -> {
            assertThat(c.params()).containsEntry("type", "invoice.paid").containsEntry("limit", 100L);
            assertThat(c.params().get("created")).isEqualTo(Map.of("gte", SINCE.getEpochSecond(), "lte", NOW.getEpochSecond()));
        });
        assertThat(stub.calls()).as("discovery only: nothing is re-fetched here; gate 8 first").extracting(c -> c.method() + " " + c.path())
                .containsExactly("GET /v1/account", "GET /v1/events");
    }

    @Test
    void anInvoiceCreatedBeforeTheWindowButPaidInsideItIsFound() {
        // the event is created when the invoice is paid; the invoice itself is weeks old (a late dunning retry)
        onePage(List.of(StripeFixtures.paidEvent("in_synthetic_late", "subscription_cycle", NOW.minus(2, ChronoUnit.DAYS),
                Map.of("created", NOW.minus(40, ChronoUnit.DAYS).getEpochSecond()))));

        assertThat(refs(list())).containsExactly("in_synthetic_late");
    }

    @Test
    void thePayloadIsNeverUsedBeyondTheInvoiceId() {
        // a snapshot claiming another amount, status and owner is listed the same way: only its id is carried forward
        onePage(List.of(StripeFixtures.paidEvent("in_synthetic_claims", "subscription_create", NOW.minusSeconds(5),
                Map.of("amount_paid", 1, "status", "void", "metadata", Map.of("agafari_business_id", "someone-else")))));

        assertThat(list()).singleElement().isEqualTo(new ProviderRecord("in_synthetic_claims", RecordType.PAYMENT, NOW.minusSeconds(5)));
    }

    @Test
    void planChangeAndOtherInvoicesAreSkippedAndAnInvoiceWithoutAReasonIsLeftToTheReFetch() {
        onePage(List.of(
                StripeFixtures.paidEvent("in_synthetic_update", "subscription_update", NOW.minusSeconds(1)),
                StripeFixtures.paidEvent("in_synthetic_manual", "manual", NOW.minusSeconds(2)),
                StripeFixtures.paidEvent("in_synthetic_noreason", null, NOW.minusSeconds(3)),
                StripeFixtures.paidEvent("in_synthetic_cycle", "subscription_cycle", NOW.minusSeconds(4))));

        assertThat(refs(list())).containsExactly("in_synthetic_noreason", "in_synthetic_cycle");
    }

    @Test
    void aRepeatedInvoiceIsListedOnce() {
        onePage(List.of(StripeFixtures.paidEvent("in_synthetic_twice", "subscription_cycle", NOW.minusSeconds(1)),
                StripeFixtures.paidEvent("in_synthetic_twice", "subscription_cycle", NOW.minusSeconds(2))));

        assertThat(refs(list())).containsExactly("in_synthetic_twice");
    }

    @Test
    void anEmptyWindowIsACompleteEmptyListing() {
        onePage(List.of());
        assertThat(list()).isEmpty();
    }

    // ---- pagination and the 500 ceiling ----

    @Test
    void everyPageIsFollowedUntilStripeHasNoMore() {
        List<List<Map<String, Object>>> all = pages(3, 100, false);

        assertThat(list()).hasSize(300);
        List<StripeStub.Call> calls = stub.calls("GET", "/v1/events");
        assertThat(calls).hasSize(3);
        assertThat(calls.get(0).params()).doesNotContainKey("starting_after");
        assertThat(calls.get(1).params()).containsEntry("starting_after", all.get(0).get(99).get("id"));
        assertThat(calls.get(2).params()).containsEntry("starting_after", all.get(1).get(99).get("id"));
        assertThat(calls).allSatisfy(c -> assertThat(c.params().get("created")).as("one fixed window across pages")
                .isEqualTo(Map.of("gte", SINCE.getEpochSecond(), "lte", NOW.getEpochSecond())));
    }

    @Test
    void exactly500EventsWithNothingMoreIsComplete() {
        pages(5, 100, false);
        assertThat(list()).hasSize(500);
    }

    @Test
    void moreThan500EventsIsIncompleteAndCarriesWhatWasFound() {
        pages(6, 100, false);

        assertThatThrownBy(this::list).isInstanceOfSatisfying(ListingIncompleteException.class, e -> {
            assertThat(e.getMessage()).contains("ceiling of 500");
            assertThat(e.partial()).hasSize(500);
        });
        assertThat(stub.calls("GET", "/v1/events")).as("the sixth page is never requested").hasSize(5);
    }

    @Test
    void aPageClaimingMoreButEmptyIsIncomplete() {
        stub.on("GET", "/v1/events", c -> StripeStub.ok(StripeFixtures.eventPage(
                c.params().get("starting_after") == null ? List.of(StripeFixtures.paidEvent("in_synthetic_first", "subscription_cycle", NOW)) : List.of(), true)));

        assertThatThrownBy(this::list).isInstanceOfSatisfying(ListingIncompleteException.class, e -> {
            assertThat(e.getMessage()).contains("returned none");
            assertThat(refs(e.partial())).containsExactly("in_synthetic_first");
        });
    }

    @Test
    void anEventNamingNoReadableInvoiceMakesTheListingIncomplete() {
        Map<String, Object> notInvoice = StripeFixtures.paidEvent("cus_synthetic_wrong", "subscription_cycle", NOW);
        ((Map<String, Object>) ((Map<?, ?>) notInvoice.get("data")).get("object")).put("object", "customer");
        onePage(List.of(StripeFixtures.paidEvent("in_synthetic_ok", "subscription_cycle", NOW), notInvoice));

        assertThatThrownBy(this::list).isInstanceOfSatisfying(ListingIncompleteException.class, e -> {
            assertThat(e.getMessage()).contains("1 invoice.paid event(s) named no readable invoice");
            assertThat(refs(e.partial())).containsExactly("in_synthetic_ok");
        });
    }

    // ---- refusals and failures ----

    @Test
    void aLiveModeEventRefusesTheWholeListing() {
        Map<String, Object> live = StripeFixtures.paidEvent("in_synthetic_live", "subscription_cycle", NOW);
        live.put("livemode", true);
        onePage(List.of(StripeFixtures.paidEvent("in_synthetic_test", "subscription_cycle", NOW), live));

        assertThatThrownBy(this::list).isInstanceOf(ProviderRejectedException.class).hasMessageContaining("live-mode");
    }

    @Test
    void aTimeoutOrRateLimitIsATimeoutAndNeverAnEmptyListing() {
        stub.on("GET", "/v1/events", c -> StripeStub.timeout());
        assertThatThrownBy(this::list).isInstanceOf(ProviderTimeoutException.class);

        stub.on("GET", "/v1/events", c -> StripeStub.error(429, "rate_limit_error", "rate_limit"));
        assertThatThrownBy(this::list).isInstanceOf(ProviderTimeoutException.class);
    }

    @Test
    void aTimeoutOnALaterPageLosesNothingSilently() {
        List<Map<String, Object>> first = List.of(StripeFixtures.paidEvent("in_synthetic_page1", "subscription_cycle", NOW));
        stub.on("GET", "/v1/events", c -> {
            if (c.params().get("starting_after") != null) return StripeStub.timeout();
            return StripeStub.ok(StripeFixtures.eventPage(first, true));
        });
        assertThatThrownBy(this::list).isInstanceOf(ProviderTimeoutException.class);
    }

    @Test
    void anotherAccountRefusesBeforeAnyListing() {
        stub.on("GET", "/v1/account", c -> StripeStub.account("acct_" + "SyntheticOther000001"));
        onePage(List.of(StripeFixtures.paidEvent("in_synthetic_x", "subscription_cycle", NOW)));

        assertThatThrownBy(this::list).isInstanceOf(ProviderRejectedException.class);
        assertThat(stub.calls("GET", "/v1/events")).isEmpty();
    }

    @Test
    void invoiceAndSubscriptionListingStayBlockedWithoutAnyCall() {
        assertThatThrownBy(() -> client.listSince(SINCE, RecordType.INVOICE)).isInstanceOf(ProviderRejectedException.class).hasMessageContaining("G2");
        assertThatThrownBy(() -> client.listSince(SINCE, RecordType.SUBSCRIPTION)).isInstanceOf(ProviderRejectedException.class);
        assertThat(stub.calls()).isEmpty();
    }
}

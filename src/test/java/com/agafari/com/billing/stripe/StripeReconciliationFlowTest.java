package com.agafari.com.billing.stripe;

import com.agafari.com.billing.BillingStrategyRegistry;
import com.agafari.com.billing.CheckoutService;
import com.agafari.com.billing.ExceptionService;
import com.agafari.com.billing.Market;
import com.agafari.com.billing.PaymentOutcome;
import com.agafari.com.billing.PaymentOutcomeService;
import com.agafari.com.billing.ReconciliationService;
import com.agafari.com.billing.stripe.StripeFixtures.Paid;
import com.agafari.com.billing.webhook.InboxService;
import com.agafari.com.billing.webhook.WebhookController;
import com.agafari.com.jobs.JobRunner;
import com.agafari.com.security.AdminAuditService;
import com.agafari.com.service.MonetizationClock;
import com.agafari.com.service.MonetizationLocks;
import com.agafari.com.support.AbstractIntegrationTest;
import com.agafari.com.support.TestDataFactory.Tenant;
import com.agafari.com.jpa.entity.User;
import com.stripe.net.Webhook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * AGF SUB-R5-06 on PostgreSQL: reconciliation discovers Stripe payments from {@code invoice.paid} events (PO option A) and
 * repairs them through the normal path. The real adapter and SDK run over {@link StripeStub}; <b>the listings and objects
 * are SYNTHETIC</b> ({@link StripeFixtures#SYNTHETIC}), not captured sandbox responses. No network call.
 *
 * <p>PAY-10 (a dropped webhook is repaired), FIN-10 (provider and ledger disagree), MT-01 re-run on Stripe-shaped data,
 * listing-vs-webhook overlap (NC-03), coverage gaps (the 500 ceiling) and the B2 per-provider pause.
 */
@Import(StripeStubBillingConfig.class)
class StripeReconciliationFlowTest extends AbstractIntegrationTest {

    private static final AtomicInteger KEYS = new AtomicInteger();
    private static final long AMOUNT = 2500;
    private static final String PRICE_REF = "price_synthetic_m4";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private com.agafari.com.support.RecordingEmailVerificationMailer verificationMailer;
    @Autowired private StripeStub stub;
    @Autowired private CheckoutService checkouts;
    @Autowired private PaymentOutcomeService outcomes;
    @Autowired private WebhookController webhooks;
    @Autowired private ReconciliationService reconciliation;
    @Autowired private BillingStrategyRegistry registry;
    @Autowired private InboxService inbox;
    @Autowired private ExceptionService exceptions;
    @Autowired private MonetizationLocks locks;
    @Autowired private AdminAuditService audit;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private ObjectMapper mapper;
    @Autowired private MonetizationClock clock;

    private String priceId;
    private final List<Map<String, Object>> listed = new ArrayList<>();

    @BeforeEach
    void setUp() {
        verificationMailer.setOperational(false);
        stub.reset();
        listed.clear();
        StripeFixtures.registerPrice(stub, PRICE_REF, AMOUNT, "USD", "month");
        stub.on("GET", "/v1/events", c -> StripeStub.ok(StripeFixtures.eventPage(List.copyOf(listed), false)));
        checkouts.setBillingEnabled(Market.US, true);
        outcomes.setBillingEnabled(Market.US, true);
        webhooks.setBillingEnabled(Market.US, true);
        User admin = data.admin("r506-admin");
        if (jdbc.queryForObject("select count(*) from monetization_config where version = 1", Integer.class) == 0) {
            jdbc.update("insert into monetization_config (version, setting, model_2_enabled, model_3_enabled, model_4_enabled, effective_from, created_at, created_by_user_id) "
                    + "values (1, 'SETTING_2', true, false, true, now() - interval '1 day', now(), ?)", admin.getId());
        }
        priceId = UUID.randomUUID().toString();
        jdbc.update("insert into plan_price (id, plan_code, market, currency, billing_interval, amount_minor, version, provider_price_ref, active, valid_from) "
                + "values (?, 'MODEL_4', 'US', 'USD', 'MONTH', ?, 1, ?, true, now() - interval '1 day')", priceId, AMOUNT, PRICE_REF);
    }

    @AfterEach
    void tearDown() {
        verificationMailer.setOperational(true);
        checkouts.setBillingEnabled(Market.US, false);
        outcomes.setBillingEnabled(Market.US, false);
        webhooks.setBillingEnabled(Market.US, false);
        clock.reset();
    }

    // ---- helpers ----

    private Tenant usTenant(String label) {
        Tenant t = data.tenant(label);
        jdbc.update("update business set country = 'US' where id = ?", t.businessId());
        return t;
    }

    private String checkout(Tenant t) throws Exception {
        String sessionRef = StripeFixtures.id("cs");
        stub.on("POST", "/v1/checkout/sessions", c -> StripeStub.ok(StripeFixtures.createdSession(sessionRef)));
        int status = mockMvc.perform(post("/api/billing/checkouts").contentType(MediaType.APPLICATION_JSON).content("{\"priceId\":\"" + priceId + "\"}")
                .header("Idempotency-Key", "r506-" + KEYS.incrementAndGet()).header("Authorization", data.bearer(t))).andReturn().getResponse().getStatus();
        assertThat(status).isEqualTo(201);
        return jdbc.queryForObject("select id from checkout_session where business_id = ? and status = 'OPEN'", String.class, t.businessId());
    }

    private Paid paid(Tenant t, String checkoutId, Instant paidAt) {
        String sessionRef = jdbc.queryForObject("select provider_session_ref from checkout_session where id = ?", String.class, checkoutId);
        Paid p = new Paid(checkoutId, t.businessId(), sessionRef, PRICE_REF, AMOUNT, Instant.now().minus(1, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS), paidAt);
        StripeFixtures.register(stub, p);
        return p;
    }

    /** The provider lists {@code p} as paid (a thin synthetic event; only its invoice id may be used). */
    private void list(Paid p, Map<String, Object> claims) {
        listed.add(StripeFixtures.paidEvent(p.invoiceRef, "subscription_create", Instant.ofEpochSecond(p.paidAt), claims));
    }

    private String deliver(String payload) throws Exception {
        String header = Webhook.Signature.generateSignatureHeader(payload, StripeStubBillingConfig.WEBHOOK_SECRET);
        assertThat(mockMvc.perform(post("/api/billing/webhooks/STRIPE").contentType(MediaType.APPLICATION_JSON).content(payload).header("Stripe-Signature", header))
                .andReturn().getResponse().getStatus()).isEqualTo(200);
        return jdbc.queryForObject("select id from provider_event where provider = 'STRIPE' and event_id = ?", String.class, mapper.readTree(payload).path("id").asString());
    }

    private ReconciliationService.DailyResult daily() {
        return reconciliation.daily(clock.now());
    }

    private String internalEvent(Paid p) {
        return jdbc.queryForObject("select id from provider_event where provider = 'STRIPE' and event_id = ?", String.class, InboxService.INTERNAL_PREFIX + p.invoiceRef);
    }

    private int internalEvents(Paid p) {
        return count("select count(*) from provider_event where provider = 'STRIPE' and event_id like ?", InboxService.INTERNAL_PREFIX + p.invoiceRef + "%");
    }

    private int count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Integer.class, args);
    }

    private int payments(Tenant t) {
        return count("select count(*) from payment where business_id = ?", t.businessId());
    }

    private int gaps(String reasonPart) {
        return count("select count(*) from admin_audit_event where action = 'BILLING_RECONCILED' and target_id = 'listing:STRIPE' and detail like ?", "%" + reasonPart + "%");
    }

    private void assertActivatedByReconciliation(Tenant t, Paid p) {
        Map<String, Object> pay = jdbc.queryForMap("select * from payment where business_id = ?", t.businessId());
        assertThat(pay).containsEntry("provider", "STRIPE").containsEntry("provider_payment_ref", p.invoiceRef).containsEntry("kind", "CHARGE").containsEntry("status", "SUCCEEDED")
                .containsEntry("amount_minor", AMOUNT).containsEntry("currency", "USD").containsEntry("verification", "RECONCILIATION_API_FETCH");
        assertThat(((Timestamp) pay.get("occurred_at")).toInstant()).as("the re-fetched invoice's paid_at, never the event's time").isEqualTo(Instant.ofEpochSecond(p.paidAt));
        Map<String, Object> sub = jdbc.queryForMap("select * from business_subscription where business_id = ? and status <> 'EXPIRED'", t.businessId());
        assertThat(sub).containsEntry("source", "PROVIDER").containsEntry("provider", "STRIPE").containsEntry("provider_subscription_ref", p.subscriptionRef);
        assertThat(jdbc.queryForObject("select status from checkout_session where id = ?", String.class, p.checkoutId)).isEqualTo("COMPLETED");
        assertThat(count("select count(*) from billing_exception where business_id = ?", t.businessId())).isZero();
    }

    // ---- PAY-10: a dropped webhook is repaired through the normal path ----

    @Test
    void pay10ADroppedWebhookIsDiscoveredFromTheListingAndRepairedOnlyAfterTheReFetch() throws Exception {
        Tenant t = usTenant("r506-pay10");
        Paid p = paid(t, checkout(t), Instant.now().minusSeconds(30).truncatedTo(ChronoUnit.SECONDS));
        // the event's snapshot claims another amount and owner; only its invoice id is used
        list(p, Map.of("amount_paid", 1, "metadata", Map.of("agafari_business_id", "someone-else")));

        ReconciliationService.DailyResult r = daily();

        assertThat(r.eventsCreated()).isEqualTo(1);
        assertThat(payments(t)).as("discovery alone changes nothing").isZero();
        assertThat(stub.calls("GET", "/v1/invoices/" + p.invoiceRef)).as("not re-fetched during discovery").isEmpty();

        assertThat(outcomes.process(internalEvent(p))).isEqualTo(PaymentOutcomeService.Result.PROCESSED);

        assertThat(stub.calls("GET", "/v1/invoices/" + p.invoiceRef)).as("re-fetched before the ledger changed").isNotEmpty();
        assertActivatedByReconciliation(t, p);

        // the late webhooks and the next run find the ledger row: no second effect (NC-03)
        outcomes.process(deliver(p.invoicePaidEvent()));
        outcomes.process(deliver(p.checkoutCompletedEvent()));
        assertThat(daily().eventsCreated()).isZero();
        assertThat(payments(t)).isEqualTo(1);
        assertThat(count("select count(*) from subscription_period where business_id = ?", t.businessId())).isEqualTo(1);
        assertThat(internalEvents(p)).isEqualTo(1);
    }

    @Test
    void nc03ListingTheSamePaymentTwiceBeforeProcessingStoresOneInternalEvent() {
        Tenant t = usTenant("r506-twice");
        Paid p;
        try {
            p = paid(t, checkout(t), Instant.now().minusSeconds(30).truncatedTo(ChronoUnit.SECONDS));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        list(p, Map.of());

        assertThat(daily().eventsCreated()).isEqualTo(1);
        assertThat(daily().eventsCreated()).as("the second run finds the stored event").isZero();
        assertThat(internalEvents(p)).isEqualTo(1);
        assertThat(count("select count(*) from job where type = 'inbox.process' and key = ?", "STRIPE:" + InboxService.INTERNAL_PREFIX + p.invoiceRef)).isEqualTo(1);
    }

    @Test
    void aListedInvoiceStripeNoLongerReportsPaidChangesNothing() throws Exception {
        Tenant t = usTenant("r506-open");
        Paid p = paid(t, checkout(t), Instant.now().minusSeconds(30).truncatedTo(ChronoUnit.SECONDS));
        p.invoice.put("status", "open");
        list(p, Map.of());

        daily();
        try {
            outcomes.process(internalEvent(p));
        } catch (RuntimeException pendingIsRetried) {
            // a PENDING re-fetch may be retried later; either way nothing is recorded
        }

        assertThat(payments(t)).isZero();
        assertThat(count("select count(*) from business_subscription where business_id = ? and source = 'PROVIDER'", t.businessId())).isZero();
    }

    @Test
    void aPlanChangeInvoiceIsSkippedWithoutAnyEvent() {
        String ref = "in_synthetic_update_" + UUID.randomUUID().toString().substring(0, 8);
        listed.add(StripeFixtures.paidEvent(ref, "subscription_update", Instant.now().minusSeconds(10)));

        assertThat(daily().eventsCreated()).isZero();
        assertThat(count("select count(*) from provider_event where event_id = ?", InboxService.INTERNAL_PREFIX + ref)).isZero();
    }

    // ---- FIN-10: the provider and the ledger disagree ----

    @Test
    void fin10ALedgerRowStripeContradictsIsFlaggedAndTheLedgerIsNeverChanged() throws Exception {
        Tenant t = usTenant("r506-fin10");
        Paid p = paid(t, checkout(t), Instant.now().minusSeconds(30).truncatedTo(ChronoUnit.SECONDS));
        outcomes.process(deliver(p.invoicePaidEvent()));
        Map<String, Object> before = jdbc.queryForMap("select * from payment where business_id = ?", t.businessId());
        p.invoice.put("amount_paid", AMOUNT - 1); // Stripe now reports another amount

        daily();

        Map<String, Object> x = jdbc.queryForMap("select * from billing_exception where business_id = ?", t.businessId());
        assertThat(x).containsEntry("code", ReconciliationService.LEDGER_UNCONFIRMED).containsEntry("payment_id", before.get("id"));
        assertThat(x.get("facts").toString()).contains("amount or currency");
        assertThat(jdbc.queryForMap("select * from payment where business_id = ?", t.businessId())).isEqualTo(before);
    }

    // ---- MT-01 re-run on Stripe-shaped data ----

    /** A (cancelled, then paid after the cancel) and its replacement B both paid; webhooks dropped, the listing finds both. */
    @Test
    void mt01BothCheckoutsPaidAreFoundByTheListingAndDecidedOnceEach() throws Exception {
        Tenant t = usTenant("r506-mt01");
        String a = checkout(t);
        mockMvc.perform(post("/api/billing/checkouts/{id}/cancel", a).header("Authorization", data.bearer(t))).andReturn();
        Instant cancelledAt = jdbc.queryForObject("select cancel_requested_at from checkout_session where id = ?", Timestamp.class, a).toInstant();
        String b = checkout(t);
        Paid pa = paid(t, a, cancelledAt.plusSeconds(6).truncatedTo(ChronoUnit.SECONDS));
        Paid pb = paid(t, b, cancelledAt.plusSeconds(8).truncatedTo(ChronoUnit.SECONDS));
        sessionsOf(pa, pb);
        list(pa, Map.of());
        list(pb, Map.of());

        assertThat(daily().eventsCreated()).isEqualTo(2);
        outcomes.process(internalEvent(pa));
        outcomes.process(internalEvent(pb));
        Map<String, Object> state = mt01State(t);

        assertThat(count("select count(*) from payment where business_id = ? and kind = 'CHARGE'", t.businessId())).as("one charge each").isEqualTo(2);
        Map<String, Object> ex = jdbc.queryForMap("select * from billing_exception where business_id = ?", t.businessId());
        assertThat(ex).containsEntry("code", PaymentOutcome.PAID_AFTER_CANCEL).containsEntry("checkout_id", a).containsEntry("status", "AUTO_HANDLING");
        Map<String, Object> sub = jdbc.queryForMap("select * from business_subscription where business_id = ? and status <> 'EXPIRED'", t.businessId());
        assertThat(sub).containsEntry("provider_subscription_ref", pb.subscriptionRef);
        assertThat(jdbc.queryForObject("select status from checkout_session where id = ?", String.class, b)).isEqualTo("COMPLETED");

        // the late webhooks (one delivered twice) and another run: no second decision, no second row
        String event = pa.invoicePaidEvent();
        String stored = deliver(event);
        assertThat(deliver(event)).as("the same webhook is stored once").isEqualTo(stored);
        outcomes.process(stored);
        outcomes.process(deliver(pb.invoicePaidEvent()));
        assertThat(daily().eventsCreated()).isZero();
        assertThat(mt01State(t)).isEqualTo(state);
    }

    /** Both payments' checkout records, answered by subscription (the fixture's own route answers only the last one). */
    private void sessionsOf(Paid... paid) {
        stub.on("GET", "/v1/checkout/sessions", c -> {
            List<Map<String, Object>> found = new ArrayList<>();
            for (Paid p : paid) if (p.subscriptionRef.equals(String.valueOf(c.params().get("subscription")))) found.add(p.session);
            return StripeStub.ok(StripeFixtures.json(StripeFixtures.list(found)));
        });
    }

    private Map<String, Object> mt01State(Tenant t) {
        return jdbc.queryForMap("select (select count(*) from payment where business_id = ?) p, (select count(*) from subscription_period where business_id = ?) sp, "
                + "(select count(*) from billing_exception where business_id = ?) x, (select count(*) from refund_request r join payment y on y.id = r.payment_id where y.business_id = ?) rr, "
                + "(select count(*) from job where type = ? and key in (select 'payment:' || id from payment where business_id = ?)) cj",
                t.businessId(), t.businessId(), t.businessId(), t.businessId(), com.agafari.com.billing.ProviderSubscriptionCancelHandler.TYPE, t.businessId());
    }

    // ---- coverage gaps ----

    @Test
    void anIncompleteListingStillQueuesWhatItFoundButIsRecordedAsAGapNeverAsComplete() throws Exception {
        Tenant t = usTenant("r506-gap");
        Paid p = paid(t, checkout(t), Instant.now().minusSeconds(30).truncatedTo(ChronoUnit.SECONDS));
        List<Map<String, Object>> page = new ArrayList<>();
        page.add(StripeFixtures.paidEvent(p.invoiceRef, "subscription_create", Instant.now().minusSeconds(30)));
        for (int i = 1; i < 100; i++) page.add(StripeFixtures.paidEvent("in_synthetic_gap_" + UUID.randomUUID().toString().substring(0, 8), "subscription_update", Instant.now()));
        stub.on("GET", "/v1/events", c -> StripeStub.ok(StripeFixtures.eventPage(page, true))); // never ends: the ceiling is reached
        int before = gaps("ceiling of 500");

        ReconciliationService.DailyResult r = daily();

        assertThat(r.eventsCreated()).as("what was found is still discovered").isEqualTo(1);
        assertThat(r.unverifiable()).as("the gap is surfaced").isPositive();
        assertThat(gaps("ceiling of 500")).isEqualTo(before + 1);
        assertThat(payments(t)).isZero();
    }

    @Test
    void aFailedListingIsAGapAndNeverProofOfMissingMoney() {
        stub.on("GET", "/v1/events", c -> StripeStub.timeout());
        int before = gaps("listing failed: ProviderTimeoutException");

        ReconciliationService.DailyResult r = daily();

        assertThat(r.eventsCreated()).isZero();
        assertThat(r.unverifiable()).isPositive();
        assertThat(gaps("listing failed: ProviderTimeoutException")).isEqualTo(before + 1);
    }

    // ---- B2: the daily provider calls respect and feed that provider's pause only ----

    private ReconciliationService withRunner(JobRunner runner) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory(Map.of("runner", runner));
        return new ReconciliationService(jdbc, registry, outcomes, checkouts, inbox, exceptions, locks, audit, transactions, beans.getBeanProvider(JobRunner.class));
    }

    @Test
    void b2AListingTimeoutCountsTowardStripesPauseAndAPausedStripeIsNeitherListedNorReFetched() {
        JobRunner runner = new JobRunner(jdbc, List.of(), mapper, 1, Clock.systemUTC());
        ReconciliationService service = withRunner(runner);
        for (int i = 0; i < 9; i++) runner.recordProviderCall("STRIPE", true);
        assertThat(runner.isPaused("STRIPE")).as("nine is not ten").isFalse();
        stub.on("GET", "/v1/events", c -> StripeStub.timeout());

        service.daily(clock.now()); // the listing times out: the tenth consecutive timeout

        assertThat(runner.isPaused("STRIPE")).isTrue();
        assertThat(runner.isPaused("FAKE_ET")).as("another provider is untouched").isFalse();

        stub.reset();
        int before = gaps("provider is paused");
        ReconciliationService.DailyResult r = service.daily(clock.now());
        assertThat(stub.calls()).as("a paused provider is not called at all: no listing, no ledger re-fetch").isEmpty();
        assertThat(r.unverifiable()).isPositive();
        assertThat(gaps("provider is paused")).isEqualTo(before + 1);
    }

    @Test
    void b2ASuccessfulListingResetsTheCountAndAnotherProvidersPauseDoesNotStopStripe() {
        JobRunner runner = new JobRunner(jdbc, List.of(), mapper, 1, Clock.systemUTC());
        ReconciliationService service = withRunner(runner);
        for (int i = 0; i < 10; i++) runner.recordProviderCall("FAKE_ET", true);
        assertThat(runner.isPaused("FAKE_ET")).isTrue();
        for (int i = 0; i < 9; i++) runner.recordProviderCall("STRIPE", true);

        service.daily(clock.now()); // an empty, complete listing: Stripe answered

        assertThat(stub.calls("GET", "/v1/events")).as("Stripe is listed despite FAKE_ET's pause").hasSize(1);
        for (int i = 0; i < 9; i++) runner.recordProviderCall("STRIPE", true);
        assertThat(runner.isPaused("STRIPE")).as("9 + an answer + 9 is not ten consecutive").isFalse();
    }
}

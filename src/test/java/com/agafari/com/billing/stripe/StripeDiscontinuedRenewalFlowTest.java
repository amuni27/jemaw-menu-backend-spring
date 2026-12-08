package com.agafari.com.billing.stripe;

import com.agafari.com.billing.CheckoutService;
import com.agafari.com.billing.DiscontinuedRenewalSweepHandler;
import com.agafari.com.billing.Market;
import com.agafari.com.billing.PaymentOutcomeService;
import com.agafari.com.billing.ProviderCancellationSyncHandler;
import com.agafari.com.billing.stripe.StripeFixtures.Paid;
import com.agafari.com.billing.webhook.WebhookController;
import com.agafari.com.dto.request.MonetizationConfigRequest;
import com.agafari.com.jpa.entity.User;
import com.agafari.com.service.GrandfatheringService;
import com.agafari.com.service.MonetizationClock;
import com.agafari.com.service.MonetizationConfigService;
import com.agafari.com.service.ScheduledChangeService;
import com.agafari.com.support.AbstractIntegrationTest;
import com.agafari.com.support.TestDataFactory.Tenant;
import com.stripe.net.Webhook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * AGF SUB-R5-04-B on PostgreSQL (AD-13; PO rulings P1–P4): a discontinued paid model stops renewing at Stripe through the
 * R5-04-A cancellation sync, triggered by the configuration change. Real configuration service, sweep, sync job, adapter and
 * SDK over {@link StripeStub}; <b>the Stripe objects are SYNTHETIC</b> ({@link StripeFixtures#SYNTHETIC}). No network call.
 */
@Import(StripeStubBillingConfig.class)
class StripeDiscontinuedRenewalFlowTest extends AbstractIntegrationTest {

    private static final AtomicInteger KEYS = new AtomicInteger();
    private static final long AMOUNT = 2500;
    private static final String PRICE_REF = "price_synthetic_m4";
    private static final String SET = "PROVIDER_CANCELLATION_SET";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private com.agafari.com.support.RecordingEmailVerificationMailer verificationMailer;
    @Autowired private StripeStub stub;
    @Autowired private CheckoutService checkouts;
    @Autowired private PaymentOutcomeService outcomes;
    @Autowired private WebhookController webhooks;
    @Autowired private ProviderCancellationSyncHandler sync;
    @Autowired private DiscontinuedRenewalSweepHandler sweep;
    @Autowired private MonetizationConfigService config;
    @Autowired private GrandfatheringService grandfathering;
    @Autowired private ScheduledChangeService scheduledChanges;
    @Autowired private ObjectMapper mapper;
    @Autowired private MonetizationClock clock;
    @Autowired private org.springframework.transaction.PlatformTransactionManager transactions;

    private User admin;
    private String priceId;

    @BeforeEach
    void setUp() {
        verificationMailer.setOperational(false);
        stub.reset();
        StripeFixtures.registerPrice(stub, PRICE_REF, AMOUNT, "USD", "month");
        checkouts.setBillingEnabled(Market.US, true);
        outcomes.setBillingEnabled(Market.US, true);
        webhooks.setBillingEnabled(Market.US, true);
        scheduledChanges.setBillingEnabled(true);
        grandfathering.setEnabled(true); // PO P1: AD-13 runs only with transitions on
        admin = data.admin("r504b-admin");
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
        scheduledChanges.setBillingEnabled(false);
        grandfathering.setEnabled(false);
        clock.reset();
    }

    // ---- setup: an active Stripe Model 4 subscription, activated through the normal checkout and webhook ----

    private record Active(Tenant t, Paid p, String subscriptionId) {
    }

    private Active active(String label) throws Exception {
        Tenant t = data.tenant(label);
        jdbc.update("update business set country = 'US' where id = ?", t.businessId());
        String sessionRef = StripeFixtures.id("cs");
        stub.on("POST", "/v1/checkout/sessions", c -> StripeStub.ok(StripeFixtures.createdSession(sessionRef)));
        assertThat(mockMvc.perform(post("/api/billing/checkouts").contentType(MediaType.APPLICATION_JSON).content("{\"priceId\":\"" + priceId + "\"}")
                .header("Idempotency-Key", "r504b-" + KEYS.incrementAndGet()).header("Authorization", data.bearer(t))).andReturn().getResponse().getStatus()).isEqualTo(201);
        String checkoutId = jdbc.queryForObject("select id from checkout_session where business_id = ? and status = 'OPEN'", String.class, t.businessId());
        Paid p = new Paid(checkoutId, t.businessId(), sessionRef, PRICE_REF, AMOUNT, Instant.now().minus(1, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS),
                Instant.now().minusSeconds(30).truncatedTo(ChronoUnit.SECONDS));
        StripeFixtures.register(stub, p);
        outcomes.process(deliver(p.invoicePaidEvent()));
        String subscriptionId = jdbc.queryForObject("select id from business_subscription where business_id = ? and source = 'PROVIDER' and status = 'ACTIVE'", String.class,
                t.businessId());
        stub.on("POST", "/v1/subscriptions/" + p.subscriptionRef, c -> {
            boolean cancel = Boolean.TRUE.equals(c.params().get("cancel_at_period_end"));
            p.subscription.put("cancel_at_period_end", cancel);
            p.subscription.put("cancel_at", cancel ? p.periodEnd : null);
            return StripeStub.ok(StripeFixtures.json(p.subscription));
        });
        return new Active(t, p, subscriptionId);
    }

    private String deliver(String payload) throws Exception {
        String header = Webhook.Signature.generateSignatureHeader(payload, StripeStubBillingConfig.WEBHOOK_SECRET);
        assertThat(mockMvc.perform(post("/api/billing/webhooks/STRIPE").contentType(MediaType.APPLICATION_JSON).content(payload).header("Stripe-Signature", header))
                .andReturn().getResponse().getStatus()).isEqualTo(200);
        return jdbc.queryForObject("select id from provider_event where provider = 'STRIPE' and event_id = ?", String.class, mapper.readTree(payload).path("id").asString());
    }

    /** The Super Admin's configuration change, through the real service (its sweep request commits with it). */
    private void offer(String... models) {
        int version = jdbc.queryForObject("select max(version) from monetization_config", Integer.class);
        config.change(new MonetizationConfigRequest("SETTING_2", List.of(models), version), admin.getId(), admin.getEmail());
    }

    /** Runs queued sweeps, then the sync jobs they requested, as the job runner would (outside any transaction). */
    private void runJobs() {
        for (int guard = 0; guard < 10; guard++) {
            List<Map<String, Object>> jobs = jdbc.queryForList("select id, type, payload::text as payload from job where type in (?, ?) and status = 'PENDING' order by created_at, id",
                    DiscontinuedRenewalSweepHandler.TYPE, ProviderCancellationSyncHandler.TYPE);
            if (jobs.isEmpty()) return;
            for (Map<String, Object> j : jobs) {
                if (DiscontinuedRenewalSweepHandler.TYPE.equals(j.get("type"))) sweep.handle(mapper.readValue((String) j.get("payload"), DiscontinuedRenewalSweepHandler.Payload.class));
                else sync.handle(mapper.readValue((String) j.get("payload"), ProviderCancellationSyncHandler.Payload.class));
                jdbc.update("update job set status = 'DONE', finished_at = now() where id = ?", j.get("id"));
            }
        }
    }

    private List<StripeStub.Call> posts(Active a) {
        return stub.calls("POST", "/v1/subscriptions/" + a.p().subscriptionRef);
    }

    private List<String> sets(Active a) {
        return jdbc.queryForList("select detail from admin_audit_event where action = ? and target_id = ? order by occurred_at", String.class, SET, a.p().subscriptionRef);
    }

    private Map<String, Object> row(String id) {
        return jdbc.queryForMap("select status, plan_code, source, period_end, ended_reason from business_subscription where id = ?", id);
    }

    private void assertNoMoneyMoved(Active a) {
        assertThat(stub.calls()).as("no refund, charge, invoice or immediate cancel").noneMatch(c -> c.path().startsWith("/v1/refunds") || ("POST".equals(c.method())
                && c.path().startsWith("/v1/invoices")) || "DELETE".equals(c.method()));
        assertThat(jdbc.queryForObject("select count(*) from refund_request r join payment p on p.id = r.payment_id where p.business_id = ?", Integer.class, a.t().businessId())).isZero();
        assertThat(jdbc.queryForObject("select count(*) from payment where business_id = ?", Integer.class, a.t().businessId())).isEqualTo(1);
    }

    private String deletedAtPeriodEnd(Active a) {
        clock.setOffset(Duration.between(Instant.now(), Instant.ofEpochSecond(a.p().periodEnd).plusSeconds(120)));
        a.p().subscription.put("status", "canceled");
        a.p().subscription.put("ended_at", a.p().periodEnd);
        a.p().subscription.put("canceled_at", a.p().periodEnd);
        return StripeFixtures.event("customer.subscription.deleted", Map.of("id", a.p().subscriptionRef, "object", "subscription"));
    }

    // ---- AD-13: discontinuing the model stops renewal, keeps the paid period ----

    @Test
    void discontinuingTheModelStopsStripeRenewalAndKeepsThePaidPeriod() throws Exception {
        Active a = active("r504b-stop");
        Map<String, Object> before = row(a.subscriptionId());

        offer("MODEL_2", "MODEL_3");
        assertThat(jdbc.queryForObject("select count(*) from job where type = ?", Integer.class, DiscontinuedRenewalSweepHandler.TYPE)).as("durable with the change").isEqualTo(1);
        assertThat(posts(a)).as("never inside the configuration change").isEmpty();
        runJobs();

        assertThat(posts(a)).singleElement().satisfies(c -> assertThat(c.params()).containsEntry("cancel_at_period_end", true).containsEntry("proration_behavior", "none"));
        assertThat(sets(a)).singleElement().asString().endsWith("reason=DISCONTINUED");
        assertThat(row(a.subscriptionId())).as("grandfathered access through the paid-through date").isEqualTo(before).containsEntry("status", "ACTIVE");
        assertNoMoneyMoved(a);
    }

    @Test
    void withTransitionsOffNothingStopsAndALaterRunConverges() throws Exception {
        Active a = active("r504b-off");
        grandfathering.setEnabled(false);

        offer("MODEL_2", "MODEL_3");
        runJobs();
        assertThat(posts(a)).as("PO P1: grandfathering stays information only").isEmpty();

        grandfathering.setEnabled(true); // transitions switched on later; the daily sweep catches up
        assertThat(sweep.sweep()).isEqualTo(1);
        runJobs();
        assertThat(posts(a)).singleElement().satisfies(c -> assertThat(c.params()).containsEntry("cancel_at_period_end", true));
    }

    @Test
    void theOwnerCantResumeADiscontinuedPlan() throws Exception {
        Active a = active("r504b-resume");
        assertThat(mockMvc.perform(post("/api/billing/subscription/cancel").header("Authorization", data.bearer(a.t()))).andReturn().getResponse().getStatus()).isEqualTo(201);
        offer("MODEL_2", "MODEL_3");
        runJobs();

        assertThat(mockMvc.perform(delete("/api/billing/subscription/scheduled-change").header("Authorization", data.bearer(a.t()))).andReturn().getResponse().getStatus())
                .isBetween(400, 499);
        runJobs();
        assertThat(a.p().subscription.get("cancel_at_period_end")).isEqualTo(true);
    }

    // ---- P2: re-enabling clears only what AD-13 set ----

    @Test
    void reEnablingTheModelClearsTheEndAd13Set() throws Exception {
        Active a = active("r504b-reenable");
        offer("MODEL_2", "MODEL_3");
        runJobs();

        offer("MODEL_2", "MODEL_3", "MODEL_4");
        runJobs();

        assertThat(posts(a)).extracting(c -> c.params().get("cancel_at_period_end")).containsExactly(true, false);
        assertThat(sets(a).get(1)).startsWith("cancelAtPeriodEnd=false").endsWith("reason=NONE");
        assertNoMoneyMoved(a);
    }

    @Test
    void reEnablingNeverClearsTheOwnersCancellation() throws Exception {
        Active a = active("r504b-owner");
        mockMvc.perform(post("/api/billing/subscription/cancel").header("Authorization", data.bearer(a.t())));
        runJobs();
        offer("MODEL_2", "MODEL_3");
        runJobs();
        offer("MODEL_2", "MODEL_3", "MODEL_4");
        runJobs();

        assertThat(posts(a)).as("only the owner's own cancellation").singleElement().satisfies(c -> assertThat(c.params()).containsEntry("cancel_at_period_end", true));
        assertThat(a.p().subscription.get("cancel_at_period_end")).isEqualTo(true);
    }

    @Test
    void reEnablingNeverClearsAnEndSetOutsideAgafari() throws Exception {
        Active a = active("r504b-third");
        a.p().subscription.put("cancel_at_period_end", true); // set at Stripe by someone else
        a.p().subscription.put("cancel_at", a.p().periodEnd);
        offer("MODEL_2", "MODEL_3");
        runJobs();
        offer("MODEL_2", "MODEL_3", "MODEL_4");
        runJobs();
        // even when a sync does run for it (any other trigger), the job itself refuses to clear an end Agafari never set
        new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(t -> sync.request(a.subscriptionId()));
        runJobs();

        assertThat(posts(a)).isEmpty();
        assertThat(a.p().subscription.get("cancel_at_period_end")).isEqualTo(true);
        assertThat(jdbc.queryForObject("select detail from admin_audit_event where action = 'PROVIDER_CANCELLATION_NOT_SYNCED' and target_id = ? order by occurred_at desc limit 1",
                String.class, a.p().subscriptionRef)).startsWith("CANCELLATION_NOT_SET_BY_AGAFARI");
    }

    // ---- P3: an existing downgrade to Free with Ads, for renewal prevention only ----

    @Test
    void aDowngradeToFreeStopsStripeRenewalAndRemovingItRestoresIt() throws Exception {
        Active a = active("r504b-downgrade");
        assertThat(mockMvc.perform(post("/api/billing/subscription/change").contentType(MediaType.APPLICATION_JSON).content("{\"planCode\":\"MODEL_2\"}")
                .header("Authorization", data.bearer(a.t()))).andReturn().getResponse().getStatus()).isEqualTo(201);
        runJobs();
        assertThat(posts(a)).singleElement().satisfies(c -> assertThat(c.params()).containsEntry("cancel_at_period_end", true));
        assertThat(sets(a)).singleElement().asString().endsWith("reason=FREE_DOWNGRADE");

        assertThat(mockMvc.perform(delete("/api/billing/subscription/scheduled-change").header("Authorization", data.bearer(a.t()))).andReturn().getResponse().getStatus())
                .isEqualTo(204);
        runJobs();
        assertThat(posts(a)).extracting(c -> c.params().get("cancel_at_period_end")).containsExactly(true, false);
        assertNoMoneyMoved(a);
    }

    @Test
    void atThePeriodEndTheOwnersDowngradeAppliesAsApproved() throws Exception {
        Active a = active("r504b-downgrade-end");
        mockMvc.perform(post("/api/billing/subscription/change").contentType(MediaType.APPLICATION_JSON).content("{\"planCode\":\"MODEL_2\"}")
                .header("Authorization", data.bearer(a.t())));
        runJobs();

        assertThat(outcomes.process(deliver(deletedAtPeriodEnd(a)))).isEqualTo(PaymentOutcomeService.Result.PROCESSED);

        assertThat(row(a.subscriptionId())).containsEntry("status", "EXPIRED").containsEntry("ended_reason", "CHANGED");
        assertThat(jdbc.queryForObject("select plan_code from business_subscription where business_id = ? and source = 'OWNER' and status <> 'EXPIRED'", String.class,
                a.t().businessId())).isEqualTo("MODEL_2");
        assertThat(jdbc.queryForObject("select count(*) from billing_exception where business_id = ?", Integer.class, a.t().businessId())).isZero();
        assertNoMoneyMoved(a);
    }

    // ---- the period end of a discontinued plan ----

    @Test
    void atThePeriodEndADiscontinuedPlanEndsAsGrandfatheredWithTheExistingNotice() throws Exception {
        Active a = active("r504b-end");
        offer("MODEL_2", "MODEL_3");
        runJobs();

        assertThat(outcomes.process(deliver(deletedAtPeriodEnd(a)))).isEqualTo(PaymentOutcomeService.Result.PROCESSED);

        assertThat(row(a.subscriptionId())).containsEntry("status", "EXPIRED").containsEntry("ended_reason", "GRANDFATHERED_END");
        assertThat(jdbc.queryForObject("select count(*) from admin_audit_event where action = 'GRANDFATHERING_ENDED' and target_id = ?", Integer.class, a.subscriptionId()))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from admin_audit_event where action = 'PROVIDER_SUBSCRIPTION_ENDED_AS_DISCONTINUED' and target_id = ?", Integer.class,
                a.p().subscriptionRef)).isEqualTo(1);
        assertThat(jdbc.queryForList("select kind from notification where business_id = ? and key = ?", String.class, a.t().businessId(), "ended:" + a.subscriptionId()))
                .containsOnly("EXPIRY_NOTICE").isNotEmpty();
        assertThat(jdbc.queryForObject("select count(*) from billing_exception where business_id = ?", Integer.class, a.t().businessId())).as("never a failed payment").isZero();
        assertNoMoneyMoved(a);
    }

    @Test
    void whenTheDailyEndCameFirstTheDeletionStillSendsTheNoticeOnce() throws Exception {
        Active a = active("r504b-daily-first");
        offer("MODEL_2", "MODEL_3");
        runJobs();
        String event = deletedAtPeriodEnd(a);
        assertThat(grandfathering.runEnd()).isEqualTo(1); // the daily job ended the row before Stripe's deletion arrived

        outcomes.process(deliver(event));

        assertThat(row(a.subscriptionId())).containsEntry("ended_reason", "GRANDFATHERED_END");
        assertThat(jdbc.queryForObject("select count(*) from notification where business_id = ? and kind = 'EXPIRY_NOTICE' and key = ?", Integer.class, a.t().businessId(),
                "ended:" + a.subscriptionId())).isPositive();
        assertThat(jdbc.queryForObject("select count(distinct key) from notification where business_id = ? and kind = 'EXPIRY_NOTICE'", Integer.class, a.t().businessId())).isEqualTo(1);
    }

    // ---- P4: past-due rows are deferred ----

    @Test
    void aPastDueRowIsLeftAloneByTheSweep() throws Exception {
        Active a = active("r504b-pastdue");
        jdbc.execute("alter table business_subscription disable trigger user");
        try {
            jdbc.update("update business_subscription set status = 'PAST_DUE', past_due_since = now() where id = ?", a.subscriptionId());
        } finally {
            jdbc.execute("alter table business_subscription enable trigger user");
        }

        Active other = active("r504b-pastdue-other"); // an ACTIVE row, so the sweep does run and must pick out only that one

        offer("MODEL_2", "MODEL_3");
        runJobs();

        assertThat(posts(a)).as("PO P4: renewal retries across discontinuation are an open item").isEmpty();
        assertThat(posts(other)).hasSize(1);
        assertThat(jdbc.queryForList("select payload->>'subscriptionId' from job where type = ?", String.class, ProviderCancellationSyncHandler.TYPE))
                .containsExactly(other.subscriptionId());
    }
}

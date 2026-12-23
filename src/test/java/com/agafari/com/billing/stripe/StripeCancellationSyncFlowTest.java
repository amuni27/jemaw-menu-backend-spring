package com.agafari.com.billing.stripe;

import com.agafari.com.billing.CheckoutService;
import com.agafari.com.billing.Market;
import com.agafari.com.billing.PaymentOutcomeService;
import com.agafari.com.billing.ProviderCancellationSyncHandler;
import com.agafari.com.billing.stripe.StripeFixtures.Paid;
import com.agafari.com.billing.webhook.WebhookController;
import com.agafari.com.jobs.TransientJobException;
import com.agafari.com.jpa.entity.User;
import com.agafari.com.service.MonetizationClock;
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

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * AGF SUB-R5-04-A on PostgreSQL (PO B5, B6): the owner's cancellation and resume of a Stripe subscription, kept in step with
 * Stripe's {@code cancel_at_period_end} by the {@code billing.provider-cancellation-sync} job. Real API, scheduling service,
 * adapter and SDK over {@link StripeStub}; <b>the Stripe objects are SYNTHETIC</b> ({@link StripeFixtures#SYNTHETIC}). No
 * network call.
 */
@Import(StripeStubBillingConfig.class)
class StripeCancellationSyncFlowTest extends AbstractIntegrationTest {

    private static final AtomicInteger KEYS = new AtomicInteger();
    private static final long AMOUNT = 2500;
    private static final String PRICE_REF = "price_synthetic_m4";
    private static final String SET = "PROVIDER_CANCELLATION_SET";
    private static final String NOT_SYNCED = "PROVIDER_CANCELLATION_NOT_SYNCED";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private com.agafari.com.support.RecordingEmailVerificationMailer verificationMailer;
    @Autowired private StripeStub stub;
    @Autowired private CheckoutService checkouts;
    @Autowired private PaymentOutcomeService outcomes;
    @Autowired private WebhookController webhooks;
    @Autowired private ProviderCancellationSyncHandler sync;
    @Autowired private ObjectMapper mapper;
    @Autowired private MonetizationClock clock;
    @Autowired private com.agafari.com.service.ScheduledChangeService scheduledChanges;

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
        admin = data.admin("r504a-admin");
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
        clock.reset();
    }

    // ---- setup: an active Stripe subscription, activated through the normal checkout and webhook ----

    private record Active(Tenant t, Paid p, String subscriptionId) {
    }

    private Active active(String label) throws Exception {
        Tenant t = data.tenant(label);
        jdbc.update("update business set country = 'US' where id = ?", t.businessId());
        String sessionRef = StripeFixtures.id("cs");
        stub.on("POST", "/v1/checkout/sessions", c -> StripeStub.ok(StripeFixtures.createdSession(sessionRef)));
        assertThat(mockMvc.perform(post("/api/billing/checkouts").contentType(MediaType.APPLICATION_JSON).content("{\"priceId\":\"" + priceId + "\"}")
                .header("Idempotency-Key", "r504a-" + KEYS.incrementAndGet()).header("Authorization", data.bearer(t))).andReturn().getResponse().getStatus()).isEqualTo(201);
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

    private int cancel(Active a) throws Exception {
        return mockMvc.perform(post("/api/billing/subscription/cancel").header("Authorization", data.bearer(a.t()))).andReturn().getResponse().getStatus();
    }

    private int resume(Active a) throws Exception {
        return mockMvc.perform(delete("/api/billing/subscription/scheduled-change").header("Authorization", data.bearer(a.t()))).andReturn().getResponse().getStatus();
    }

    /** Runs this subscription's queued sync jobs in order, as the job runner would (outside any transaction); returns how many. */
    private int runSyncJobs(Active a) {
        int ran = 0;
        for (int guard = 0; guard < 10; guard++) {
            List<Map<String, Object>> jobs = jdbc.queryForList("select id, payload::text as payload from job where type = ? and status = 'PENDING' and payload->>'subscriptionId' = ? "
                    + "order by created_at, id", ProviderCancellationSyncHandler.TYPE, a.subscriptionId());
            if (jobs.isEmpty()) return ran;
            for (Map<String, Object> j : jobs) {
                sync.handle(mapper.readValue((String) j.get("payload"), ProviderCancellationSyncHandler.Payload.class));
                jdbc.update("update job set status = 'DONE', finished_at = now() where id = ?", j.get("id"));
                ran++;
            }
        }
        return ran;
    }

    private List<StripeStub.Call> posts(Active a) {
        return stub.calls("POST", "/v1/subscriptions/" + a.p().subscriptionRef);
    }

    private int audits(String action, Active a) {
        return jdbc.queryForObject("select count(*) from admin_audit_event where action = ? and target_id = ?", Integer.class, action, a.p().subscriptionRef);
    }

    private String finding(Active a) {
        List<String> d = jdbc.queryForList("select detail from admin_audit_event where action = ? and target_id = ? order by occurred_at desc limit 1", String.class, NOT_SYNCED,
                a.p().subscriptionRef);
        return d.isEmpty() ? null : d.get(0);
    }

    private Map<String, Object> row(Active a) {
        return jdbc.queryForMap("select status, period_end, ended_reason from business_subscription where id = ?", a.subscriptionId());
    }

    private void assertNoMoneyMoved(Active a) {
        assertThat(stub.calls()).as("no refund, charge, invoice or immediate cancel").noneMatch(c -> c.path().startsWith("/v1/refunds") || ("POST".equals(c.method())
                && c.path().startsWith("/v1/invoices")) || "DELETE".equals(c.method()));
        assertThat(jdbc.queryForObject("select count(*) from refund_request r join payment p on p.id = r.payment_id where p.business_id = ?", Integer.class, a.t().businessId())).isZero();
        assertThat(jdbc.queryForObject("select count(*) from payment where business_id = ?", Integer.class, a.t().businessId())).isEqualTo(1);
    }

    // ---- cancel ----

    @Test
    void cancellingKeepsThePaidPeriodAndSetsCancelAtPeriodEndOnceThroughTheJob() throws Exception {
        Active a = active("r504a-cancel");
        Map<String, Object> before = row(a);

        assertThat(cancel(a)).isEqualTo(201);
        assertThat(jdbc.queryForObject("select count(*) from job where type = ? and payload->>'subscriptionId' = ?", Integer.class, ProviderCancellationSyncHandler.TYPE,
                a.subscriptionId())).as("queued durably with the cancellation").isEqualTo(1);
        assertThat(posts(a)).as("never inside the request").isEmpty();

        runSyncJobs(a);

        assertThat(posts(a)).singleElement().satisfies(c -> assertThat(c.params()).containsEntry("cancel_at_period_end", true).containsEntry("proration_behavior", "none"));
        assertThat(stub.calls("GET", "/v1/subscriptions/" + a.p().subscriptionRef)).as("re-fetched first").isNotEmpty();
        assertThat(audits(SET, a)).isEqualTo(1);
        assertThat(row(a)).as("access continues through period_end").isEqualTo(before).containsEntry("status", "ACTIVE");
        assertNoMoneyMoved(a);
    }

    @Test
    void duplicateCancelRequestsConvergeToOneChange() throws Exception {
        Active a = active("r504a-dup");
        assertThat(cancel(a)).isEqualTo(201);
        assertThat(cancel(a)).as("a second request supersedes the first").isBetween(200, 201);

        assertThat(runSyncJobs(a)).isEqualTo(2);

        assertThat(posts(a)).as("the second run finds Stripe already right").hasSize(1);
    }

    @Test
    void aTimeoutIsRetriedWithTheSameKeyAndTheRetryReFetchesFirst() throws Exception {
        Active a = active("r504a-timeout");
        cancel(a);
        Map<String, Object> job = jdbc.queryForMap("select id, payload::text as payload from job where type = ? and payload->>'subscriptionId' = ?", ProviderCancellationSyncHandler.TYPE,
                a.subscriptionId());
        ProviderCancellationSyncHandler.Payload payload = mapper.readValue((String) job.get("payload"), ProviderCancellationSyncHandler.Payload.class);
        stub.on("POST", "/v1/subscriptions/" + a.p().subscriptionRef, c -> {
            a.p().subscription.put("cancel_at_period_end", true); // Stripe applied it, but the answer was lost
            a.p().subscription.put("cancel_at", a.p().periodEnd);
            return StripeStub.timeout();
        });

        assertThatThrownBy(() -> sync.handle(payload)).isInstanceOf(TransientJobException.class);
        sync.handle(payload); // the retry

        assertThat(posts(a)).as("the retry re-fetched and found it done").hasSize(1);
        assertThat(audits(SET, a)).isZero();
        assertThat(finding(a)).isNull();
    }

    // ---- resume ----

    @Test
    void resumeClearsTheScheduledEndAgafariSet() throws Exception {
        Active a = active("r504a-resume");
        cancel(a);
        runSyncJobs(a);

        assertThat(resume(a)).isEqualTo(204);
        runSyncJobs(a);

        assertThat(posts(a)).hasSize(2);
        assertThat(posts(a).get(1).params()).containsEntry("cancel_at_period_end", false).containsEntry("proration_behavior", "none");
        assertThat(a.p().subscription.get("cancel_at_period_end")).isEqualTo(false);
        assertThat(row(a)).containsEntry("status", "ACTIVE");
        assertNoMoneyMoved(a);
    }

    @Test
    void cancelThenResumeBeforeTheJobsRunChangesNothingAtStripe() throws Exception {
        Active a = active("r504a-quick");
        cancel(a);
        resume(a);

        runSyncJobs(a);

        assertThat(posts(a)).as("out of order: each run reads the current intent").isEmpty();
    }

    @Test
    void anOwnerChangingTheirMindDuringTheCallIsFollowedByAnotherRun() throws Exception {
        Active a = active("r504a-race");
        cancel(a);
        stub.on("POST", "/v1/subscriptions/" + a.p().subscriptionRef, c -> {
            boolean wanted = Boolean.TRUE.equals(c.params().get("cancel_at_period_end"));
            if (wanted) {
                try {
                    assertThat(resume(a)).isEqualTo(204); // while Stripe is applying the cancellation
                    // the resume's own job runs at once, on another worker, before this call lands: it re-fetches, finds Stripe still
                    // without a scheduled end, and has nothing to do. Only the re-check after this call can then notice the disagreement.
                    Map<String, Object> second = jdbc.queryForMap("select id, payload::text as payload from job where type = ? and status = 'PENDING' "
                            + "and payload->>'subscriptionId' = ? order by created_at desc, id limit 1", ProviderCancellationSyncHandler.TYPE, a.subscriptionId());
                    sync.handle(mapper.readValue((String) second.get("payload"), ProviderCancellationSyncHandler.Payload.class));
                    jdbc.update("update job set status = 'DONE', finished_at = now() where id = ?", second.get("id"));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
            a.p().subscription.put("cancel_at_period_end", wanted);
            a.p().subscription.put("cancel_at", wanted ? a.p().periodEnd : null);
            return StripeStub.ok(StripeFixtures.json(a.p().subscription));
        });

        runSyncJobs(a);

        assertThat(posts(a)).extracting(c -> c.params().get("cancel_at_period_end")).containsExactly(true, false);
        assertThat(a.p().subscription.get("cancel_at_period_end")).as("converged to the owner's last choice").isEqualTo(false);
    }

    @Test
    void resumeIsRefusedOnceThePlanIsNoLongerOffered() throws Exception {
        Active a = active("r504a-b6");
        cancel(a);
        runSyncJobs(a);
        int version = jdbc.queryForObject("select max(version) from monetization_config", Integer.class) + 1;
        jdbc.update("insert into monetization_config (version, setting, model_2_enabled, model_3_enabled, model_4_enabled, effective_from, created_at, created_by_user_id) "
                + "values (?, 'SETTING_2', true, true, false, now() - interval '1 second', now(), ?)", version, admin.getId());
        // monetization_config is append-only; the per-test reset truncates it

        assertThat(resume(a)).as("B6: a discontinued plan never renews").isBetween(400, 499);
        assertThat(jdbc.queryForObject("select count(*) from scheduled_change where from_subscription_id = ? and kind = 'CANCEL' and status = 'PENDING'", Integer.class,
                a.subscriptionId())).isEqualTo(1);
        assertThat(runSyncJobs(a)).isZero();
    }

    @Test
    void aScheduledEndAgafariNeverSetIsNotClearedAndIsReported() throws Exception {
        Active a = active("r504a-elsewhere");
        cancel(a);
        a.p().subscription.put("cancel_at_period_end", true); // set at Stripe by someone else before our job ran
        a.p().subscription.put("cancel_at", a.p().periodEnd);
        resume(a);

        runSyncJobs(a);

        assertThat(posts(a)).isEmpty();
        assertThat(finding(a)).startsWith("CANCELLATION_NOT_SET_BY_AGAFARI");
    }

    @Test
    void aDatedCancellationSetElsewhereIsReportedNeverOverwritten() throws Exception {
        Active a = active("r504a-dated");
        a.p().subscription.put("cancel_at", a.p().periodEnd - 86_400);
        cancel(a);

        runSyncJobs(a);

        assertThat(posts(a)).isEmpty();
        assertThat(finding(a)).startsWith("DATED_CANCELLATION_SET_ELSEWHERE");
    }

    // ---- ownership and safety ----

    @Test
    void anotherRestaurantsCustomerIsNeverChanged() throws Exception {
        Active a = active("r504a-owner");
        a.p().subscription.put("customer", "cus_synthetic_someone_else");
        cancel(a);

        runSyncJobs(a);

        assertThat(posts(a)).isEmpty();
        assertThat(finding(a)).startsWith("OWNERSHIP_NOT_PROVEN");
    }

    @Test
    void aSubscriptionHeldByAnotherRestaurantsRowIsNeverChanged() throws Exception {
        Active a = active("r504a-shared");
        Active b = active("r504a-shared-b");
        jdbc.execute("alter table business_subscription disable trigger user");
        try {
            jdbc.update("update business_subscription set provider_subscription_ref = ? where id = ?", a.p().subscriptionRef, b.subscriptionId());
        } catch (RuntimeException constrained) {
            jdbc.execute("alter table business_subscription enable trigger user");
            return; // the database already makes a shared reference impossible; ownership is then proven by the customer check alone
        }
        jdbc.execute("alter table business_subscription enable trigger user");
        cancel(a);

        runSyncJobs(a);

        assertThat(posts(a)).isEmpty();
        assertThat(finding(a)).startsWith("OWNERSHIP_NOT_PROVEN");
    }

    @Test
    void aLiveModeOrPeriodMismatchedSubscriptionIsNeverChanged() throws Exception {
        Active live = active("r504a-live");
        live.p().subscription.put("livemode", true);
        cancel(live);
        runSyncJobs(live);
        assertThat(posts(live)).isEmpty();
        assertThat(finding(live)).startsWith("LIVE_MODE_OBJECT");

        Active shifted = active("r504a-period");
        shifted.p().item().put("current_period_end", shifted.p().periodEnd + 86_400); // Stripe would end a day later than Agafari
        cancel(shifted);
        runSyncJobs(shifted);
        assertThat(posts(shifted)).isEmpty();
        assertThat(finding(shifted)).startsWith("PERIOD_END_MISMATCH");
    }

    // ---- the period end: Stripe's deletion is the owner's cancellation, never a failed payment ----

    @Test
    void stripesDeletionAtThePeriodEndEndsTheRowAsCancelledNotAsAFailedPayment() throws Exception {
        Active a = active("r504a-end");
        cancel(a);
        runSyncJobs(a);
        clock.setOffset(Duration.between(Instant.now(), Instant.ofEpochSecond(a.p().periodEnd).plusSeconds(120)));
        a.p().subscription.put("status", "canceled");
        a.p().subscription.put("ended_at", a.p().periodEnd);
        a.p().subscription.put("canceled_at", a.p().periodEnd);

        String event = StripeFixtures.event("customer.subscription.deleted", Map.of("id", a.p().subscriptionRef, "object", "subscription"));
        assertThat(outcomes.process(deliver(event))).isEqualTo(PaymentOutcomeService.Result.PROCESSED);

        Map<String, Object> r = row(a);
        assertThat(r).containsEntry("status", "EXPIRED").containsEntry("ended_reason", "CANCELLED");
        assertThat(jdbc.queryForObject("select status from scheduled_change where from_subscription_id = ? and kind = 'CANCEL'", String.class, a.subscriptionId())).isEqualTo("APPLIED");
        assertThat(jdbc.queryForObject("select count(*) from billing_exception where business_id = ?", Integer.class, a.t().businessId())).isZero();
        assertThat(jdbc.queryForObject("select count(*) from admin_audit_event where action = 'PROVIDER_SUBSCRIPTION_ENDED_AS_CANCELLED' and target_id = ?", Integer.class,
                a.p().subscriptionRef)).isEqualTo(1);
        assertNoMoneyMoved(a);
    }

    @Test
    void resumeAfterThePeriodEndIsRefused() throws Exception {
        Active a = active("r504a-late");
        cancel(a);
        runSyncJobs(a);
        clock.setOffset(Duration.between(Instant.now(), Instant.ofEpochSecond(a.p().periodEnd).plusSeconds(60)));

        assertThat(resume(a)).isBetween(400, 499);
        assertThat(runSyncJobs(a)).isZero();
        assertThat(posts(a)).hasSize(1);
    }
}

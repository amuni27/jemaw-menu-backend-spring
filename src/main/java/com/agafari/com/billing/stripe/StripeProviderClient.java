package com.agafari.com.billing.stripe;

import com.agafari.com.billing.Currency;
import com.agafari.com.billing.Money;
import com.agafari.com.billing.PaymentMetadata;
import com.agafari.com.billing.PriceInterval;
import com.agafari.com.billing.port.ExpireResult;
import com.agafari.com.billing.port.GuardedProviderClient;
import com.agafari.com.billing.port.ListingIncompleteException;
import com.agafari.com.billing.port.ProviderBilling;
import com.agafari.com.billing.port.ProviderCapabilities;
import com.agafari.com.billing.port.ProviderInvoiceState;
import com.agafari.com.billing.port.ProviderPortalSession;
import com.agafari.com.billing.port.ProviderSubscriptionSnapshot;
import com.agafari.com.billing.port.ProviderPaymentStatus;
import com.agafari.com.billing.port.ProviderRecord;
import com.agafari.com.billing.port.ProviderRefund;
import com.agafari.com.billing.port.ProviderRejectedException;
import com.agafari.com.billing.port.ProviderSession;
import com.agafari.com.billing.port.ProviderSessionRequest;
import com.agafari.com.billing.port.ProviderSubscriptionState;
import com.agafari.com.billing.port.ProviderTimeoutException;
import com.agafari.com.billing.port.RecordType;
import com.agafari.com.billing.port.RefundSubmission;
import com.agafari.com.billing.port.RotatingSignatureVerifier;
import com.agafari.com.billing.port.SignatureVerifier;
import com.agafari.com.billing.port.SubscriptionCancelResult;
import com.agafari.com.billing.port.VerifiedPayment;
import com.stripe.Stripe;
import com.stripe.StripeClient;
import com.stripe.exception.ApiConnectionException;
import com.stripe.exception.InvalidRequestException;
import com.stripe.exception.RateLimitException;
import com.stripe.exception.StripeException;
import com.stripe.model.Charge;
import com.stripe.model.Event;
import com.stripe.model.Invoice;
import com.stripe.model.InvoiceLineItem;
import com.stripe.model.InvoicePayment;
import com.stripe.model.PaymentIntent;
import com.stripe.model.Refund;
import com.stripe.model.StripeCollection;
import com.stripe.model.Subscription;
import com.stripe.model.SubscriptionItem;
import com.stripe.model.checkout.Session;
import com.stripe.net.HttpClient;
import com.stripe.net.RequestOptions;
import com.stripe.param.EventListParams;
import com.stripe.param.InvoiceListParams;
import com.stripe.param.InvoiceRetrieveParams;
import com.stripe.param.PaymentIntentRetrieveParams;
import com.stripe.param.RefundCreateParams;
import com.stripe.param.RefundListParams;
import com.stripe.param.SubscriptionCancelParams;
import com.stripe.param.checkout.SessionCreateParams;
import com.stripe.param.checkout.SessionListParams;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * AGF SUB-R5-01/R5-02 (BD-13): the Stripe adapter behind {@code PaymentProviderClient}. Every call goes through
 * {@link GuardedProviderClient}, so none can run inside a transaction; SDK types never leave {@code billing.stripe}.
 *
 * <p>R5-02 implements Agafari-initiated initial checkout: session creation and expiry, webhook signatures, the re-fetch of a
 * first invoice (PO U1, D6) and the subscription re-fetch and immediate cancellation behind D4. R5-03 adds provider-initiated
 * renewals ({@code subscription_cycle} invoices, identified by their subscription) and the invoice and subscription state
 * re-fetches behind dunning and deletion. R5-05 adds refund submission and lookup (never settlement). R5-06 adds payment
 * discovery for reconciliation from {@code invoice.paid} events (never evidence); plan changes are R5-04.
 *
 * <p><b>Capabilities</b> (each from Stripe's API reference for API {@code 2026-10-28.endive}, recorded in the R5-02 report):
 * <ul>
 *   <li>{@code idempotentCreate}, window 24 h: POST requests accept idempotency keys, which may be pruned once at least
 *   24 hours old;</li>
 *   <li>{@code sessionExpire}: {@code POST /v1/checkout/sessions/{id}/expire};</li>
 *   <li>{@code cancelSubscription}: {@code DELETE /v1/subscriptions/{id}} cancels immediately ({@code invoice_now} and
 *   {@code prorate} false), idempotent by definition;</li>
 *   <li>{@code idempotentRefund} (R5-05): {@code POST /v1/refunds} takes an idempotency key, with the same 24 hour window;</li>
 *   <li>{@code refundLookup} (R5-05): {@code GET /v1/refunds?payment_intent=…} lists a PaymentIntent's refunds, each with the
 *   metadata it was created with.</li>
 * </ul>
 */
public final class StripeProviderClient extends GuardedProviderClient {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(StripeProviderClient.class);

    public static final String PROVIDER = "STRIPE";
    static final Duration MIN_SESSION_LIFETIME = Duration.ofMinutes(30); // Stripe: expires_at 30 min .. 24 h from creation
    static final Duration MAX_SESSION_LIFETIME = Duration.ofHours(24);
    static final String META_CHECKOUT = PaymentMetadata.CHECKOUT_ID;
    static final String META_BUSINESS = PaymentMetadata.BUSINESS_ID;
    private static final ProviderCapabilities CAPABILITIES = new ProviderCapabilities(true, true, true, Duration.ofHours(24), true, true);

    private final StripeClient stripe; // never exposed
    private final StripeCredentials credentials;
    private final StripeSettings settings;
    private final Clock clock;
    private final SignatureVerifier verifier;
    private final String expectedAccountId; // AGF gate 8: null or malformed refuses every Stripe call
    private volatile boolean accountVerified;
    private volatile String accountMismatch; // set once; final until a restart (fail-closed)

    StripeProviderClient(StripeCredentials credentials) {
        this(credentials, new StripeSettings(null, null, null), null, null, Clock.systemUTC());
    }

    /**
     * @param expectedAccountId the Stripe account the key must belong to (gate 8); checked lazily before the first Stripe call
     * @param http null for Stripe's own HTTP client; tests pass a stub so no network call is ever made
     */
    StripeProviderClient(StripeCredentials credentials, StripeSettings settings, String expectedAccountId, HttpClient http, Clock clock) {
        this.credentials = credentials;
        this.settings = settings;
        this.expectedAccountId = expectedAccountId;
        this.clock = clock;
        StripeClient.StripeClientBuilder builder = StripeClient.builder().setApiKey(credentials.secretKey()).setMaxNetworkRetries(0) // the job runner retries
                .setConnectTimeout(10_000).setReadTimeout(30_000);
        if (http != null) builder.setHttpClient(http);
        this.stripe = builder.build();
        SignatureVerifier previous = credentials.previousWebhookSecret().map(s -> (SignatureVerifier) new StripeSignatureVerifier(s, clock, expectedAccountId)).orElse(null);
        this.verifier = new RotatingSignatureVerifier(new StripeSignatureVerifier(credentials.webhookSecret(), clock, expectedAccountId), previous);
    }

    /** The Stripe API version this SDK release is pinned to (a plain string; no SDK type escapes). */
    public static String apiVersion() {
        return Stripe.API_VERSION;
    }

    /** The SDK release in use. */
    public static String sdkVersion() {
        return Stripe.VERSION;
    }

    boolean sdkClientReady() {
        return stripe != null;
    }

    StripeSettings settings() {
        return settings;
    }

    String expectedAccountId() {
        return expectedAccountId;
    }

    // ---- AGF gate 8: account identity (G8-A) and the configured price (G8-C) ----

    /**
     * Before any Stripe operation: the key must belong to the expected account. Checked once (GET /v1/account) and remembered
     * only when it matches. A mismatch refuses every later call until a restart; a failed check refuses this call and is tried
     * again next time (a network failure stays retryable). Fail-closed throughout: nothing else reaches Stripe unverified.
     */
    private void requireAccount() {
        if (accountVerified) return;
        String mismatch = accountMismatch;
        if (mismatch != null) throw new ProviderRejectedException(mismatch);
        if (StripeAccountIdentity.problem(expectedAccountId) != null) {
            throw new ProviderRejectedException("No valid expected Stripe account is configured (" + StripeAccountIdentity.PROPERTY + "); every Stripe call is refused");
        }
        synchronized (this) {
            if (accountVerified) return;
            if (accountMismatch != null) throw new ProviderRejectedException(accountMismatch);
            com.stripe.model.Account account;
            try {
                account = stripe.v1().accounts().retrieveCurrent();
            } catch (StripeException e) {
                RuntimeException mapped = map("account verification", e);
                if (mapped instanceof ProviderTimeoutException) throw mapped;
                throw new ProviderRejectedException("The Stripe account couldn't be verified (" + e.getClass().getSimpleName()
                        + (e.getCode() == null ? "" : ", " + e.getCode()) + "); the call is refused");
            }
            String actual = account == null ? null : account.getId();
            if (actual == null || actual.isBlank()) throw new ProviderRejectedException("Stripe returned no account id; the account couldn't be verified and the call is refused");
            if (!expectedAccountId.equals(actual)) {
                accountMismatch = "The Stripe key belongs to account " + actual + ", not the expected account " + expectedAccountId
                        + "; every Stripe call is refused until the configuration is corrected and the service restarted";
                log.error("event=billing.stripe_account_mismatch expected={} actual={}", expectedAccountId, actual);
                throw new ProviderRejectedException(accountMismatch);
            }
            accountVerified = true;
            log.info("event=billing.stripe_account_verified account={}", actual);
        }
    }

    /** G8-C: the session's Price must be in this account and match the server's amount, currency and interval exactly. */
    private void requirePrice(ProviderSessionRequest r) {
        String ref = r.providerPriceRef();
        com.stripe.model.Price price;
        try {
            price = stripe.v1().prices().retrieve(ref);
        } catch (StripeException e) {
            RuntimeException mapped = map("price lookup", e);
            if (mapped instanceof ProviderTimeoutException) throw mapped;
            throw new ProviderRejectedException("The configured Stripe price " + ref + " isn't available in the expected account (" + e.getClass().getSimpleName()
                    + (e.getCode() == null ? "" : ", " + e.getCode()) + "); no session is created");
        }
        String problem = priceProblem(price, ref, r);
        if (problem != null) {
            log.error("event=billing.stripe_price_mismatch price={} problem={}", ref, problem);
            throw new ProviderRejectedException("The configured Stripe price " + ref + " doesn't match the server's price: " + problem + "; no session is created");
        }
    }

    private static String priceProblem(com.stripe.model.Price p, String ref, ProviderSessionRequest r) {
        if (p == null || !ref.equals(p.getId())) return "Stripe returned another price";
        if (Boolean.TRUE.equals(p.getLivemode())) return "it is a live-mode price";
        if (!Boolean.TRUE.equals(p.getActive())) return "it is archived";
        if (!"recurring".equals(p.getType()) || p.getRecurring() == null) return "it isn't a recurring price";
        // the authentic 2026-10-28.endive Price omits billing_scheme; a tiered price says so and has no unit_amount (refused below)
        if (p.getBillingScheme() != null && !"per_unit".equals(p.getBillingScheme())) return "it isn't priced per unit";
        if ("inclusive".equals(p.getTaxBehavior())) return "it includes tax (tax is off, AD-16)";
        if (!r.amount().currency().name().equalsIgnoreCase(String.valueOf(p.getCurrency()))) return "another currency";
        if (!Objects.equals(p.getUnitAmount(), r.amount().minor())) return "another amount";
        com.stripe.model.Price.Recurring rec = p.getRecurring();
        String interval = r.interval() == PriceInterval.MONTH ? "month" : r.interval() == PriceInterval.YEAR ? "year" : null;
        if (interval == null || !interval.equals(rec.getInterval()) || !Objects.equals(rec.getIntervalCount(), 1L)) return "another billing interval";
        if (rec.getUsageType() != null && !"licensed".equals(rec.getUsageType())) return "it is metered";
        return null;
    }

    @Override
    protected ProviderCapabilities doCapabilities() {
        return CAPABILITIES;
    }

    // ---- checkout sessions ----

    @Override
    protected ProviderSession doCreateSession(ProviderSessionRequest r, String idempotencyKey) {
        String misconfigured = settings.problem();
        if (misconfigured != null) throw new ProviderRejectedException("Stripe checkout is not configured: " + misconfigured);
        if (r.providerPriceRef() == null || r.providerPriceRef().isBlank() || r.interval() == null) throw new ProviderRejectedException("The quoted price has no Stripe price");
        if (r.providerCustomerRef() != null) throw new ProviderRejectedException("A stored customer is never reused for an initial checkout (PO U5)");
        String checkout = r.metadata().get(META_CHECKOUT), business = r.metadata().get(META_BUSINESS);
        if (!r.checkoutId().equals(checkout) || !r.businessId().equals(business)) throw new ProviderRejectedException("The checkout metadata doesn't match the checkout");
        Instant now = clock.instant();
        if (r.expiresAt().isBefore(now.plus(MIN_SESSION_LIFETIME)) || r.expiresAt().isAfter(now.plus(MAX_SESSION_LIFETIME))) {
            throw new ProviderRejectedException("The checkout's remaining lifetime is outside Stripe's 30 minute to 24 hour window");
        }
        requireAccount(); // AGF gate 8: after the local checks, before the first Stripe call
        requirePrice(r); // AGF gate 8 (G8-C)
        SessionCreateParams params = SessionCreateParams.builder()
                .setMode(SessionCreateParams.Mode.SUBSCRIPTION)
                .addLineItem(SessionCreateParams.LineItem.builder().setPrice(r.providerPriceRef()).setQuantity(1L).build())
                .setSuccessUrl(settings.successUrl())
                .setCancelUrl(settings.cancelUrl())
                .setClientReferenceId(r.checkoutId())
                .putMetadata(META_CHECKOUT, r.checkoutId())
                .putMetadata(META_BUSINESS, r.businessId())
                // PO F2: the subscription (and so every future invoice) never carries the checkout identity
                .setSubscriptionData(SessionCreateParams.SubscriptionData.builder().putMetadata(META_BUSINESS, r.businessId()).build())
                .addAllowedPaymentMethodType(SessionCreateParams.AllowedPaymentMethodType.CARD) // PO D2
                .setAllowPromotionCodes(false) // PO Q4: the total equals the Agafari price
                .setAutomaticTax(SessionCreateParams.AutomaticTax.builder().setEnabled(false).build()) // PO Q4, AD-16 open
                .setExpiresAt(r.expiresAt().getEpochSecond())
                .build();
        Session session = call("checkout session creation", () -> stripe.v1().checkout().sessions().create(params, idempotent(idempotencyKey)));
        if (Boolean.TRUE.equals(session.getLivemode())) throw new ProviderRejectedException("A live-mode session is refused while the R5 gates are open");
        if (session.getId() == null || session.getUrl() == null) throw new ProviderRejectedException("Stripe returned no session or URL");
        return new ProviderSession(session.getId(), session.getUrl());
    }

    @Override
    protected ExpireResult doExpireSession(String sessionRef, String idempotencyKey) {
        requireAccount(); // AGF gate 8: after the local checks, before the first Stripe call
        Session session = call("checkout session lookup", () -> stripe.v1().checkout().sessions().retrieve(sessionRef));
        ExpireResult known = expireResult(session);
        if (known != null) return known;
        try {
            Session expired = stripe.v1().checkout().sessions().expire(sessionRef, idempotent(idempotencyKey));
            ExpireResult result = expireResult(expired);
            if (result != null) return result;
            throw new ProviderRejectedException("Stripe didn't expire the session");
        } catch (InvalidRequestException e) {
            // the session completed or expired meanwhile: the provider's current state decides
            ExpireResult after = expireResult(call("checkout session lookup", () -> stripe.v1().checkout().sessions().retrieve(sessionRef)));
            if (after != null) return after;
            throw rejected("checkout session expiry", e);
        } catch (StripeException e) {
            throw map("checkout session expiry", e);
        }
    }

    private static ExpireResult expireResult(Session s) {
        if ("complete".equals(s.getStatus())) return ExpireResult.ALREADY_COMPLETE;
        if ("expired".equals(s.getStatus())) return ExpireResult.EXPIRED;
        return null;
    }

    // ---- payment verification (PO U1, D6) ----

    /**
     * {@code providerRef} is the first invoice {@code in_…}. Only a {@code subscription_create} invoice that Stripe's own checkout
     * record links to one complete Agafari checkout carries Agafari metadata; any other invoice comes back without it, so the
     * core quarantines it (no ledger row, no refund). Evidence that doesn't qualify is reported, never smoothed over.
     */
    @Override
    protected VerifiedPayment doVerifyPayment(String providerRef) {
        if (providerRef == null || !providerRef.startsWith("in_")) throw new ProviderRejectedException("A Stripe payment is verified by its invoice");
        requireAccount(); // AGF gate 8: after the local checks, before the first Stripe call
        Invoice invoice = call("invoice lookup", () -> stripe.v1().invoices().retrieve(providerRef,
                InvoiceRetrieveParams.builder().addExpand("payments").addExpand("amount_paid_off_stripe").build(), RequestOptions.getDefault()));
        if (Boolean.TRUE.equals(invoice.getLivemode())) throw new ProviderRejectedException("A live-mode invoice is refused while the R5 gates are open");
        if (!providerRef.equals(invoice.getId())) throw new ProviderRejectedException("Stripe returned another invoice");
        switch (String.valueOf(invoice.getStatus())) {
            case "paid" -> {
                // continued below
            }
            case "draft", "open" -> {
                return new VerifiedPayment(providerRef, ProviderPaymentStatus.PENDING, null, null, Map.of());
            }
            default -> {
                return new VerifiedPayment(providerRef, ProviderPaymentStatus.FAILED, null, null, Map.of());
            }
        }
        Long paidAt = invoice.getStatusTransitions() == null ? null : invoice.getStatusTransitions().getPaidAt();
        Currency currency = currency(invoice.getCurrency());
        if (paidAt == null || currency == null || invoice.getAmountPaid() == null || invoice.getAmountPaid() <= 0) {
            return new VerifiedPayment(providerRef, ProviderPaymentStatus.PENDING, null, null, Map.of()); // not yet a usable payment
        }
        Money amount = new Money(invoice.getAmountPaid(), currency);
        Instant tPay = Instant.ofEpochSecond(paidAt);
        String subscription = subscriptionOf(invoice);
        // AGF SUB-R5-03: a provider-initiated renewal is identified by its subscription, never by a checkout (§37 Q7/F2)
        if (ProviderInvoiceState.RENEWAL_REASON.equals(invoice.getBillingReason()) && subscription != null) {
            return new VerifiedPayment(providerRef, ProviderPaymentStatus.SUCCEEDED, amount, tPay, Map.of(), renewalEvidence(invoice, subscription, amount));
        }
        if (!"subscription_create".equals(invoice.getBillingReason()) || subscription == null) {
            return new VerifiedPayment(providerRef, ProviderPaymentStatus.SUCCEEDED, amount, tPay, Map.of()); // D6: not an initial invoice → quarantine
        }
        Optional<Session> origin = checkoutOf(subscription, providerRef);
        if (origin.isEmpty()) return new VerifiedPayment(providerRef, ProviderPaymentStatus.SUCCEEDED, amount, tPay, Map.of()); // not correlated → quarantine
        Session session = origin.get();
        if (!"paid".equals(session.getPaymentStatus())) return new VerifiedPayment(providerRef, ProviderPaymentStatus.PENDING, null, null, Map.of());
        Map<String, String> metadata = Map.of(PaymentMetadata.CHECKOUT_ID, session.getMetadata().get(META_CHECKOUT), PaymentMetadata.BUSINESS_ID,
                session.getMetadata().get(META_BUSINESS), PaymentMetadata.PROVIDER_SESSION_REF, session.getId());
        return new VerifiedPayment(providerRef, ProviderPaymentStatus.SUCCEEDED, amount, tPay, metadata, evidence(invoice, subscription, amount));
    }

    /** The invoice-level part of PO U1, shared by initial and renewal invoices; {@code problem} is null when it qualifies. */
    private record ChargeCheck(String problem, InvoiceLineItem line, String price, String paymentIntentRef) {

        static ChargeCheck failed(String problem) {
            return new ChargeCheck(problem, null, null, null);
        }
    }

    /** PO U1: the invoice must represent exactly one successful, qualifying card payment for its whole amount. */
    private ChargeCheck chargeCheck(Invoice inv, Money amount) {
        long paid = amount.minor();
        if (!Objects.equals(inv.getTotal(), paid) || !zero(inv.getAmountRemaining()) || !zero(inv.getStartingBalance()) || !zero(inv.getAmountPaidOffStripe())
                || !zero(inv.getAmountOverpaid()) || !zero(inv.getPrePaymentCreditNotesAmount()) || !zero(inv.getPostPaymentCreditNotesAmount())) {
            return ChargeCheck.failed("the invoice isn't paid in full by one charge (credit, off-Stripe payment, balance or credit note)");
        }
        if (inv.getTotalTaxes() != null && !inv.getTotalTaxes().isEmpty()) return ChargeCheck.failed("the invoice carries tax (tax is off, AD-16)");
        if (inv.getTotalDiscountAmounts() != null && inv.getTotalDiscountAmounts().stream().anyMatch(d -> d.getAmount() != null && d.getAmount() != 0)) {
            return ChargeCheck.failed("the invoice carries a discount");
        }
        List<InvoiceLineItem> lines = inv.getLines() == null ? List.of() : inv.getLines().getData();
        if (lines.size() != 1 || Boolean.TRUE.equals(inv.getLines().getHasMore())) return ChargeCheck.failed("the invoice doesn't have exactly one line");
        InvoiceLineItem line = lines.get(0);
        String price = line.getPricing() == null || line.getPricing().getPriceDetails() == null ? null : line.getPricing().getPriceDetails().getPrice();
        if (price == null || !Objects.equals(line.getQuantity(), 1L) || line.getPeriod() == null || line.getPeriod().getStart() == null || line.getPeriod().getEnd() == null
                || !Objects.equals(line.getAmount(), paid)) {
            return ChargeCheck.failed("the invoice line isn't one unit of one price for the whole amount");
        }
        // exactly one paid payment record; any other record must be cancelled (never ambiguous)
        List<InvoicePayment> payments = inv.getPayments() == null ? List.of() : inv.getPayments().getData();
        List<InvoicePayment> paidRecords = payments.stream().filter(p -> "paid".equals(p.getStatus())).toList();
        if (paidRecords.size() != 1 || payments.stream().anyMatch(p -> !"paid".equals(p.getStatus()) && !"canceled".equals(p.getStatus()))
                || (inv.getPayments() != null && Boolean.TRUE.equals(inv.getPayments().getHasMore()))) {
            return ChargeCheck.failed("the invoice doesn't have exactly one unambiguous paid payment record");
        }
        InvoicePayment record = paidRecords.get(0);
        if (record.getPayment() == null || !"payment_intent".equals(record.getPayment().getType()) || record.getPayment().getPaymentIntent() == null
                || !Objects.equals(record.getAmountPaid(), paid) || !amount.currency().name().equalsIgnoreCase(String.valueOf(record.getCurrency()))) {
            return ChargeCheck.failed("the paid record isn't one PaymentIntent for the whole amount");
        }
        String paymentIntentRef = record.getPayment().getPaymentIntent();
        PaymentIntent intent = call("payment intent lookup", () -> stripe.v1().paymentIntents().retrieve(paymentIntentRef,
                PaymentIntentRetrieveParams.builder().addExpand("latest_charge").build(), RequestOptions.getDefault()));
        Charge charge = intent.getLatestChargeObject();
        if (!"succeeded".equals(intent.getStatus()) || !Objects.equals(intent.getAmountReceived(), paid) || Boolean.TRUE.equals(intent.getLivemode())
                || !amount.currency().name().equalsIgnoreCase(String.valueOf(intent.getCurrency()))) {
            return ChargeCheck.failed("the PaymentIntent didn't succeed for the whole amount");
        }
        if (charge == null || !"succeeded".equals(charge.getStatus()) || !Boolean.TRUE.equals(charge.getPaid()) || !Boolean.TRUE.equals(charge.getCaptured())
                || Boolean.TRUE.equals(charge.getRefunded()) || !Objects.equals(charge.getAmount(), paid) || charge.getPaymentMethodDetails() == null
                || !"card".equals(charge.getPaymentMethodDetails().getType())) {
            return ChargeCheck.failed("the charge isn't one captured, unrefunded card charge for the whole amount");
        }
        return new ChargeCheck(null, line, price, paymentIntentRef);
    }

    /** The monthly or yearly interval of a single-unit recurring price, or null. */
    private static PriceInterval interval(SubscriptionItem item) {
        return item.getPrice() == null || item.getPrice().getRecurring() == null || !Objects.equals(item.getPrice().getRecurring().getIntervalCount(), 1L)
                ? null : switch (String.valueOf(item.getPrice().getRecurring().getInterval())) {
                    case "month" -> PriceInterval.MONTH;
                    case "year" -> PriceInterval.YEAR;
                    default -> null;
                };
    }

    /** PO U1 for an initial invoice: the R5-02 rules, unchanged. */
    private ProviderBilling evidence(Invoice inv, String subscriptionRef, Money amount) {
        String ref = inv.getId();
        ChargeCheck charged = chargeCheck(inv, amount);
        if (charged.problem() != null) return ProviderBilling.notQualifying(ref, charged.problem());
        InvoiceLineItem line = charged.line();
        String price = charged.price();
        Subscription sub = call("subscription lookup", () -> stripe.v1().subscriptions().retrieve(subscriptionRef));
        List<SubscriptionItem> items = sub.getItems() == null ? List.of() : sub.getItems().getData();
        if (Boolean.TRUE.equals(sub.getLivemode()) || items.size() != 1 || !"active".equals(sub.getStatus()) || !Objects.equals(sub.getCustomer(), inv.getCustomer())) {
            return ProviderBilling.notQualifying(ref, "the subscription isn't one active test-mode item of this customer");
        }
        SubscriptionItem item = items.get(0);
        PriceInterval interval = interval(item);
        if (interval == null || !price.equals(item.getPrice().getId()) || !Objects.equals(item.getQuantity(), 1L)) {
            return ProviderBilling.notQualifying(ref, "the subscription item isn't the invoiced monthly or yearly price");
        }
        // PO Q2: the invoice line's service period is authoritative, and must be the subscription's current period
        if (!Objects.equals(item.getCurrentPeriodStart(), line.getPeriod().getStart()) || !Objects.equals(item.getCurrentPeriodEnd(), line.getPeriod().getEnd())) {
            return ProviderBilling.notQualifying(ref, "the invoice period isn't the subscription's current period");
        }
        return new ProviderBilling(ref, subscriptionRef, inv.getCustomer(), price, interval, Instant.ofEpochSecond(line.getPeriod().getStart()),
                Instant.ofEpochSecond(line.getPeriod().getEnd()), charged.paymentIntentRef(), null);
    }

    /**
     * AGF SUB-R5-03 (addendum §1, §2): PO U1 for a renewal invoice. The invoice-level rules are the initial ones. The
     * subscription is re-fetched only to confirm it is this customer's single item of the invoiced price; its status and
     * {@code current_period_*} are <b>not</b> evidence (a recovered or later-cancelled subscription can have paid this invoice), and
     * the invoice line's period is the paid period. The core matches the subscription to exactly one Agafari row.
     */
    private ProviderBilling renewalEvidence(Invoice inv, String subscriptionRef, Money amount) {
        String ref = inv.getId(), customer = inv.getCustomer();
        ChargeCheck charged = chargeCheck(inv, amount);
        if (charged.problem() != null) return ProviderBilling.renewalNotQualifying(ref, subscriptionRef, customer, charged.problem());
        Subscription sub = call("subscription lookup", () -> stripe.v1().subscriptions().retrieve(subscriptionRef));
        List<SubscriptionItem> items = sub.getItems() == null ? List.of() : sub.getItems().getData();
        if (Boolean.TRUE.equals(sub.getLivemode()) || items.size() != 1 || !subscriptionRef.equals(sub.getId()) || customer == null || !customer.equals(sub.getCustomer())) {
            return ProviderBilling.renewalNotQualifying(ref, subscriptionRef, customer, "the subscription isn't one test-mode item of this customer");
        }
        SubscriptionItem item = items.get(0);
        PriceInterval interval = interval(item);
        if (interval == null || !charged.price().equals(item.getPrice().getId()) || !Objects.equals(item.getQuantity(), 1L)) {
            return ProviderBilling.renewalNotQualifying(ref, subscriptionRef, customer, "the subscription item isn't the invoiced monthly or yearly price");
        }
        InvoiceLineItem line = charged.line();
        if (line.getPeriod().getEnd() <= line.getPeriod().getStart()) return ProviderBilling.renewalNotQualifying(ref, subscriptionRef, customer, "the invoice period is empty");
        return ProviderBilling.renewal(ref, subscriptionRef, customer, charged.price(), interval, Instant.ofEpochSecond(line.getPeriod().getStart()),
                Instant.ofEpochSecond(line.getPeriod().getEnd()), charged.paymentIntentRef());
    }

    /** D6: Stripe's own record of which checkout created the subscription: exactly one complete session whose invoice is this one. */
    private Optional<Session> checkoutOf(String subscriptionRef, String invoiceRef) {
        List<Session> sessions = call("checkout session lookup", () -> stripe.v1().checkout().sessions().list(SessionListParams.builder().setSubscription(subscriptionRef).setLimit(2L).build()))
                .getData();
        if (sessions.size() != 1) return Optional.empty();
        Session s = sessions.get(0);
        Map<String, String> meta = s.getMetadata() == null ? Map.of() : s.getMetadata();
        boolean ok = "complete".equals(s.getStatus()) && "subscription".equals(s.getMode()) && invoiceRef.equals(s.getInvoice()) && !Boolean.TRUE.equals(s.getLivemode())
                && meta.get(META_CHECKOUT) != null && meta.get(META_BUSINESS) != null;
        return ok ? Optional.of(s) : Optional.empty();
    }

    private static String subscriptionOf(Invoice inv) {
        return inv.getParent() == null || inv.getParent().getSubscriptionDetails() == null ? null : inv.getParent().getSubscriptionDetails().getSubscription();
    }

    // ---- D4: the subscription a payment created ----

    @Override
    protected ProviderSubscriptionState doSubscriptionOfPayment(String providerPaymentRef) {
        Invoice inv;
        try {
            requireAccount(); // AGF gate 8: after the local checks, before the first Stripe call
            inv = stripe.v1().invoices().retrieve(providerPaymentRef);
        } catch (InvalidRequestException e) {
            if ("resource_missing".equals(e.getCode())) return new ProviderSubscriptionState(null, null, ProviderSubscriptionState.Status.NOT_FOUND, null, null, false, false);
            throw rejected("invoice lookup", e);
        } catch (StripeException e) {
            throw map("invoice lookup", e);
        }
        String subscriptionRef = subscriptionOf(inv);
        if (subscriptionRef == null) return new ProviderSubscriptionState(null, inv.getCustomer(), ProviderSubscriptionState.Status.NOT_FOUND, null, null, false, Boolean.TRUE.equals(inv.getLivemode()));
        Subscription sub = call("subscription lookup", () -> stripe.v1().subscriptions().retrieve(subscriptionRef));
        Optional<Session> origin = checkoutOf(subscriptionRef, providerPaymentRef);
        var open = call("open invoice lookup", () -> stripe.v1().invoices().list(InvoiceListParams.builder().setCustomer(sub.getCustomer())
                .setStatus(InvoiceListParams.Status.OPEN).setLimit(100L).build()));
        boolean others = Boolean.TRUE.equals(open.getHasMore()) || open.getData().stream().anyMatch(i -> !subscriptionRef.equals(subscriptionOf(i)));
        return new ProviderSubscriptionState(subscriptionRef, sub.getCustomer(), status(sub.getStatus()), origin.map(s -> s.getMetadata().get(META_CHECKOUT)).orElse(null),
                origin.map(s -> s.getMetadata().get(META_BUSINESS)).orElse(null), others, Boolean.TRUE.equals(sub.getLivemode()) || Boolean.TRUE.equals(inv.getLivemode()));
    }

    // ---- AGF SUB-R5-03: state re-fetches for renewal failure, dunning and deletion ----

    @Override
    protected ProviderInvoiceState doInvoiceState(String invoiceRef) {
        if (invoiceRef == null || !invoiceRef.startsWith("in_")) throw new ProviderRejectedException("Not a Stripe invoice");
        requireAccount(); // AGF gate 8: after the local checks, before the first Stripe call
        Invoice inv = call("invoice lookup", () -> stripe.v1().invoices().retrieve(invoiceRef));
        if (!invoiceRef.equals(inv.getId())) throw new ProviderRejectedException("Stripe returned another invoice");
        List<InvoiceLineItem> lines = inv.getLines() == null ? List.of() : inv.getLines().getData();
        InvoiceLineItem line = lines.size() == 1 && !Boolean.TRUE.equals(inv.getLines().getHasMore()) ? lines.get(0) : null;
        Instant start = line == null || line.getPeriod() == null || line.getPeriod().getStart() == null ? null : Instant.ofEpochSecond(line.getPeriod().getStart());
        Instant end = line == null || line.getPeriod() == null || line.getPeriod().getEnd() == null ? null : Instant.ofEpochSecond(line.getPeriod().getEnd());
        ProviderInvoiceState.Status status = switch (String.valueOf(inv.getStatus())) {
            case "draft" -> ProviderInvoiceState.Status.DRAFT;
            case "open" -> ProviderInvoiceState.Status.OPEN;
            case "paid" -> ProviderInvoiceState.Status.PAID;
            case "void" -> ProviderInvoiceState.Status.VOID;
            case "uncollectible" -> ProviderInvoiceState.Status.UNCOLLECTIBLE;
            default -> ProviderInvoiceState.Status.OTHER;
        };
        return new ProviderInvoiceState(invoiceRef, status, inv.getBillingReason(), subscriptionOf(inv), inv.getCustomer(), start, end, Boolean.TRUE.equals(inv.getAttempted()),
                Boolean.TRUE.equals(inv.getLivemode()));
    }

    @Override
    protected ProviderSubscriptionSnapshot doSubscriptionState(String subscriptionRef) {
        if (subscriptionRef == null || !subscriptionRef.startsWith("sub_")) throw new ProviderRejectedException("Not a Stripe subscription");
        requireAccount(); // AGF gate 8: after the local checks, before the first Stripe call
        Subscription sub = call("subscription lookup", () -> stripe.v1().subscriptions().retrieve(subscriptionRef));
        if (!subscriptionRef.equals(sub.getId())) throw new ProviderRejectedException("Stripe returned another subscription");
        Long ended = sub.getEndedAt() != null ? sub.getEndedAt() : sub.getCanceledAt();
        ProviderSubscriptionState.Status status = status(sub.getStatus());
        return new ProviderSubscriptionSnapshot(subscriptionRef, sub.getCustomer(), status,
                status == ProviderSubscriptionState.Status.CANCELED || status == ProviderSubscriptionState.Status.INCOMPLETE_EXPIRED ? (ended == null ? null : Instant.ofEpochSecond(ended)) : null,
                sub.getLatestInvoice(), Boolean.TRUE.equals(sub.getLivemode()));
    }

    /**
     * AGF SUB-R5-03-E (N5): {@code POST /v1/billing_portal/sessions} for the stored customer, with the PO-created,
     * card-update-only configuration and the configured return URL, nothing else. Settings are checked first; a live-mode
     * session is refused while the R5 gates are open. The URL is never logged (see {@link ProviderPortalSession}).
     */
    @Override
    protected ProviderPortalSession doCreatePortalSession(String customerRef) {
        String misconfigured = settings.portalProblem();
        if (misconfigured != null) throw new ProviderRejectedException("The Stripe Customer Portal is not configured: " + misconfigured);
        if (customerRef == null || !customerRef.startsWith("cus_")) throw new ProviderRejectedException("A portal session needs a Stripe customer");
        com.stripe.param.billingportal.SessionCreateParams params = com.stripe.param.billingportal.SessionCreateParams.builder()
                .setCustomer(customerRef).setConfiguration(settings.portalConfiguration()).setReturnUrl(settings.portalReturnUrl()).build();
        requireAccount(); // AGF gate 8: after the local checks, before the first Stripe call
        com.stripe.model.billingportal.Session session = call("portal session creation",
                () -> stripe.v1().billingPortal().sessions().create(params, idempotent(java.util.UUID.randomUUID().toString())));
        if (Boolean.TRUE.equals(session.getLivemode())) throw new ProviderRejectedException("A live-mode portal session is refused while the R5 gates are open");
        if (session.getUrl() == null || !customerRef.equals(session.getCustomer())) throw new ProviderRejectedException("Stripe returned no portal session for this customer");
        return new ProviderPortalSession(session.getUrl());
    }

    @Override
    protected SubscriptionCancelResult doCancelSubscription(String subscriptionRef) {
        try {
            requireAccount(); // AGF gate 8: after the local checks, before the first Stripe call
            Subscription cancelled = stripe.v1().subscriptions().cancel(subscriptionRef,
                    SubscriptionCancelParams.builder().setInvoiceNow(false).setProrate(false).build(), RequestOptions.getDefault()); // DELETE: no idempotency key (Stripe)
            if ("canceled".equals(cancelled.getStatus())) return SubscriptionCancelResult.CANCELLED;
            throw new ProviderRejectedException("Stripe didn't cancel the subscription");
        } catch (InvalidRequestException e) {
            Subscription now = call("subscription lookup", () -> stripe.v1().subscriptions().retrieve(subscriptionRef));
            if ("canceled".equals(now.getStatus())) return SubscriptionCancelResult.ALREADY_CANCELLED;
            throw rejected("subscription cancellation", e);
        } catch (StripeException e) {
            throw map("subscription cancellation", e);
        }
    }

    // ---- AGF SUB-R5-04-A: owner cancellation at period end and resume (PO B5) ----

    /** {@code GET /v1/subscriptions/{id}}: the scheduled-end state. The paid-through end is the subscription items' period end. */
    @Override
    protected com.agafari.com.billing.port.ProviderCancellation doPeriodEndCancellation(String subscriptionRef) {
        if (subscriptionRef == null || !subscriptionRef.startsWith("sub_")) throw new ProviderRejectedException("Not a Stripe subscription");
        requireAccount(); // AGF gate 8: after the local checks, before the first Stripe call
        Subscription sub = call("subscription lookup", () -> stripe.v1().subscriptions().retrieve(subscriptionRef));
        return cancellation(subscriptionRef, sub);
    }

    /**
     * {@code POST /v1/subscriptions/{id}} with {@code cancel_at_period_end} only, {@code proration_behavior=none} and the
     * caller's idempotency key: nothing is invoiced, charged, prorated or refunded. The answer must show the requested state.
     */
    @Override
    protected com.agafari.com.billing.port.ProviderCancellation doSetCancelAtPeriodEnd(String subscriptionRef, boolean cancel, String idempotencyKey) {
        if (subscriptionRef == null || !subscriptionRef.startsWith("sub_")) throw new ProviderRejectedException("Not a Stripe subscription");
        if (idempotencyKey == null || idempotencyKey.isBlank()) throw new ProviderRejectedException("A scheduled-end change needs an idempotency key");
        com.stripe.param.SubscriptionUpdateParams params = com.stripe.param.SubscriptionUpdateParams.builder().setCancelAtPeriodEnd(cancel)
                .setProrationBehavior(com.stripe.param.SubscriptionUpdateParams.ProrationBehavior.NONE).build();
        requireAccount(); // AGF gate 8
        Subscription sub = call("subscription scheduled-end change", () -> stripe.v1().subscriptions().update(subscriptionRef, params, idempotent(idempotencyKey)));
        com.agafari.com.billing.port.ProviderCancellation result = cancellation(subscriptionRef, sub);
        if (result.cancelAtPeriodEnd() != cancel) throw new ProviderRejectedException("Stripe didn't apply the requested scheduled end");
        return result;
    }

    private static com.agafari.com.billing.port.ProviderCancellation cancellation(String subscriptionRef, Subscription sub) {
        if (!subscriptionRef.equals(sub.getId())) throw new ProviderRejectedException("Stripe returned another subscription");
        Long periodEnd = null;
        if (sub.getItems() != null && sub.getItems().getData() != null) {
            for (SubscriptionItem item : sub.getItems().getData()) {
                if (item.getCurrentPeriodEnd() == null) continue;
                if (periodEnd != null && !periodEnd.equals(item.getCurrentPeriodEnd())) throw new ProviderRejectedException("The subscription's items disagree on the period end");
                periodEnd = item.getCurrentPeriodEnd();
            }
        }
        return new com.agafari.com.billing.port.ProviderCancellation(subscriptionRef, sub.getCustomer(), status(sub.getStatus()), Boolean.TRUE.equals(sub.getCancelAtPeriodEnd()),
                sub.getCancelAt() == null ? null : Instant.ofEpochSecond(sub.getCancelAt()), periodEnd == null ? null : Instant.ofEpochSecond(periodEnd),
                Boolean.TRUE.equals(sub.getLivemode()));
    }

    private static ProviderSubscriptionState.Status status(String s) {
        return switch (String.valueOf(s)) {
            case "active" -> ProviderSubscriptionState.Status.ACTIVE;
            case "past_due" -> ProviderSubscriptionState.Status.PAST_DUE;
            case "unpaid" -> ProviderSubscriptionState.Status.UNPAID;
            case "incomplete" -> ProviderSubscriptionState.Status.INCOMPLETE;
            case "canceled" -> ProviderSubscriptionState.Status.CANCELED;
            case "incomplete_expired" -> ProviderSubscriptionState.Status.INCOMPLETE_EXPIRED;
            default -> ProviderSubscriptionState.Status.OTHER;
        };
    }

    // ---- AGF SUB-R5-05: refund submission and lookup (PO R5-05-A: never settlement) ----

    static final String META_REFUND_REQUEST = "refund_request_id";
    private static final String REFUND_KEY_PREFIX = "refund:";

    /**
     * A full refund of the payment Agafari recorded by its invoice ({@code providerPaymentRef}), through the invoice's single
     * PaymentIntent. Before anything is created, every mandatory fact is proven from Stripe's current objects: the request's
     * own key and metadata; the account (gate 8); test mode; the original, paid invoice; one PaymentIntent and one captured,
     * succeeded card charge for exactly {@code amount} in its currency (PO U1); and a refundable balance of the whole amount
     * (nothing refunded, nothing disputed). A refund this request already made is returned as it is, so a same-key retry after
     * a lost answer never creates a second one. Anything not proven is a definite refusal ({@link ProviderRejectedException}),
     * which the core hands to an operator. An answer that isn't this request's refund is uncertain ({@link IllegalStateException}),
     * never success.
     */
    @Override
    protected RefundSubmission doSubmitRefund(String providerPaymentRef, Money amount, String idempotencyKey, Map<String, String> metadata) {
        String requestId = refundRequestOf(idempotencyKey, metadata);
        if (amount == null || amount.minor() <= 0) throw new ProviderRejectedException("A refund needs a positive amount");
        requireInvoiceRef(providerPaymentRef);
        requireAccount(); // AGF gate 8: after the local checks, before the first Stripe call
        Invoice invoice = refundableInvoice(providerPaymentRef);
        String paymentIntentRef = paymentIntentOf(invoice);
        if (paymentIntentRef == null) throw new ProviderRejectedException("The invoice doesn't have exactly one paid PaymentIntent; no refund is created");
        Optional<Refund> mine = ourRefund(paymentIntentRef, requestId);
        if (mine.isPresent()) return submitted(mine.get(), paymentIntentRef, requestId, amount); // made by an earlier attempt of this request
        ChargeCheck charged = chargeCheck(invoice, amount);
        if (charged.problem() != null) throw new ProviderRejectedException("The payment can't be refunded automatically: " + charged.problem());
        if (!paymentIntentRef.equals(charged.paymentIntentRef())) throw new ProviderRejectedException("The invoice's PaymentIntent changed; no refund is created");
        Charge charge = call("payment intent lookup", () -> stripe.v1().paymentIntents().retrieve(paymentIntentRef,
                PaymentIntentRetrieveParams.builder().addExpand("latest_charge").build(), RequestOptions.getDefault())).getLatestChargeObject();
        if (charge == null || !zero(charge.getAmountRefunded()) || Boolean.TRUE.equals(charge.getRefunded()) || Boolean.TRUE.equals(charge.getDisputed())) {
            throw new ProviderRejectedException("The charge has no refundable balance of the whole amount (already refunded, partly refunded or disputed)");
        }
        RefundCreateParams params = RefundCreateParams.builder().setPaymentIntent(paymentIntentRef).setAmount(amount.minor()).putMetadata(META_REFUND_REQUEST, requestId).build();
        Refund created = call("refund creation", () -> stripe.v1().refunds().create(params, idempotent(idempotencyKey)));
        return submitted(created, paymentIntentRef, requestId, amount);
    }

    /**
     * Presence only (BD-22): this request's refund of the invoice's PaymentIntent, found by its {@code refund_request_id}.
     * Empty only when Stripe's complete list has none of ours; anything that can't be read completely and unambiguously is
     * uncertain ({@link IllegalStateException}), never empty, so the core never mistakes it for "no refund".
     */
    @Override
    protected Optional<ProviderRefund> doFindRefund(String providerPaymentRef, String refundRequestId) {
        if (refundRequestId == null || refundRequestId.isBlank()) throw new ProviderRejectedException("A refund lookup needs the refund request");
        requireInvoiceRef(providerPaymentRef);
        requireAccount(); // AGF gate 8: after the local checks, before the first Stripe call
        Invoice invoice = refundableInvoice(providerPaymentRef);
        String paymentIntentRef = paymentIntentOf(invoice);
        if (paymentIntentRef == null) throw new IllegalStateException("The invoice doesn't have exactly one paid PaymentIntent; the refund lookup is inconclusive");
        return ourRefund(paymentIntentRef, refundRequestId).map(r -> {
            if ("failed".equals(r.getStatus()) || "canceled".equals(r.getStatus())) {
                throw new IllegalStateException("Stripe reports this request's refund " + r.getId() + " as " + r.getStatus() + "; it isn't recorded as present");
            }
            return new ProviderRefund(r.getId());
        });
    }

    /**
     * AGF SUB-R5-07 (S-B): the refund as Stripe holds it now, proven to refund the invoice Agafari recorded: gate 8 first, then
     * the refund itself, then the invoice (test mode, this invoice, paid) and its single paid PaymentIntent, which must be the
     * refund's. {@code succeeded} is SUCCEEDED; {@code failed} and {@code canceled} are FAILED; {@code pending} and
     * {@code requires_action} are PENDING. A refund of another payment is refused; anything unreadable is uncertain
     * ({@link IllegalStateException}); neither is ever a failed refund.
     */
    @Override
    protected com.agafari.com.billing.port.VerifiedRefund doVerifyRefund(String refundRef, String expectedPaymentRef) {
        if (refundRef == null || !(refundRef.startsWith("re_") || refundRef.startsWith("pyr_"))) throw new ProviderRejectedException("Not a Stripe refund reference");
        requireInvoiceRef(expectedPaymentRef);
        requireAccount(); // AGF gate 8: after the local checks, before the first Stripe call
        Refund r = call("refund lookup", () -> stripe.v1().refunds().retrieve(refundRef));
        if (r == null || !refundRef.equals(r.getId())) throw new IllegalStateException("Stripe returned another refund; the outcome is uncertain");
        String paymentIntentRef = paymentIntentOf(refundableInvoice(expectedPaymentRef));
        if (paymentIntentRef == null) throw new IllegalStateException("The invoice doesn't have exactly one paid PaymentIntent; the refund can't be verified");
        if (!paymentIntentRef.equals(r.getPaymentIntent())) throw new ProviderRejectedException("The refund isn't a refund of the expected invoice's PaymentIntent");
        Currency refundCurrency = currency(r.getCurrency());
        if (r.getAmount() == null || r.getAmount() <= 0 || refundCurrency == null) throw new IllegalStateException("Stripe's refund has no usable amount or currency");
        var status = switch (String.valueOf(r.getStatus())) {
            case "succeeded" -> com.agafari.com.billing.port.ProviderRefundStatus.SUCCEEDED;
            case "failed", "canceled" -> com.agafari.com.billing.port.ProviderRefundStatus.FAILED;
            case "pending", "requires_action" -> com.agafari.com.billing.port.ProviderRefundStatus.PENDING;
            default -> throw new IllegalStateException("Stripe reports a refund status Agafari doesn't know; the outcome is uncertain");
        };
        Instant created = r.getCreated() == null ? null : Instant.ofEpochSecond(r.getCreated());
        if (status == com.agafari.com.billing.port.ProviderRefundStatus.SUCCEEDED && created == null) throw new IllegalStateException("Stripe's refund has no time");
        return new com.agafari.com.billing.port.VerifiedRefund(r.getId(), expectedPaymentRef, status, new Money(r.getAmount(), refundCurrency), created,
                r.getMetadata() == null ? null : r.getMetadata().get(META_REFUND_REQUEST));
    }

    /** The request id the core's key ({@code refund:<id>}) and metadata (exactly {@code refund_request_id}) both carry. */
    private static String refundRequestOf(String idempotencyKey, Map<String, String> metadata) {
        String requestId = metadata == null || metadata.size() != 1 ? null : metadata.get(META_REFUND_REQUEST);
        if (requestId == null || requestId.isBlank() || !(REFUND_KEY_PREFIX + requestId).equals(idempotencyKey)) {
            throw new ProviderRejectedException("A refund needs its own key refund:<id> and only the refund_request_id metadata");
        }
        return requestId;
    }

    /** The original invoice as Stripe holds it now: this one, test mode, paid. */
    private static void requireInvoiceRef(String invoiceRef) {
        if (invoiceRef == null || !invoiceRef.startsWith("in_")) throw new ProviderRejectedException("A Stripe payment is refunded by its invoice");
    }

    private Invoice refundableInvoice(String invoiceRef) {
        Invoice inv = call("invoice lookup", () -> stripe.v1().invoices().retrieve(invoiceRef,
                InvoiceRetrieveParams.builder().addExpand("payments").addExpand("amount_paid_off_stripe").build(), RequestOptions.getDefault()));
        if (Boolean.TRUE.equals(inv.getLivemode())) throw new ProviderRejectedException("A live-mode invoice is refused while the R5 gates are open");
        if (!invoiceRef.equals(inv.getId())) throw new ProviderRejectedException("Stripe returned another invoice");
        if (!"paid".equals(inv.getStatus())) throw new ProviderRejectedException("The invoice isn't paid");
        return inv;
    }

    /** The PaymentIntent of the invoice's only paid payment record, or null when there isn't exactly one (never a guess). */
    private static String paymentIntentOf(Invoice inv) {
        List<InvoicePayment> payments = inv.getPayments() == null ? List.of() : inv.getPayments().getData();
        if (inv.getPayments() != null && Boolean.TRUE.equals(inv.getPayments().getHasMore())) return null;
        List<InvoicePayment> paid = payments.stream().filter(p -> "paid".equals(p.getStatus())).toList();
        if (paid.size() != 1 || paid.get(0).getPayment() == null || !"payment_intent".equals(paid.get(0).getPayment().getType())) return null;
        return paid.get(0).getPayment().getPaymentIntent();
    }

    /** This request's refund among the PaymentIntent's refunds: at most one, from a complete list, or uncertain. */
    private Optional<Refund> ourRefund(String paymentIntentRef, String requestId) {
        var page = call("refund lookup", () -> stripe.v1().refunds().list(RefundListParams.builder().setPaymentIntent(paymentIntentRef).setLimit(100L).build()));
        if (Boolean.TRUE.equals(page.getHasMore())) throw new IllegalStateException("The PaymentIntent has more refunds than one page; the refund lookup is inconclusive");
        List<Refund> ours = page.getData().stream().filter(r -> r.getMetadata() != null && requestId.equals(r.getMetadata().get(META_REFUND_REQUEST))).toList();
        if (ours.size() > 1) throw new IllegalStateException("Stripe holds " + ours.size() + " refunds for one refund request; the outcome is uncertain");
        return ours.stream().findFirst();
    }

    /** Stripe's answer must be this request's refund of this PaymentIntent for the whole amount; a failed one is definite. */
    private static RefundSubmission submitted(Refund r, String paymentIntentRef, String requestId, Money amount) {
        if (r == null || r.getId() == null || !(r.getId().startsWith("re_") || r.getId().startsWith("pyr_")) || !paymentIntentRef.equals(r.getPaymentIntent())
                || r.getMetadata() == null || !requestId.equals(r.getMetadata().get(META_REFUND_REQUEST)) || !Objects.equals(r.getAmount(), amount.minor())
                || !amount.currency().name().equalsIgnoreCase(String.valueOf(r.getCurrency()))) {
            throw new IllegalStateException("Stripe's answer isn't this request's refund of the whole amount; the outcome is uncertain");
        }
        if ("failed".equals(r.getStatus()) || "canceled".equals(r.getStatus())) {
            throw new ProviderRejectedException("Stripe reports the refund " + r.getId() + " as " + r.getStatus());
        }
        return new RefundSubmission(r.getId()); // SUBMITTED: never success, never settled (PO R5-05-A)
    }

    // ---- reconciliation listing (SUB-R5-06, PO option A) ----

    /** At most this many events are examined per listing; more means the listing is incomplete, never complete. */
    static final int LISTING_CEILING = 500;
    private static final long LISTING_PAGE = 100;
    static final String PAID_EVENT = "invoice.paid";
    /** The invoices the core can verify today: initial (D6) and renewal (R5-03). Plan changes (R5-04) and the rest are skipped. */
    static final java.util.Set<String> LISTED_BILLING_REASONS = java.util.Set.of("subscription_create", ProviderInvoiceState.RENEWAL_REASON);
    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();

    /**
     * Discovery only. Lists {@code invoice.paid} events created in {@code [since, now]}, so an invoice created earlier but paid
     * inside the window is found (an invoice listing can only filter by creation). Only each event's invoice id is used: the
     * core re-fetches every invoice through {@link #verifyPayment} before anything changes, and neither the event's time nor
     * its payload is evidence. A live-mode event refuses the whole listing; the 500-event ceiling, an inconsistent page or an
     * unreadable event make it {@link ListingIncompleteException incomplete}, carrying what was found.
     */
    @Override
    protected List<ProviderRecord> doListSince(Instant since, RecordType type) {
        if (type != RecordType.PAYMENT) throw new ProviderRejectedException("Stripe lists payments only; invoice and subscription comparison is blocked (R4-14 G2)");
        if (since == null) throw new ProviderRejectedException("A listing needs the start of its window");
        requireAccount(); // AGF gate 8
        long from = since.getEpochSecond(), until = clock.instant().getEpochSecond(); // a fixed upper bound keeps the pages stable
        List<ProviderRecord> found = new java.util.ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        int examined = 0, unreadable = 0, skipped = 0;
        String after = null;
        while (true) {
            EventListParams.Builder params = EventListParams.builder().setType(PAID_EVENT).setLimit(LISTING_PAGE)
                    .setCreated(EventListParams.Created.builder().setGte(from).setLte(until).build());
            if (after != null) params.setStartingAfter(after);
            EventListParams built = params.build();
            StripeCollection<Event> page = call("event listing", () -> stripe.v1().events().list(built, RequestOptions.getDefault()));
            List<Event> events = page.getData() == null ? List.of() : page.getData();
            for (Event e : events) {
                if (examined == LISTING_CEILING) throw incomplete("the ceiling of " + LISTING_CEILING + " events was reached", found, skipped);
                examined++;
                if (!Boolean.FALSE.equals(e.getLivemode())) throw new ProviderRejectedException("A live-mode or unlabelled event is refused while the R5 gates are open");
                String invoice = paidInvoice(e);
                if (invoice == null) {
                    unreadable++;
                    continue;
                }
                String reason = billingReason(e);
                if (reason != null && !LISTED_BILLING_REASONS.contains(reason)) {
                    skipped++;
                    log.info("event=billing.stripe_listing_skipped invoice={} billingReason={}", invoice, reason);
                    continue;
                }
                if (seen.add(invoice)) found.add(new ProviderRecord(invoice, RecordType.PAYMENT, e.getCreated() == null ? null : Instant.ofEpochSecond(e.getCreated())));
            }
            boolean more = Boolean.TRUE.equals(page.getHasMore());
            if (more && events.isEmpty()) throw incomplete("Stripe reported more events but returned none", found, skipped);
            if (more && examined >= LISTING_CEILING) throw incomplete("the ceiling of " + LISTING_CEILING + " events was reached", found, skipped);
            if (!more) break;
            after = events.get(events.size() - 1).getId();
        }
        if (unreadable > 0) throw incomplete(unreadable + " invoice.paid event(s) named no readable invoice", found, skipped);
        log.info("event=billing.stripe_listing_complete examined={} listed={} skipped={}", examined, found.size(), skipped);
        return found;
    }

    private static ListingIncompleteException incomplete(String reason, List<ProviderRecord> found, int skipped) {
        return new ListingIncompleteException("Stripe listing incomplete: " + reason + " (listed " + found.size() + ", skipped " + skipped + ")", found);
    }

    /** The invoice id an {@code invoice.paid} event names, or null when it names none; nothing else of the payload is trusted. */
    private static String paidInvoice(Event e) {
        if (!PAID_EVENT.equals(e.getType())) return null;
        tools.jackson.databind.JsonNode object = eventObject(e);
        if (object == null || !"invoice".equals(object.path("object").asString(""))) return null;
        String id = object.path("id").asString("");
        return id.startsWith("in_") ? id : null;
    }

    /** Used only to skip an invoice the core can't verify; it never includes anything or counts as evidence. */
    private static String billingReason(Event e) {
        tools.jackson.databind.JsonNode object = eventObject(e);
        String reason = object == null ? "" : object.path("billing_reason").asString("");
        return reason.isEmpty() ? null : reason;
    }

    private static tools.jackson.databind.JsonNode eventObject(Event e) {
        try {
            String raw = e.getDataObjectDeserializer() == null ? null : e.getDataObjectDeserializer().getRawJson();
            return raw == null ? null : JSON.readTree(raw);
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    @Override
    protected SignatureVerifier doSignatureVerifier() {
        return verifier;
    }

    // ---- helpers ----

    private interface StripeCall<T> {
        T run() throws StripeException;
    }

    private static <T> T call(String what, StripeCall<T> body) {
        try {
            return body.run();
        } catch (StripeException e) {
            throw map(what, e);
        }
    }

    /** Never the exception's message (it may echo request details): its class and Stripe's error code only. */
    private static RuntimeException map(String what, StripeException e) {
        Integer status = e.getStatusCode();
        if (e instanceof ApiConnectionException || e instanceof RateLimitException || (status != null && (status == 429 || status >= 500))) {
            return new ProviderTimeoutException("Stripe " + what + " did not complete (" + e.getClass().getSimpleName() + ")");
        }
        return rejected(what, e);
    }

    private static ProviderRejectedException rejected(String what, StripeException e) {
        return new ProviderRejectedException("Stripe refused " + what + " (" + e.getClass().getSimpleName() + (e.getCode() == null ? "" : ", " + e.getCode()) + ")");
    }

    private static RequestOptions idempotent(String key) {
        return RequestOptions.builder().setIdempotencyKey(key).build();
    }

    private static boolean zero(Long value) {
        return value == null || value == 0L;
    }

    private static Currency currency(String code) {
        if (code == null) return null;
        try {
            return Currency.valueOf(code.toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    @Override
    public String toString() {
        return "StripeProviderClient[provider=" + PROVIDER + ", apiVersion=" + apiVersion() + ", credentials=" + credentials + "]";
    }
}

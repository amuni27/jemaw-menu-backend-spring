package com.agafari.com.billing.port;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import com.agafari.com.billing.Money;

/** AGF SUB-R4-04 (DD §6.1): the only place provider types live. Implementations extend {@link GuardedProviderClient}. */
public interface PaymentProviderClient {

    ProviderCapabilities capabilities();

    ProviderSession createSession(ProviderSessionRequest request, String idempotencyKey);

    ExpireResult expireSession(String providerSessionRef, String idempotencyKey);

    /** A re-fetch; the webhook body is never trusted. */
    VerifiedPayment verifyPayment(String providerRef);

    RefundSubmission submitRefund(String providerPaymentRef, Money amount, String idempotencyKey, Map<String, String> metadata);

    /** Confirms presence only: an empty result never justifies a new submission (BD-22). */
    Optional<ProviderRefund> findRefund(String providerPaymentRef, String refundRequestId);

    /**
     * AGF SUB-R5-07 (S-B): re-fetches the refund {@code providerRefundRef} and proves it refunds the payment Agafari recorded
     * as {@code expectedProviderPaymentRef}, in the configured account and mode. Anything that can't be proven is refused
     * ({@link ProviderRejectedException}) or uncertain; neither is ever a failed refund.
     */
    default VerifiedRefund verifyRefund(String providerRefundRef, String expectedProviderPaymentRef) {
        throw new UnsupportedOperationException("This provider can't verify a refund");
    }

    List<ProviderRecord> listSince(Instant since, RecordType type);

    SignatureVerifier signatureVerifier();

    /**
     * AGF SUB-R5-02 (D4): re-fetches the subscription the verified payment {@code providerPaymentRef} created, with the
     * ownership facts its provider-side checkout record carries. Unsupported unless the provider declares
     * {@code cancelSubscription}.
     */
    default ProviderSubscriptionState subscriptionOfPayment(String providerPaymentRef) {
        throw new UnsupportedOperationException("This provider can't report a payment's subscription");
    }

    /** AGF SUB-R5-03: re-fetches an invoice's current state (a renewal failure is decided on it, never on the event). */
    default ProviderInvoiceState invoiceState(String invoiceRef) {
        throw new UnsupportedOperationException("This provider can't report an invoice's state");
    }

    /** AGF SUB-R5-03: re-fetches a subscription's current state (deletion and dunning are decided on it, never on the event). */
    default ProviderSubscriptionSnapshot subscriptionState(String subscriptionRef) {
        throw new UnsupportedOperationException("This provider can't report a subscription's state");
    }

    /** AGF SUB-R5-03-E: a hosted card-update page for the provider customer {@code customerRef} (the restaurant's stored one). */
    default ProviderPortalSession createPortalSession(String customerRef) {
        throw new UnsupportedOperationException("This provider has no hosted card-update page");
    }

    /** AGF SUB-R5-02 (D4): cancels immediately, with no final invoice, proration, refund or credit. */
    default SubscriptionCancelResult cancelSubscription(String subscriptionRef) {
        throw new UnsupportedOperationException("This provider can't cancel a subscription");
    }

    /** AGF SUB-R5-04-A: re-fetches a subscription's scheduled-end state. */
    default ProviderCancellation periodEndCancellation(String subscriptionRef) {
        throw new UnsupportedOperationException("This provider can't schedule a subscription's end");
    }

    /**
     * AGF SUB-R5-04-A (PO B5): ends the subscription at its current period end ({@code cancel} true) or clears that ({@code
     * cancel} false), with no proration, invoice, charge or refund. Returns the provider's resulting state.
     */
    default ProviderCancellation setCancelAtPeriodEnd(String subscriptionRef, boolean cancel, String idempotencyKey) {
        throw new UnsupportedOperationException("This provider can't schedule a subscription's end");
    }
}

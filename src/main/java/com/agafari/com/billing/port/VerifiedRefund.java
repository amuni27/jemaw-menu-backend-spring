package com.agafari.com.billing.port;

import com.agafari.com.billing.Money;

import java.time.Instant;

/**
 * AGF SUB-R5-07 (S-B): the provider's answer on a refund re-fetch, proven by the adapter to refund {@code providerPaymentRef}
 * (the payment Agafari recorded) in the configured account and mode. A fact from the provider, never proof by itself: the
 * settlement still matches it to exactly one refund request before anything is written.
 *
 * @param providerRefundRef  the refund re-fetched (a refund identity, PO D4)
 * @param providerPaymentRef the Agafari payment reference the adapter proved this refund belongs to
 * @param refundedAt         the provider's time for the refund; required when SUCCEEDED
 * @param refundRequestId    the {@code refund_request_id} the provider holds on the refund, or null when it holds none
 */
public record VerifiedRefund(String providerRefundRef, String providerPaymentRef, ProviderRefundStatus status, Money amount, Instant refundedAt, String refundRequestId) {

    public VerifiedRefund {
        if (providerRefundRef == null || providerRefundRef.isBlank()) throw new IllegalArgumentException("A provider refund reference is required");
        if (providerPaymentRef == null || providerPaymentRef.isBlank()) throw new IllegalArgumentException("The refunded payment is required");
        if (status == null) throw new IllegalArgumentException("A status is required");
        if (amount == null || amount.minor() <= 0) throw new IllegalArgumentException("A refund has a positive amount");
        if (status == ProviderRefundStatus.SUCCEEDED && refundedAt == null) throw new IllegalArgumentException("A succeeded refund has its provider time");
        if (refundRequestId != null && refundRequestId.isBlank()) refundRequestId = null;
    }
}

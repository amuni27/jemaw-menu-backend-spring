package com.agafari.com.billing.port;

import java.time.Instant;

/**
 * AGF SUB-R5-04-A: a provider subscription's scheduled-end state, always from a fresh re-fetch (or the provider's answer to an
 * update), never from a webhook body.
 *
 * @param cancelAtPeriodEnd whether the provider will end the subscription at its current period end
 * @param cancelAt          any scheduled end the provider holds (set with {@code cancelAtPeriodEnd}, or a dated one set elsewhere)
 * @param currentPeriodEnd  the end of the period the customer has paid for; null if the provider doesn't say
 */
public record ProviderCancellation(String subscriptionRef, String customerRef, ProviderSubscriptionState.Status status, boolean cancelAtPeriodEnd,
                                   Instant cancelAt, Instant currentPeriodEnd, boolean livemode) {

    public ProviderCancellation {
        if (subscriptionRef == null || subscriptionRef.isBlank()) throw new IllegalArgumentException("A subscription reference is required");
        if (status == null) throw new IllegalArgumentException("A status is required");
    }

    public boolean ended() {
        return status == ProviderSubscriptionState.Status.CANCELED || status == ProviderSubscriptionState.Status.INCOMPLETE_EXPIRED;
    }

    /** A scheduled end that {@code cancelAtPeriodEnd} doesn't explain: a dated cancellation set outside Agafari. */
    public boolean datedCancellation() {
        return !cancelAtPeriodEnd && cancelAt != null;
    }
}

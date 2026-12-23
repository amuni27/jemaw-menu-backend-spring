package com.agafari.com.dto.request;

/**
 * AGF SUB-R4-11: the body of every exception action. {@code rowVersion} is always required; the other fields per action:
 * a note's {@code note}; an escalation's {@code reason} and optional {@code escalatedTo}; a resolution's {@code resolution}
 * ({@code FUNDS_HANDLED_EXTERNALLY} or {@code NO_ACTION_REQUIRED}) and {@code note}.
 * <p>
 * AGF D-4 (register §107 D4-D, §109): a resolution's structured Stripe evidence, each validated against the exception's
 * obligations: {@code stripeRefundRef} ({@code re_…}/{@code pyr_…}), {@code stripeSubscriptionRef} ({@code sub_…}) with
 * {@code cancelledAt} (ISO-8601) for a cancellation made, {@code stripeInvoiceRef} ({@code in_…}), and the reason categories
 * {@code refundReason} and {@code cancellationReason} when nothing was done in Stripe. K-E (register §111): a refund of a
 * payment whose provider is not Stripe is evidenced by {@code externalRefundMethod} ({@code BANK_TRANSFER},
 * {@code OTHER_PROVIDER}) and {@code externalRefundReference} instead of a Stripe refund id.
 */
public record BillingExceptionActionRequest(Integer rowVersion, String note, String reason, String escalatedTo, String resolution, String stripeRefundRef,
                                            String stripeSubscriptionRef, String cancelledAt, String stripeInvoiceRef, String refundReason, String cancellationReason,
                                            String externalRefundMethod, String externalRefundReference) {

    /** The actions without evidence (claim, note, escalate, replay, and resolutions of exceptions without obligations). */
    public BillingExceptionActionRequest(Integer rowVersion, String note, String reason, String escalatedTo, String resolution) {
        this(rowVersion, note, reason, escalatedTo, resolution, null, null, null, null, null, null, null, null);
    }
}

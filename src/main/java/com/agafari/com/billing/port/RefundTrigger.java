package com.agafari.com.billing.port;

/**
 * AGF SUB-R5-07 (S-C): what a verified refund event asks Agafari to re-fetch. Only what to re-fetch is read from the event:
 * the refund and, as a hint for choosing the request, the {@code refund_request_id} it names. The event body is never
 * evidence: the re-fetch proves both.
 */
public record RefundTrigger(String providerRefundRef, String refundRequestIdHint) {

    public RefundTrigger {
        if (providerRefundRef == null || providerRefundRef.isBlank()) throw new IllegalArgumentException("A refund reference is required");
        if (refundRequestIdHint != null && refundRequestIdHint.isBlank()) refundRequestIdHint = null;
    }
}

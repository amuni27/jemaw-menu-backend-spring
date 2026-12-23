package com.agafari.com.dto.response;

import java.util.List;

/**
 * AGF D-4 (register §109): what resolving an exception must account for, for the Super Admin console. {@code refund}:
 * NONE, DUE (a refund is owed) or HOLD (a P-R4 hold a review may confirm valid). {@code cancellation}: NONE, REVIEW
 * (investigate; never an authorisation), FORBIDDEN (a U2/U3 check failed: never cancel), NOT_FOUND, or UNCLASSIFIED (a
 * historical hand-back kept for manual review). {@code verificationNote}: these checks prove nothing happened in Stripe.
 */
public record BillingExceptionObligationsView(String paymentProvider, String refundEvidence, String refund, String refundSource, boolean refundInProgress, boolean refundedByAgafari, List<String> allowedRefundReasons,
                                              String expectedInvoice, String cancellation, String cancellationReasonCode, String expectedSubscription,
                                              boolean historicalHandBack, boolean cancellationEvidenceAllowed, List<String> allowedCancellationReasons,
                                              String verificationNote) {
}

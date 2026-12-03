package com.agafari.com.billing;

import java.util.Map;

/**
 * AGF D-4 (register §109, K-A/K-B): what a provider-subscription hand-back asks of an operator, from its <b>stable reason
 * code</b> (the constants {@link ProviderSubscriptionCancelHandler} hands back with, and the outcome paths' review). It is
 * written as a structured audit action on the payment ({@code target_type PAYMENT}), never inferred from text later.
 * <ul>
 *   <li><b>REVIEW (H1)</b>: Agafari couldn't finish safely; the operator <b>investigates</b> whether cancelling is safe and
 *   required. It never authorises a cancellation.</li>
 *   <li><b>FORBIDDEN (H2)</b>: a U2/U3 C1–C6 safety check failed; cancelling is <b>not permitted</b>, so cancellation
 *   evidence is never accepted.</li>
 *   <li><b>NOT_FOUND (H3)</b>: there is no provider subscription to cancel.</li>
 * </ul>
 * An unknown reason is treated as REVIEW: an investigation, never permission.
 */
public final class CancellationHandBack {

    public enum Group { REVIEW, FORBIDDEN, NOT_FOUND }

    public static final String REVIEW_ACTION = "PROVIDER_SUBSCRIPTION_CANCELLATION_REVIEW";
    public static final String FORBIDDEN_ACTION = "PROVIDER_SUBSCRIPTION_CANCELLATION_FORBIDDEN";
    public static final String NOT_FOUND_ACTION = "PROVIDER_SUBSCRIPTION_CANCELLATION_NOT_FOUND";
    /** The outcome paths' "an operator decides" (capability not confirmed, or a non-terminal row): an investigation (H1). */
    public static final String REVIEW_REQUIRED = "REVIEW_REQUIRED";
    public static final String TARGET_PAYMENT = "PAYMENT";

    private static final Map<String, Group> GROUPS = Map.ofEntries(
            Map.entry("CAPABILITY_NOT_CONFIRMED", Group.REVIEW),
            Map.entry("CANCELLATION_OUTCOME_UNCERTAIN", Group.REVIEW),
            Map.entry("PROVIDER_REFUSED_LOOKUP", Group.REVIEW),
            Map.entry("PROVIDER_REFUSED_CANCELLATION", Group.REVIEW),
            Map.entry("C5_OTHER_OPEN_INVOICES", Group.REVIEW),
            Map.entry(REVIEW_REQUIRED, Group.REVIEW),
            Map.entry("C1_NOT_A_TERMINAL_VERIFIED_CHARGE", Group.FORBIDDEN),
            Map.entry("C2_OWNERSHIP_NOT_PROVEN", Group.FORBIDDEN),
            Map.entry("C3_LIVE_MODE_OBJECT", Group.FORBIDDEN),
            Map.entry("C4_SUBSCRIPTION_IS_ACTIVATED", Group.FORBIDDEN),
            Map.entry("C6_STATUS_NOT_CANCELLABLE", Group.FORBIDDEN),
            Map.entry("N6_OWNERSHIP_NOT_PROVEN", Group.FORBIDDEN), // SUB-R5-03-C N6: a renewal payment's ownership proof failed
            Map.entry("PROVIDER_SUBSCRIPTION_NOT_FOUND", Group.NOT_FOUND));

    private CancellationHandBack() {
    }

    /** Whether the reason is classified explicitly (a guard test requires it of every reason the cancel job hands back). */
    public static boolean isKnown(String reason) {
        return GROUPS.containsKey(reason);
    }

    public static Group groupOf(String reason) {
        return reason == null ? Group.REVIEW : GROUPS.getOrDefault(reason, Group.REVIEW);
    }

    public static String actionFor(String reason) {
        return switch (groupOf(reason)) {
            case REVIEW -> REVIEW_ACTION;
            case FORBIDDEN -> FORBIDDEN_ACTION;
            case NOT_FOUND -> NOT_FOUND_ACTION;
        };
    }

    /** The structured detail: only tokens Agafari writes, {@code reason=<CODE> subscription=<sub_…|none>}. */
    public static String detail(String reason, String subscriptionRef) {
        return "reason=" + reason + " subscription=" + (subscriptionRef == null || subscriptionRef.isBlank() ? "none" : subscriptionRef);
    }
}

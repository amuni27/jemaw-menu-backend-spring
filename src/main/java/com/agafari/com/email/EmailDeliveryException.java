package com.agafari.com.email;

import java.util.UUID;

/** AGF-S2-32: an email was not accepted for delivery. Carries only a category and a random ID, never an address, link, key or provider text. */
public class EmailDeliveryException extends RuntimeException {

    public enum Category {
        TIMEOUT, CONNECTION, PROVIDER_UNAVAILABLE, RATE_LIMITED, IN_PROGRESS,
        QUOTA_EXCEEDED, IDEMPOTENCY_MISMATCH, NOT_AUTHORIZED, REJECTED, UNEXPECTED_RESPONSE, INTERRUPTED
    }

    private final Category category;
    private final String deliveryId;

    public EmailDeliveryException(Category category, String deliveryId) {
        super("Email delivery failed: " + category);
        this.category = category;
        this.deliveryId = deliveryId;
    }

    public Category category() {
        return category;
    }

    public String deliveryId() {
        return deliveryId;
    }

    /** The failed delivery's random ID, or a new random one when the mailer gave none. */
    public static String deliveryIdOf(Throwable failure) {
        return failure instanceof EmailDeliveryException e ? e.deliveryId() : UUID.randomUUID().toString();
    }
}

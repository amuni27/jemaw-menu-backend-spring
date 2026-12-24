package com.agafari.com.security;

/**
 * Delivers email-verification links (AGF-S2-22). Through Resend when configured (AGF-S2-32); otherwise
 * {@link DisabledEmailVerificationMailer}, which sends nothing and is not operational. Implementations
 * must never log the link, and throw when delivery fails so the owner gets an honest answer.
 */
public interface EmailVerificationMailer {

    void sendVerificationLink(String email, String verifyUrl);

    /** False for a mailer that can't deliver (no email provider configured); verification is then unavailable. */
    default boolean operational() {
        return true;
    }
}

package com.agafari.com.security;

/**
 * Delivers password-reset links (AGF-S2-13A). Through Resend when configured (AGF-S2-32); otherwise
 * {@link DisabledPasswordResetMailer}, which sends nothing. Implementations must never log the link.
 */
public interface PasswordResetMailer {

    void sendResetLink(String email, String resetUrl);
}

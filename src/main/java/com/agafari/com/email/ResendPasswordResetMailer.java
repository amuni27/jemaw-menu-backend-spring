package com.agafari.com.email;

import com.agafari.com.security.PasswordResetMailer;

import java.time.Duration;

/** AGF-S2-32: sends reset links through Resend. Runs on the background delivery threads. */
public class ResendPasswordResetMailer implements PasswordResetMailer {

    private final ResendEmailClient client;
    private final Duration validFor;

    public ResendPasswordResetMailer(ResendEmailClient client, Duration validFor) {
        this.client = client;
        this.validFor = validFor;
    }

    @Override
    public void sendResetLink(String email, String resetUrl) {
        client.send("password-reset", email, EmailMessages.passwordReset(resetUrl, validFor), SendPolicy.BACKGROUND);
    }
}

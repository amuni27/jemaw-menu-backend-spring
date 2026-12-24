package com.agafari.com.email;

import com.agafari.com.security.EmailVerificationMailer;

import java.time.Duration;

/**
 * AGF-S2-32: sends verification links through Resend. It exists as soon as the provider is configured, but verification
 * stays off until its own secret and link address are set too (a separate PO decision: it also affects checkout, plan
 * requests and publishing).
 */
public class ResendEmailVerificationMailer implements EmailVerificationMailer {

    private final ResendEmailClient client;
    private final Duration validFor;

    public ResendEmailVerificationMailer(ResendEmailClient client, Duration validFor) {
        this.client = client;
        this.validFor = validFor;
    }

    @Override
    public void sendVerificationLink(String email, String verifyUrl) {
        client.send("email-verification", email, EmailMessages.emailVerification(verifyUrl, validFor), SendPolicy.INTERACTIVE);
    }
}

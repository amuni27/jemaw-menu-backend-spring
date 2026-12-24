package com.agafari.com.email;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** AGF-S2-32: both mailers send their message, and throw when it isn't accepted. */
class ResendMailersTest {

    private static final String LINK = "https://site.test/auth/x#token=abc";
    private final FakeResend resend = new FakeResend();

    @AfterEach
    void stop() {
        resend.close();
    }

    @Test
    void eachMailerSendsItsOwnMessage() {
        new ResendPasswordResetMailer(resend.client(), Duration.ofMinutes(30)).sendResetLink("a@b.test", LINK);
        ResendEmailVerificationMailer verification = new ResendEmailVerificationMailer(resend.client(), Duration.ofHours(24));
        verification.sendVerificationLink("a@b.test", LINK);

        assertThat(verification.operational()).isTrue();
        assertThat(resend.received).hasSize(2);
        assertThat(subject(0)).startsWith("Reset your Agafari password");
        assertThat(subject(1)).startsWith("Confirm your email for Agafari");
        assertThat(resend.received.get(1).headers().get("idempotency-key")).startsWith("email-verification/");
    }

    @Test
    void everyNewRequestHasItsOwnKey() {
        ResendPasswordResetMailer reset = new ResendPasswordResetMailer(resend.client(), Duration.ofMinutes(30));
        reset.sendResetLink("a@b.test", LINK);
        reset.sendResetLink("a@b.test", LINK);
        assertThat(resend.received.get(0).headers().get("idempotency-key")).isNotEqualTo(resend.received.get(1).headers().get("idempotency-key"));
    }

    @Test
    void aRefusedVerificationEmailIsReportedSoTheOwnerGetsAnHonestAnswer() {
        resend.error(403, "restricted_api_key");
        ResendEmailVerificationMailer verification = new ResendEmailVerificationMailer(resend.client(), Duration.ofHours(24));
        assertThatThrownBy(() -> verification.sendVerificationLink("a@b.test", LINK)).isInstanceOf(EmailDeliveryException.class);
    }

    private String subject(int i) {
        JsonNode body = JsonMapper.shared().readTree(resend.received.get(i).body());
        return body.get("subject").asString();
    }
}

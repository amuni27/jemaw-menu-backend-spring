package com.agafari.com.email;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/** AGF-S2-32: with every logger at its most detailed level, no address, link, key, message or provider text is logged. */
@ExtendWith(OutputCaptureExtension.class)
class EmailLogPrivacyTest {

    @Test
    void nothingPrivateIsLoggedOnSuccessOrFailure(CapturedOutput output) {
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        Level before = root.getLevel();
        java.util.logging.Logger jul = java.util.logging.Logger.getLogger("");
        java.util.logging.Level julBefore = jul.getLevel();
        root.setLevel(Level.TRACE);
        jul.setLevel(java.util.logging.Level.ALL);
        try (FakeResend resend = new FakeResend()) {
            ResendPasswordResetMailer reset = new ResendPasswordResetMailer(resend.client(), Duration.ofMinutes(30));
            ResendEmailVerificationMailer verify = new ResendEmailVerificationMailer(resend.client(), Duration.ofHours(24));
            String link = "https://site.test/auth/reset-password#token=PRIVATE-TOKEN";
            reset.sendResetLink("private.owner@leak.test", link);
            verify.sendVerificationLink("private.owner@leak.test", link);
            for (int status : new int[]{307, 400, 401, 403, 409, 422}) {
                resend.error(status, "INVENTED-NAME");
                try {
                    reset.sendResetLink("private.owner@leak.test", link);
                } catch (EmailDeliveryException expected) {
                    LoggerFactory.getLogger(getClass()).warn("with stack trace", expected);
                }
            }
            resend.error(500, "application_error");
            reset.sendResetLink("private.owner@leak.test", link);
            assertThat(resend.received).as("requests really were sent").hasSize(10);
        } finally {
            root.setLevel(before);
            jul.setLevel(julBefore);
        }
        assertThat(output.getAll()).contains("event=email.accepted", "event=email.attempt_failed", "event=email.failed", "deliveryId=", "error=application_error", "error=other")
                .doesNotContain("PRIVATE-TOKEN", "#token", "private.owner", "leak.test", "***@", FakeResend.KEY, "Bearer", "PROVIDER-TEXT", "INVENTED-NAME", "Reset your");
    }
}

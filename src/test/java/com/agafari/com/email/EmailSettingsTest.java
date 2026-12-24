package com.agafari.com.email;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** AGF-S2-32: which settings each environment accepts. Problems name the setting and never show its value. */
class EmailSettingsTest {

    private static final String SIGNING = "not-a-real-value-not-a-real-value-not";
    private static final String SECRET = "synthetic-reset-secret-0123456789-abcdef";

    private static MockEnvironment valid(String... profiles) {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles(profiles);
        return env.withProperty("app.email.provider", "resend").withProperty("app.email.api-key", FakeResend.KEY)
                .withProperty("app.email.from", FakeResend.FROM).withProperty("app.email.reply-to", "")
                .withProperty("app.jwt.secret", SIGNING)
                .withProperty("app.password-reset.secret", SECRET)
                .withProperty("app.password-reset.link-base-url", "https://menu.site.test/auth/reset-password");
    }

    @Test
    void validProductionSettingsAreAccepted() {
        assertThat(EmailSettings.problems(valid("prod"))).isEmpty();
        EmailSettings s = EmailSettings.from(valid("prod"));
        assertThat(s.enabled()).isTrue();
        assertThat(s.apiKey()).isEqualTo(FakeResend.KEY);
        assertThat(s.sender()).isEqualTo(FakeResend.FROM);
        assertThat(s.replyTo()).isNull();
        assertThat(s.toString()).doesNotContain(FakeResend.KEY);
        assertThat(EmailSettings.problems(valid("prod").withProperty("app.email.from", "no-reply@mail.sender.test").withProperty("app.email.reply-to", "help@sender.test"))).isEmpty();
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', nullValues = "none", value = {
            "app.email.provider;'';APP_EMAIL_PROVIDER", "app.email.provider;BADVALUE;APP_EMAIL_PROVIDER", "app.email.provider;Resend;APP_EMAIL_PROVIDER",
            "app.email.api-key;'';APP_EMAIL_API_KEY", "app.email.api-key;'BADVALUE key';APP_EMAIL_API_KEY",
            "app.email.from;'';APP_EMAIL_FROM", "app.email.from;BADVALUE;APP_EMAIL_FROM", "app.email.from;'a@BADVALUE.test, b@x.test';APP_EMAIL_FROM",
            "app.email.from;'Agafari <a@BADVALUE.onrender.com>';APP_EMAIL_FROM", "app.email.from;BADVALUE@resend.dev;APP_EMAIL_FROM", "app.email.from;BADVALUE@localhost;APP_EMAIL_FROM",
            "app.email.reply-to;BADVALUE;APP_EMAIL_REPLY_TO",
            "app.password-reset.secret;'';APP_PASSWORD_RESET_SECRET", "app.password-reset.secret;BADVALUE;APP_PASSWORD_RESET_SECRET",
            "app.password-reset.secret;" + SIGNING + ";APP_PASSWORD_RESET_SECRET",
            "app.password-reset.link-base-url;'';APP_PASSWORD_RESET_LINK_BASE_URL",
            "app.password-reset.link-base-url;http://BADVALUE.test/auth/reset-password;APP_PASSWORD_RESET_LINK_BASE_URL",
            "app.password-reset.link-base-url;https://localhost/auth/reset-password;APP_PASSWORD_RESET_LINK_BASE_URL",
            "app.password-reset.link-base-url;https://127.0.0.1/auth/reset-password;APP_PASSWORD_RESET_LINK_BASE_URL",
            "app.password-reset.link-base-url;https://BADVALUE.test/;APP_PASSWORD_RESET_LINK_BASE_URL",
            "app.password-reset.link-base-url;https://BADVALUE.test/auth/reset-password?x=1;APP_PASSWORD_RESET_LINK_BASE_URL",
            "app.password-reset.link-base-url;https://BADVALUE.test/auth/reset-password#x;APP_PASSWORD_RESET_LINK_BASE_URL",
            "app.password-reset.link-base-url;https://u:p@BADVALUE.test/auth/reset-password;APP_PASSWORD_RESET_LINK_BASE_URL",
            "app.password-reset.link-base-url;'https://BADVALUE .test/auth/reset-password';APP_PASSWORD_RESET_LINK_BASE_URL",
            "app.email-verification.secret;BADVALUE-0123456789-0123456789-abcdef;APP_EMAIL_VERIFICATION_LINK_BASE_URL",
            "app.email-verification.link-base-url;https://BADVALUE.test/auth/verify-email;APP_EMAIL_VERIFICATION_SECRET"})
    void productionRefusesEachInvalidSetting(String property, String value, String named) {
        MockEnvironment env = valid("prod").withProperty(property, value);
        List<String> problems = EmailSettings.problems(env);
        assertThat(problems).hasSize(1);
        assertThat(problems.get(0)).contains(named).doesNotContain("BADVALUE");
        assertThatThrownBy(() -> EmailSettings.from(env)).isInstanceOf(IllegalStateException.class).hasMessageContaining(named)
                .message().doesNotContain("BADVALUE").doesNotContain(FakeResend.KEY).doesNotContain(SECRET);
    }

    @Test
    void lineBreaksInTheSenderOrKeyAreRefused() {
        assertThat(EmailSettings.problems(valid("prod").withProperty("app.email.from", "Agafari\r\nBcc: x@y.test <a@b.test>"))).hasSize(1);
        assertThat(EmailSettings.problems(valid("prod").withProperty("app.email.api-key", "abc\r\nX: y"))).hasSize(1);
    }

    @Test
    void allProblemsAreListedTogether() {
        MockEnvironment env = new MockEnvironment().withProperty("app.jwt.secret", SIGNING);
        env.setActiveProfiles("prod");
        assertThat(String.join(" ", EmailSettings.problems(env))).contains("APP_EMAIL_PROVIDER", "APP_EMAIL_API_KEY", "APP_EMAIL_FROM",
                "APP_PASSWORD_RESET_SECRET", "APP_PASSWORD_RESET_LINK_BASE_URL");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "test", "demo", "local-sandbox"})
    void otherEnvironmentsWorkWithoutEmail(String profile) {
        MockEnvironment env = new MockEnvironment();
        if (!profile.isEmpty()) env.setActiveProfiles(profile);
        assertThat(EmailSettings.problems(env)).isEmpty();
        assertThat(EmailSettings.from(env).enabled()).isFalse();
    }

    @Test
    void developmentMayUseALocalLinkButStillNeedsAKeyAndSender() {
        assertThat(EmailSettings.problems(valid().withProperty("app.password-reset.link-base-url", "http://localhost:5175/auth/reset-password"))).isEmpty();
        assertThat(String.join(" ", EmailSettings.problems(new MockEnvironment().withProperty("app.email.provider", "resend")))).contains("APP_EMAIL_API_KEY", "APP_EMAIL_FROM");
        assertThat(EmailSettings.problems(new MockEnvironment().withProperty("app.email.provider", "postmark"))).hasSize(1);
    }

    @Test
    void theDemoNeverSendsRealEmail() {
        assertThat(EmailSettings.problems(valid("demo"))).singleElement().asString().contains("APP_EMAIL_PROVIDER", "demo");
    }
}

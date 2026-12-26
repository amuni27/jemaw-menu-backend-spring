package com.agafari.com.security;

import com.agafari.com.exception.AdminTwoStepException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.env.MockEnvironment;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** AGF-S2-69: the code method against its published values, and what the server key protects. */
@ExtendWith(OutputCaptureExtension.class)
class TwoStepUnitTest {

    private static final String JWT = "test-only-jwt-secret-0123456789-0123456789";
    private static final String SECRET = "test-only-two-step-secret-0123456789-0123456789";
    private static final Instant NOW = Instant.parse("2026-12-26T10:00:00Z");

    private static AdminTwoStepCrypto crypto(String secret, boolean required, String... profiles) {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles(profiles);
        return new AdminTwoStepCrypto(environment, required, secret, JWT, "");
    }

    @Test
    void codesMatchThePublishedValuesOfRfc6238() {
        byte[] key = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);
        Map.of(59L, "287082", 1111111109L, "081804", 1111111111L, "050471", 1234567890L, "005924", 2000000000L, "279037", 20000000000L, "353130")
                .forEach((second, code) -> assertThat(Totp.code(key, Totp.stepAt(Instant.ofEpochSecond(second)))).as("at %s", second).isEqualTo(code));
        assertThat(Totp.base32(key)).isEqualTo("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ");
        assertThat(Totp.base32("foob".getBytes(StandardCharsets.US_ASCII))).as("RFC 4648, without padding").isEqualTo("MZXW6YQ");
        assertThat(Totp.uri("a+b@x.test", key)).isEqualTo("otpauth://totp/Agafari:a%2Bb%40x.test?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ&issuer=Agafari&algorithm=SHA1&digits=6&period=30");
    }

    @Test
    void productionAlwaysRequiresIt() {
        assertThat(crypto(SECRET, false, "prod").required()).isTrue();
        assertThat(crypto(SECRET, false).required()).isFalse();
        assertThat(crypto(SECRET, true).required()).isTrue();
    }

    @Test
    void anUnusableSecretIsExplainedInTheLogAndNeverShown(CapturedOutput output) {
        for (String bad : new String[]{"", "too-short-to-use", JWT}) {
            AdminTwoStepCrypto crypto = crypto(bad, false, "prod");
            assertThatThrownBy(() -> crypto.ticket("u", "hash", Optional.empty(), NOW)).isInstanceOf(AdminTwoStepException.class).hasMessageContaining("isn't available");
        }
        assertThat(output.getAll()).contains("APP_ADMIN_TWO_STEP_SECRET is not set", "shorter than 32 characters", "must differ from APP_JWT_SECRET")
                .doesNotContain("too-short-to-use", JWT);
    }

    @Test
    void anEncryptedKeyOpensOnlyForItsOwnerAndWithTheSameSecret() {
        AdminTwoStepCrypto crypto = crypto(SECRET, true);
        byte[] key = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);
        String sealed = crypto.encrypt(key, "admin-1");
        assertThat(sealed).isNotEqualTo(crypto.encrypt(key, "admin-1")).hasSizeLessThan(255);
        assertThat(crypto.decrypt(sealed, "admin-1")).isEqualTo(key);
        assertThatThrownBy(() -> crypto.decrypt(sealed, "admin-2")).isInstanceOf(AdminTwoStepException.class);
        assertThatThrownBy(() -> crypto(SECRET + "-changed", true).decrypt(sealed, "admin-1")).isInstanceOf(AdminTwoStepException.class);
    }

    @Test
    void aTicketEndsAfterTenMinutesAndCantBeChanged() {
        AdminTwoStepCrypto crypto = crypto(SECRET, true);
        String ticket = crypto.ticket("admin-1", "hash", Optional.empty(), NOW);
        assertThat(crypto.verify(ticket, NOW.plusSeconds(599))).get().satisfies(t -> {
            assertThat(t.userId()).isEqualTo("admin-1");
            assertThat(crypto.boundTo(t, "hash")).isTrue();
            assertThat(crypto.boundTo(t, "other-hash")).isFalse();
        });
        assertThat(crypto.verify(ticket, NOW.plusSeconds(600))).isEmpty();
        assertThat(crypto(SECRET + "-other", true).verify(ticket, NOW)).isEmpty();
        String other = crypto.ticket("admin-2", "hash", Optional.empty(), NOW);
        assertThat(crypto.verify(other.split("\\.")[0] + "." + ticket.split("\\.")[1], NOW)).isEmpty();
        for (String junk : new String[]{null, "", ".", "a.b", "a.b.c", ticket + "x!"}) assertThat(crypto.verify(junk, NOW)).isEmpty();
    }
}

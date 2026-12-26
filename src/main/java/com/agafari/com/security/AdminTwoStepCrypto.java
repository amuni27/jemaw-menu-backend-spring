package com.agafari.com.security;

import com.agafari.com.exception.AdminTwoStepException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;

/**
 * AGF-S2-69: whether Super Admins need a second step, and everything that uses its server key
 * ({@code APP_ADMIN_TWO_STEP_SECRET}): encrypting authenticator keys, hashing backup codes and signing tickets.
 * <p>
 * A ticket proves only that the password was right. It isn't a session token (another key and format), lasts ten minutes and
 * stops working when the password changes. At the first sign-in it also carries the new, encrypted authenticator key, so
 * nothing is stored before the first right code.
 * <p>
 * With the prod profile the second step is always required. Without a usable key, Super Admin sign-in is then refused while
 * owners and guests are unaffected.
 */
@Slf4j
@Component
public class AdminTwoStepCrypto {

    /** {@code encryptedKey} is present only while setting up. */
    public record Ticket(String userId, String fingerprint, Optional<String> encryptedKey) {
    }

    private static final Duration TICKET_LIFETIME = Duration.ofMinutes(10);
    private static final String VERSION = "ts1";
    private static final int IV_BYTES = 12;
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64D = Base64.getUrlDecoder();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final boolean required;
    private final byte[] master; // null when there is no usable secret

    public AdminTwoStepCrypto(Environment environment,
                              @Value("${app.admin.two-step.required:true}") boolean required,
                              @Value("${app.admin.two-step.secret:}") String secret,
                              @Value("${app.jwt.secret:}") String jwtSecret,
                              @Value("${app.password-reset.secret:}") String resetSecret) {
        this.required = required || environment.acceptsProfiles(Profiles.of("prod"));
        String problem = secretProblem(secret, jwtSecret, resetSecret);
        this.master = problem == null ? secret.trim().getBytes(StandardCharsets.UTF_8) : null;
        if (this.required && problem != null) {
            log.warn("event=admin.two_step.unavailable effect=\"Super Admin sign-in is refused\" reason=\"{}\"", problem); // never the value
        }
    }

    private static String secretProblem(String secret, String jwtSecret, String resetSecret) {
        if (secret == null || secret.isBlank()) return "APP_ADMIN_TWO_STEP_SECRET is not set";
        if (secret.trim().length() < 32) return "APP_ADMIN_TWO_STEP_SECRET is shorter than 32 characters";
        if (secret.trim().equals(jwtSecret.trim()) || secret.trim().equals(resetSecret.trim())) {
            return "APP_ADMIN_TWO_STEP_SECRET must differ from APP_JWT_SECRET and APP_PASSWORD_RESET_SECRET";
        }
        return null;
    }

    public boolean required() {
        return required;
    }

    // ------------------------------------------------------------------ authenticator keys

    /** Encrypted for this user only: the stored value is useless on another account. */
    public String encrypt(byte[] key, String userId) {
        try {
            byte[] iv = new byte[IV_BYTES];
            RANDOM.nextBytes(iv);
            byte[] sealed = cipher(Cipher.ENCRYPT_MODE, iv, userId).doFinal(key);
            return B64.encodeToString(ByteBuffer.allocate(iv.length + sealed.length).put(iv).put(sealed).array());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM unavailable", e);
        }
    }

    public byte[] decrypt(String encrypted, String userId) {
        try {
            byte[] all = B64D.decode(encrypted);
            byte[] iv = java.util.Arrays.copyOf(all, IV_BYTES);
            return cipher(Cipher.DECRYPT_MODE, iv, userId).doFinal(all, IV_BYTES, all.length - IV_BYTES);
        } catch (GeneralSecurityException e) {
            log.error("event=admin.two_step.unreadable userId={} reason=\"APP_ADMIN_TWO_STEP_SECRET changed? An emergency reset is needed\"", userId);
            throw AdminTwoStepException.unavailable();
        }
    }

    private Cipher cipher(int mode, byte[] iv, String userId) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(hmac("encryption-key"), "AES"), new GCMParameterSpec(128, iv));
        cipher.updateAAD(userId.getBytes(StandardCharsets.UTF_8));
        return cipher;
    }

    // ------------------------------------------------------------------ backup codes

    public String backupCodeHash(String userId, String normalizedCode) {
        return HexFormat.of().formatHex(hmac("backup-code|" + userId + "|" + normalizedCode));
    }

    // ------------------------------------------------------------------ tickets

    public String ticket(String userId, String passwordHash, Optional<String> encryptedKey, Instant now) {
        String payload = String.join("|", VERSION, userId, String.valueOf(now.plus(TICKET_LIFETIME).getEpochSecond()), fingerprint(passwordHash),
                encryptedKey.orElse(""));
        return B64.encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + "." + B64.encodeToString(hmac("ticket|" + payload));
    }

    /** The content of a correctly signed, unexpired ticket; empty for anything else. */
    public Optional<Ticket> verify(String ticket, Instant now) {
        if (ticket == null) return Optional.empty();
        try {
            String[] halves = ticket.split("\\.", -1);
            if (halves.length != 2) return Optional.empty();
            String payload = new String(B64D.decode(halves[0]), StandardCharsets.UTF_8);
            if (!MessageDigest.isEqual(B64D.decode(halves[1]), hmac("ticket|" + payload))) return Optional.empty();
            String[] parts = payload.split("\\|", -1);
            if (parts.length != 5 || !VERSION.equals(parts[0]) || now.getEpochSecond() >= Long.parseLong(parts[2])) return Optional.empty();
            return Optional.of(new Ticket(parts[1], parts[3], parts[4].isEmpty() ? Optional.empty() : Optional.of(parts[4])));
        } catch (IllegalArgumentException e) { // bad base64 or number
            return Optional.empty();
        }
    }

    /** True while the password is the one the ticket was issued for. */
    public boolean boundTo(Ticket ticket, String passwordHash) {
        return same(ticket.fingerprint(), fingerprint(passwordHash));
    }

    public static boolean same(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private String fingerprint(String passwordHash) {
        return B64.encodeToString(java.util.Arrays.copyOf(hmac("password|" + passwordHash), 16));
    }

    /** Every use has its own label, so a value made for one is never valid for another. */
    private byte[] hmac(String labelled) {
        if (master == null) throw AdminTwoStepException.unavailable();
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(master, "HmacSHA256"));
            return mac.doFinal(labelled.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", e);
        }
    }
}

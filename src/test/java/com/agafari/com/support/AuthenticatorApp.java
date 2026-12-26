package com.agafari.com.support;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.time.Instant;

/** AGF-S2-69: the admin's phone, computed apart from the application's own code. */
public final class AuthenticatorApp {

    private AuthenticatorApp() {
    }

    /** What an authenticator app shows {@code offset} steps of 30 seconds from now (RFC 6238). */
    public static String code(String base32Key, int offset) {
        try {
            java.io.ByteArrayOutputStream key = new java.io.ByteArrayOutputStream();
            int buffer = 0, bits = 0;
            for (char c : base32Key.toCharArray()) {
                buffer = (buffer << 5) | "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567".indexOf(c);
                if ((bits += 5) >= 8) key.write(buffer >> (bits -= 8));
                buffer &= (1 << bits) - 1;
            }
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(key.toByteArray(), "HmacSHA1"));
            byte[] hash = mac.doFinal(ByteBuffer.allocate(8).putLong(Instant.now().getEpochSecond() / 30 + offset).array());
            return "%06d".formatted((ByteBuffer.wrap(hash, hash[19] & 0xf, 4).getInt() & 0x7fffffff) % 1_000_000);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}

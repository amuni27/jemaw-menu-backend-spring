package com.agafari.com.email;

import com.agafari.com.security.PasswordResetTokens;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * AGF-S2-32: transactional email settings ({@code app.email.*}). An empty provider means no email is sent; production
 * refuses that and every incomplete or invalid setting (PO E4). Problems name the setting and never show a value.
 */
public final class EmailSettings {

    static final String PROVIDER = "resend";
    static final String RESET_PATH = "/auth/reset-password";
    static final String VERIFY_PATH = "/auth/verify-email";

    private static final Profiles PRODUCTION = Profiles.of("prod", "production");
    private static final Profiles DEMO = Profiles.of("demo");
    private static final Pattern ADDRESS = Pattern.compile("[A-Za-z0-9._%+-]{1,64}@((?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\\.)+[A-Za-z]{2,63})");
    private static final Pattern NAMED_ADDRESS = Pattern.compile("[^<>\"@,;:\\\\\\p{Cntrl}]{1,64} <([^<>]+)>");
    private static final Pattern PUBLIC_HOST = Pattern.compile("(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\\.)+[A-Za-z]{2,63}");
    /** Shared domains whose DNS Agafari can't control. */
    private static final List<String> FOREIGN_SENDER_DOMAINS = List.of("onrender.com", "resend.dev");

    private final boolean enabled;
    private final String apiKey;
    private final String sender;
    private final String replyTo;

    private EmailSettings(boolean enabled, String apiKey, String sender, String replyTo) {
        this.enabled = enabled;
        this.apiKey = apiKey;
        this.sender = sender;
        this.replyTo = replyTo;
    }

    /** Whether this is one plain address, such as {@code name@example.com}, that fits an account. */
    public static boolean isAddress(String value) {
        return value.length() <= 255 && ADDRESS.matcher(value).matches();
    }

    /** The settings, or an {@link IllegalStateException} listing every problem. */
    public static EmailSettings from(Environment env) {
        List<String> problems = problems(env);
        if (!problems.isEmpty()) {
            throw new IllegalStateException("Email configuration refused (AGF-S2-32): " + String.join("; ", problems));
        }
        String replyTo = value(env, "app.email.reply-to");
        return new EmailSettings(PROVIDER.equals(value(env, "app.email.provider")), value(env, "app.email.api-key"),
                value(env, "app.email.from").strip(), replyTo.isBlank() ? null : replyTo.strip());
    }

    /** Every reason these settings can't be used here; empty when they can. */
    public static List<String> problems(Environment env) {
        List<String> problems = new ArrayList<>();
        boolean production = env.acceptsProfiles(PRODUCTION);
        String provider = value(env, "app.email.provider");

        if (provider.isEmpty()) {
            if (!production) return problems;
            problems.add("APP_EMAIL_PROVIDER is not set");
        } else if (!PROVIDER.equals(provider)) {
            problems.add("APP_EMAIL_PROVIDER is not a supported provider");
        } else if (env.acceptsProfiles(DEMO)) {
            problems.add("APP_EMAIL_PROVIDER must be empty in the demo, which never sends real email");
        }
        if (!production && !PROVIDER.equals(provider)) return problems;

        String key = value(env, "app.email.api-key");
        if (key.isBlank()) problems.add("APP_EMAIL_API_KEY is not set");
        else if (!key.chars().allMatch(c -> c > 0x20 && c < 0x7f)) problems.add("APP_EMAIL_API_KEY contains a space, line break or other invalid character");

        String from = value(env, "app.email.from");
        if (from.isBlank()) problems.add("APP_EMAIL_FROM is not set");
        else if (addressDomain(from.strip()) == null) problems.add("APP_EMAIL_FROM is not one valid address, such as Name <no-reply@your-domain>");
        else if (FOREIGN_SENDER_DOMAINS.stream().anyMatch(d -> addressDomain(from.strip()).equals(d) || addressDomain(from.strip()).endsWith("." + d))) {
            problems.add("APP_EMAIL_FROM must use a domain Agafari controls");
        }
        String replyTo = value(env, "app.email.reply-to");
        if (!replyTo.isBlank() && addressDomain(replyTo.strip()) == null) problems.add("APP_EMAIL_REPLY_TO is not one valid address");

        if (production) productionLinks(env, problems);
        return problems;
    }

    private static void productionLinks(Environment env, List<String> problems) {
        String secretProblem = PasswordResetTokens.secretProblem(value(env, "app.password-reset.secret"), value(env, "app.jwt.secret"));
        if (secretProblem != null) problems.add(secretProblem);
        String resetLink = value(env, "app.password-reset.link-base-url");
        if (resetLink.isBlank()) problems.add("APP_PASSWORD_RESET_LINK_BASE_URL is not set");
        else if (!publicPage(resetLink, RESET_PATH)) problems.add("APP_PASSWORD_RESET_LINK_BASE_URL must be https://<public host>" + RESET_PATH);

        // Verification stays off while both are empty; half a configuration is a mistake
        boolean verifySecret = !value(env, "app.email-verification.secret").isBlank();
        String verifyLink = value(env, "app.email-verification.link-base-url");
        if (verifySecret && verifyLink.isBlank()) problems.add("APP_EMAIL_VERIFICATION_LINK_BASE_URL is not set although its secret is");
        else if (!verifySecret && !verifyLink.isBlank()) problems.add("APP_EMAIL_VERIFICATION_SECRET is not set although its link address is");
        else if (verifySecret && !publicPage(verifyLink, VERIFY_PATH)) problems.add("APP_EMAIL_VERIFICATION_LINK_BASE_URL must be https://<public host>" + VERIFY_PATH);
    }

    private static boolean publicPage(String url, String path) {
        try {
            URI uri = URI.create(url);
            return "https".equals(uri.getScheme()) && uri.getHost() != null && PUBLIC_HOST.matcher(uri.getHost()).matches()
                    && uri.getUserInfo() == null && uri.getRawQuery() == null && uri.getRawFragment() == null
                    && uri.getRawPath().replaceAll("/+$", "").equals(path);
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    /** The lower-case domain of {@code address} or {@code Name <address>}; null when it isn't exactly one valid address. */
    private static String addressDomain(String value) {
        Matcher named = NAMED_ADDRESS.matcher(value);
        Matcher address = ADDRESS.matcher(named.matches() ? named.group(1) : value);
        return address.matches() ? address.group(1).toLowerCase(Locale.ROOT) : null;
    }

    private static String value(Environment env, String property) {
        String v = env.getProperty(property);
        return v == null ? "" : v;
    }

    /** False: nothing is sent. */
    public boolean enabled() {
        return enabled;
    }

    String apiKey() {
        return apiKey;
    }

    String sender() {
        return sender;
    }

    /** Null when no reply address is configured. */
    String replyTo() {
        return replyTo;
    }

    @Override
    public String toString() {
        return "EmailSettings[enabled=" + enabled + "]";
    }
}

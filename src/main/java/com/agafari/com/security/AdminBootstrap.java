package com.agafari.com.security;

import com.agafari.com.email.EmailSettings;
import com.agafari.com.enums.UserRole;
import com.agafari.com.enums.UserStatus;
import com.agafari.com.jpa.entity.User;
import com.agafari.com.jpa.repository.UserRepository;
import com.agafari.com.validation.StrongPasswordValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Locale;
import java.util.UUID;

/**
 * AGF E4-M1: creates the first Super Admin during startup (before the web server starts), once. Outside production it runs only
 * when the environment is explicitly authorized ({@code app.admin.bootstrap.environment-authorized}, set only in local/test
 * profile files) and both {@code APP_ADMIN_BOOTSTRAP_EMAIL} and {@code APP_ADMIN_BOOTSTRAP_PASSWORD} are set.
 * <p>
 * AGF-S2-66: with the {@code prod} profile, the email alone creates the admin with a random password nobody knows; the admin
 * sets their own with "Forgot password". A password in production's settings is refused.
 * <p>
 * It never resets a password, never promotes an existing account and never creates a second admin. Refusals stop the startup.
 * The password is never logged and the email only masked.
 */
@Slf4j
@Component
public class AdminBootstrap implements SmartInitializingSingleton {

    public enum Result { NOT_REQUESTED, CREATED, ALREADY_BOOTSTRAPPED }

    private final UserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final AdminAuditService audit;
    private final Environment environment;
    private final TransactionTemplate transaction;
    private final String email;
    private final String password;
    private final boolean environmentAuthorized;

    public AdminBootstrap(UserRepository users, PasswordEncoder passwordEncoder, AdminAuditService audit, Environment environment,
                          PlatformTransactionManager transactionManager,
                          @Value("${app.admin.bootstrap.email:}") String email,
                          @Value("${app.admin.bootstrap.password:}") String password,
                          @Value("${app.admin.bootstrap.environment-authorized:false}") boolean environmentAuthorized) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.audit = audit;
        this.environment = environment;
        this.transaction = new TransactionTemplate(transactionManager); // the admin and its audit row commit together
        this.email = email;
        this.password = password;
        this.environmentAuthorized = environmentAuthorized;
    }

    /** Runs once every component (incl. Flyway and JPA) is ready but before the web server starts: a refusal stops the
     *  application before it serves any request (fail closed). */
    @Override
    public void afterSingletonsInstantiated() {
        bootstrap(email, password, environmentAuthorized, environment.acceptsProfiles(Profiles.of("prod")));
    }

    public Result bootstrap(String rawEmail, String rawPassword, boolean authorized, boolean prodProfile) {
        if (prodProfile) return bootstrapInProduction(rawEmail, rawPassword);
        if (isBlank(rawEmail) || isBlank(rawPassword)) return Result.NOT_REQUESTED;
        if (!authorized) throw refused("Admin bootstrap is not authorized in this environment");

        return transaction.execute(status -> {
            if (alreadyBootstrapped()) return Result.ALREADY_BOOTSTRAPPED;
            if (!new StrongPasswordValidator().isValid(rawPassword, null)) {
                throw refused("The bootstrap password doesn't meet the password policy");
            }
            return create(rawEmail, rawPassword);
        });
    }

    private Result bootstrapInProduction(String rawEmail, String rawPassword) {
        if (!isBlank(rawPassword)) throw refused("APP_ADMIN_BOOTSTRAP_PASSWORD is not allowed in production");
        if (isBlank(rawEmail)) return Result.NOT_REQUESTED;
        return transaction.execute(status -> {
            if (alreadyBootstrapped()) return Result.ALREADY_BOOTSTRAPPED;
            if (!EmailSettings.isAddress(rawEmail.trim())) throw refused("APP_ADMIN_BOOTSTRAP_EMAIL is not a valid email address");
            return create(rawEmail, unknownPassword());
        });
    }

    private boolean alreadyBootstrapped() {
        if (!users.existsByRole(UserRole.ADMIN)) return false;
        log.info("event=admin.bootstrap.skipped reason=already_bootstrapped");
        return true;
    }

    private static String unknownPassword() {
        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        return Base64.getEncoder().encodeToString(random);
    }

    private Result create(String rawEmail, String rawPassword) {
        String normalized = rawEmail.trim().toLowerCase(Locale.ROOT);
        if (users.findByEmail(normalized).isPresent()) throw refused("The bootstrap email already belongs to an account");

        User admin = new User();
        admin.setId(UUID.randomUUID().toString());
        admin.setFullName("Super Admin");
        admin.setEmail(normalized);
        admin.setPasswordHash(passwordEncoder.encode(rawPassword));
        admin.setRole(UserRole.ADMIN);
        admin.setStatus(UserStatus.ACTIVE);
        admin.setEmailVerifiedAt(Instant.now()); // S2-22 never applies to the platform admin
        users.save(admin);

        audit.success(AdminAuditService.BOOTSTRAP_CREATED, null, AdminAuditService.SYSTEM, "USER", admin.getId());
        log.info("event=admin.bootstrap.created email={} userId={}", LogMasking.maskEmail(normalized), admin.getId());
        return Result.CREATED;
    }

    private static IllegalStateException refused(String reason) {
        log.error("event=admin.bootstrap.refused reason=\"{}\"", reason);
        return new IllegalStateException(reason);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}

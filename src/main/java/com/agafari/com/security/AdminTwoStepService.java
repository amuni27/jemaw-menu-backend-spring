package com.agafari.com.security;

import com.agafari.com.dto.response.AdminBackupCodes;
import com.agafari.com.dto.response.AdminTwoStepChallenge;
import com.agafari.com.dto.response.AdminTwoStepResponse;
import com.agafari.com.dto.response.AdminTwoStepState;
import com.agafari.com.enums.UserRole;
import com.agafari.com.enums.UserStatus;
import com.agafari.com.exception.AdminTwoStepException;
import com.agafari.com.jpa.entity.AdminBackupCode;
import com.agafari.com.jpa.entity.AdminTwoStep;
import com.agafari.com.jpa.entity.User;
import com.agafari.com.jpa.repository.AdminBackupCodeRepository;
import com.agafari.com.jpa.repository.AdminTwoStepRepository;
import com.agafari.com.jpa.repository.UserRepository;
import com.agafari.com.service.JwtService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * AGF-S2-69: the second step of the Super Admin sign-in. A code from the app is accepted once, for the current 30 seconds and
 * one step before or after (clocks differ a little); a backup code works once. Every try counts against the limit before the
 * code is looked at, and the account row is locked meanwhile, so parallel requests gain nothing.
 */
@Slf4j
@Service
public class AdminTwoStepService {

    private static final int KEY_BYTES = 20;
    private static final int BACKUP_CODES = 10;
    private static final int BACKUP_CODE_LENGTH = 10;
    private static final String BACKUP_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"; // no I, O, 0 or 1
    private static final SecureRandom RANDOM = new SecureRandom();

    private final UserRepository users;
    private final AdminTwoStepRepository twoSteps;
    private final AdminBackupCodeRepository backupCodes;
    private final AdminTwoStepCrypto crypto;
    private final AuthRateLimiter rateLimiter;
    private final AdminAuditService audit;
    private final JwtService jwtService;
    private final TransactionTemplate transaction;
    private final Duration tokenLifetime;
    private final Clock clock = Clock.systemUTC();

    public AdminTwoStepService(UserRepository users, AdminTwoStepRepository twoSteps, AdminBackupCodeRepository backupCodes, AdminTwoStepCrypto crypto,
                               AuthRateLimiter rateLimiter, AdminAuditService audit, JwtService jwtService, PlatformTransactionManager transactionManager,
                               @Value("${app.admin.jwt-expires-minutes:30}") long tokenMinutes) {
        this.users = users;
        this.twoSteps = twoSteps;
        this.backupCodes = backupCodes;
        this.crypto = crypto;
        this.rateLimiter = rateLimiter;
        this.audit = audit;
        this.jwtService = jwtService;
        this.transaction = new TransactionTemplate(transactionManager);
        this.tokenLifetime = Duration.ofMinutes(tokenMinutes);
    }

    /** After a right password: what the admin must do next. Stores nothing. */
    public AdminTwoStepChallenge challenge(User admin) {
        Instant now = clock.instant();
        if (twoSteps.findById(admin.getId()).filter(AdminTwoStep::isSetUp).isPresent()) {
            return new AdminTwoStepChallenge(AdminTwoStepChallenge.Status.CODE_REQUIRED,
                    crypto.ticket(admin.getId(), admin.getPasswordHash(), Optional.empty(), now), null, null);
        }
        byte[] key = new byte[KEY_BYTES];
        RANDOM.nextBytes(key);
        String ticket = crypto.ticket(admin.getId(), admin.getPasswordHash(), Optional.of(crypto.encrypt(key, admin.getId())), now);
        return new AdminTwoStepChallenge(AdminTwoStepChallenge.Status.SETUP_REQUIRED, ticket, Totp.base32(key), Totp.uri(admin.getEmail(), key));
    }

    /** The ticket and a code: finishes the sign-in, and the setup when it is the first one. */
    public AdminTwoStepResponse finish(String rawTicket, String rawCode) {
        AdminTwoStepCrypto.Ticket ticket = crypto.verify(rawTicket, clock.instant()).orElseThrow(AdminTwoStepException::signInAgain);
        rateLimiter.countTwoStep(ticket.userId());
        AdminTwoStepResponse response = transaction.execute(status -> {
            User admin = lockedAdmin(ticket.userId()).filter(u -> crypto.boundTo(ticket, u.getPasswordHash())).orElseThrow(AdminTwoStepException::signInAgain);
            AdminTwoStep twoStep = twoSteps.findById(admin.getId()).orElseGet(() -> new AdminTwoStep(admin.getId()));
            if (twoStep.isSetUp() == ticket.encryptedKey().isPresent()) throw AdminTwoStepException.signInAgain(); // changed since the password step
            List<String> newCodes = ticket.encryptedKey().isPresent() ? setUp(admin, twoStep, ticket.encryptedKey().get(), rawCode) : null;
            if (newCodes == null) checkCode(admin, twoStep, rawCode);
            audit.success(AdminAuditService.LOGIN_SUCCEEDED, admin.getId(), label(admin), null, null);
            String token = jwtService.signTwoStepToken(admin.getEmail(), admin.getId(), admin.getRole().name(), tokenLifetime);
            return new AdminTwoStepResponse(token, AdminAuthService.summary(admin), newCodes, backupCodes.countByUserIdAndUsedAtIsNull(admin.getId()));
        });
        rateLimiter.twoStepSucceeded(ticket.userId());
        log.info("event=admin.login.success userId={}", ticket.userId());
        return response;
    }

    public AdminTwoStepState state(String userId) {
        return new AdminTwoStepState(crypto.required(), backupCodes.countByUserIdAndUsedAtIsNull(userId));
    }

    /** Replaces the backup codes; needs a code from the app, so an open browser or a found backup code isn't enough. */
    public AdminBackupCodes renewBackupCodes(String userId, String rawCode) {
        rateLimiter.countTwoStep(userId);
        AdminBackupCodes response = transaction.execute(status -> {
            User admin = lockedAdmin(userId).orElseThrow(AdminTwoStepException::signInAgain);
            AdminTwoStep twoStep = twoSteps.findById(userId).filter(AdminTwoStep::isSetUp).orElseThrow(AdminTwoStepException::signInAgain);
            useAppCode(twoStep, crypto.decrypt(twoStep.getSecretEncrypted(), userId), normalize(rawCode), admin, AdminAuditService.TWO_STEP_BACKUP_CODES_RENEWED);
            List<String> codes = replaceBackupCodes(userId);
            audit.success(AdminAuditService.TWO_STEP_BACKUP_CODES_RENEWED, userId, label(admin), "USER", userId);
            return new AdminBackupCodes(codes);
        });
        rateLimiter.twoStepSucceeded(userId);
        return response;
    }

    // ------------------------------------------------------------------ internals

    private Optional<User> lockedAdmin(String userId) {
        return users.findByIdForUpdate(userId).filter(u -> u.getRole() == UserRole.ADMIN && u.getStatus() == UserStatus.ACTIVE);
    }

    private List<String> setUp(User admin, AdminTwoStep twoStep, String encryptedKey, String rawCode) {
        useAppCode(twoStep, crypto.decrypt(encryptedKey, admin.getId()), normalize(rawCode), admin, AdminAuditService.LOGIN_FAILED);
        twoStep.setSecretEncrypted(encryptedKey);
        twoStep.setSetUpAt(clock.instant());
        twoSteps.save(twoStep);
        List<String> codes = replaceBackupCodes(admin.getId());
        audit.success(AdminAuditService.TWO_STEP_SET_UP, admin.getId(), label(admin), "USER", admin.getId());
        return codes;
    }

    private void checkCode(User admin, AdminTwoStep twoStep, String rawCode) {
        String code = normalize(rawCode);
        if (code.length() != BACKUP_CODE_LENGTH) {
            useAppCode(twoStep, crypto.decrypt(twoStep.getSecretEncrypted(), admin.getId()), code, admin, AdminAuditService.LOGIN_FAILED);
            return;
        }
        if (backupCodes.use(admin.getId(), crypto.backupCodeHash(admin.getId(), code), clock.instant()) != 1) throw wrongCode(admin, AdminAuditService.LOGIN_FAILED);
        audit.success(AdminAuditService.TWO_STEP_BACKUP_CODE_USED, admin.getId(), label(admin), "USER", admin.getId());
    }

    private void useAppCode(AdminTwoStep twoStep, byte[] key, String code, User admin, String failedAction) {
        OptionalLong step = matchingStep(key, code, twoStep.getLastUsedStep());
        if (step.isEmpty()) throw wrongCode(admin, failedAction);
        twoStep.setLastUsedStep(step.getAsLong());
    }

    private OptionalLong matchingStep(byte[] key, String code, long lastUsed) {
        long now = Totp.stepAt(clock.instant());
        for (long step = now - 1; step <= now + 1; step++) {
            if (step > lastUsed && AdminTwoStepCrypto.same(Totp.code(key, step), code)) return OptionalLong.of(step);
        }
        return OptionalLong.empty();
    }

    private AdminTwoStepException wrongCode(User admin, String failedAction) {
        audit.failure(failedAction, admin.getId(), label(admin), "wrong_code"); // its own transaction: it stays
        log.warn("event=admin.two_step.wrong_code userId={}", admin.getId());
        return AdminTwoStepException.wrongCode();
    }

    private List<String> replaceBackupCodes(String userId) {
        backupCodes.deleteAllOf(userId);
        Set<String> codes = new LinkedHashSet<>();
        while (codes.size() < BACKUP_CODES) codes.add(randomBackupCode());
        backupCodes.saveAll(codes.stream().map(c -> new AdminBackupCode(userId, crypto.backupCodeHash(userId, c))).toList());
        backupCodes.flush();
        return codes.stream().map(c -> c.substring(0, 5) + "-" + c.substring(5)).toList();
    }

    private static String randomBackupCode() {
        StringBuilder code = new StringBuilder();
        for (int i = 0; i < BACKUP_CODE_LENGTH; i++) code.append(BACKUP_ALPHABET.charAt(RANDOM.nextInt(BACKUP_ALPHABET.length())));
        return code.toString();
    }

    /** Spaces and dashes don't matter, nor do small letters. */
    private static String normalize(String code) {
        return code == null ? "" : code.replaceAll("[\\s-]", "").toUpperCase(Locale.ROOT);
    }

    private static String label(User admin) {
        return LogMasking.maskEmail(admin.getEmail());
    }
}

package com.agafari.com.security;

import com.agafari.com.enums.UserRole;
import com.agafari.com.jpa.entity.AdminTwoStep;
import com.agafari.com.jpa.entity.User;
import com.agafari.com.jpa.repository.AdminBackupCodeRepository;
import com.agafari.com.jpa.repository.AdminTwoStepRepository;
import com.agafari.com.jpa.repository.UserRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Locale;

/**
 * AGF-S2-69: the emergency reset, when the phone and all backup codes are lost. A start with
 * {@code APP_ADMIN_TWO_STEP_RESET_EMAIL} set to a Super Admin's address removes their second step once; the next sign-in sets
 * up a new one. Later starts with the same setting change nothing, and a start without it makes a future reset possible.
 * An address that isn't a Super Admin's never stops the start: restaurants must stay online.
 */
@Slf4j
@Component
public class AdminTwoStepReset implements SmartInitializingSingleton {

    public enum Result { NOT_REQUESTED, NO_SUCH_ADMIN, ALREADY_DONE, RESET }

    private final UserRepository users;
    private final AdminTwoStepRepository twoSteps;
    private final AdminBackupCodeRepository backupCodes;
    private final AdminAuditService audit;
    private final TransactionTemplate transaction;
    private final String email;

    public AdminTwoStepReset(UserRepository users, AdminTwoStepRepository twoSteps, AdminBackupCodeRepository backupCodes, AdminAuditService audit,
                             PlatformTransactionManager transactionManager, @Value("${app.admin.two-step.reset-email:}") String email) {
        this.users = users;
        this.twoSteps = twoSteps;
        this.backupCodes = backupCodes;
        this.audit = audit;
        this.transaction = new TransactionTemplate(transactionManager);
        this.email = email;
    }

    @Override
    public void afterSingletonsInstantiated() {
        reset(email);
    }

    public Result reset(String rawEmail) {
        return transaction.execute(status -> {
            if (rawEmail == null || rawEmail.isBlank()) {
                twoSteps.forgetResetsExcept("");
                return Result.NOT_REQUESTED;
            }
            User admin = users.findByEmail(rawEmail.trim().toLowerCase(Locale.ROOT)).filter(u -> u.getRole() == UserRole.ADMIN).orElse(null);
            if (admin == null) {
                log.error("event=admin.two_step.reset_refused reason=\"APP_ADMIN_TWO_STEP_RESET_EMAIL isn't the address of a Super Admin\"");
                return Result.NO_SUCH_ADMIN;
            }
            twoSteps.forgetResetsExcept(admin.getId());
            AdminTwoStep twoStep = twoSteps.findById(admin.getId()).orElseGet(() -> new AdminTwoStep(admin.getId()));
            if (twoStep.isResetDone()) {
                log.warn("event=admin.two_step.reset_skipped reason=\"already done; remove APP_ADMIN_TWO_STEP_RESET_EMAIL\"");
                return Result.ALREADY_DONE;
            }
            backupCodes.deleteAllOf(admin.getId());
            twoStep.setSecretEncrypted(null);
            twoStep.setSetUpAt(null);
            twoStep.setResetDone(true);
            twoSteps.save(twoStep);
            audit.success(AdminAuditService.TWO_STEP_RESET, null, AdminAuditService.SYSTEM, "USER", admin.getId());
            log.warn("event=admin.two_step.reset userId={} next=\"sign in, set it up again and remove APP_ADMIN_TWO_STEP_RESET_EMAIL\"", admin.getId());
            return Result.RESET;
        });
    }
}

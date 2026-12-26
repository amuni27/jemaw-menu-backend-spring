package com.agafari.com.security;

import com.agafari.com.jpa.entity.AdminAuditEvent;
import com.agafari.com.jpa.repository.AdminAuditEventRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;

/**
 * AGF E4-M1: records important Super Admin actions in the append-only audit table. Callers pass fixed action names and
 * short reason categories only: never passwords, tokens, secrets or raw emails (actors are a user id and a masked label).
 */
@Service
@RequiredArgsConstructor
public class AdminAuditService {

    public static final String BOOTSTRAP_CREATED = "ADMIN_BOOTSTRAP_CREATED";
    public static final String PASSWORD_RESET = "ADMIN_PASSWORD_RESET";
    public static final String LOGIN_SUCCEEDED = "ADMIN_LOGIN_SUCCEEDED";
    public static final String LOGIN_FAILED = "ADMIN_LOGIN_FAILED";
    // AGF-S2-69
    public static final String TWO_STEP_SET_UP = "ADMIN_TWO_STEP_SET_UP";
    public static final String TWO_STEP_BACKUP_CODE_USED = "ADMIN_TWO_STEP_BACKUP_CODE_USED";
    public static final String TWO_STEP_BACKUP_CODES_RENEWED = "ADMIN_TWO_STEP_BACKUP_CODES_RENEWED";
    public static final String TWO_STEP_RESET = "ADMIN_TWO_STEP_RESET";
    public static final String SYSTEM = "system";

    private final AdminAuditEventRepository events;
    private final Clock clock = Clock.systemUTC();

    /** Written with the caller's transaction (the action and its audit row commit together). */
    @Transactional
    public void success(String action, String actorUserId, String actorLabel, String targetType, String targetId) {
        success(action, actorUserId, actorLabel, targetType, targetId, null);
    }

    /** As above, with a short, secret-free detail (e.g. E4-M2 "SETTING_2 [MODEL_2] (was SETTING_1 [MODEL_1])"). */
    @Transactional
    public void success(String action, String actorUserId, String actorLabel, String targetType, String targetId, String detail) {
        events.save(new AdminAuditEvent(clock.instant(), actorUserId, actorLabel, action, targetType, targetId, "SUCCESS", detail));
    }

    /** Written in its own transaction, so it persists although the request that triggered it fails. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void failure(String action, String actorUserId, String actorLabel, String reason) {
        failure(action, actorUserId, actorLabel, null, null, reason);
    }

    /** As above, naming what failed (e.g. E4-M5 TRIAL_START_FAILED for a restaurant, so the trial can be started by hand). */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void failure(String action, String actorUserId, String actorLabel, String targetType, String targetId, String reason) {
        events.save(new AdminAuditEvent(clock.instant(), actorUserId, actorLabel, action, targetType, targetId, "FAILURE", reason));
    }
}

package com.agafari.com.service;

import com.agafari.com.enums.UserRole;
import com.agafari.com.jpa.entity.OwnerActivityEvent;
import com.agafari.com.jpa.entity.User;
import com.agafari.com.jpa.repository.BusinessRepository;
import com.agafari.com.jpa.repository.OwnerActivityEventRepository;
import com.agafari.com.security.CurrentUser;
import com.agafari.com.security.LogMasking;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.util.List;
import java.util.Map;

/**
 * AGF-S2-67: the history of important owner changes. A change and its entry are saved together or not at all; only sign-ins
 * go on without their entry. Callers pass names, prices and masked addresses only: never passwords, tokens, full email
 * addresses, phone numbers or IP addresses.
 */
@Slf4j
@Service
public class OwnerActivityService {

    public static final String SIGN_IN_SUCCEEDED = "SIGN_IN_SUCCEEDED";
    public static final String SIGN_IN_FAILED = "SIGN_IN_FAILED";
    public static final String SIGN_IN_EMAIL_CHANGED = "SIGN_IN_EMAIL_CHANGED";
    public static final String PASSWORD_CHANGED = "PASSWORD_CHANGED";
    public static final String PASSWORD_RESET = "PASSWORD_RESET";
    public static final String DISH_PRICE_CHANGED = "DISH_PRICE_CHANGED";
    public static final String SPECIAL_PRICE_CHANGED = "SPECIAL_PRICE_CHANGED";
    public static final String CATEGORY_DISCOUNT_CHANGED = "CATEGORY_DISCOUNT_CHANGED";
    public static final String MENU_PUBLISHED = "MENU_PUBLISHED";
    public static final String MENU_UNPUBLISHED = "MENU_UNPUBLISHED";
    public static final String MENU_DELETED = "MENU_DELETED"; // old value = number of dishes
    public static final String CATEGORY_DELETED = "CATEGORY_DELETED";
    public static final String DISH_DELETED = "DISH_DELETED";
    public static final String SPECIAL_DELETED = "SPECIAL_DELETED";
    public static final String CATEGORY_DISCOUNT_DELETED = "CATEGORY_DISCOUNT_DELETED";

    public static final String MENU = "MENU";
    public static final String CATEGORY = "CATEGORY";
    public static final String DISH = "DISH";
    public static final String SPECIAL = "SPECIAL";
    public static final String CATEGORY_DISCOUNT = "CATEGORY_DISCOUNT";

    /** AGF-S2-68: the parts a Super Admin can narrow the history to. Every action above belongs to exactly one. */
    public static final Map<String, List<String>> GROUPS = Map.of(
            "account", List.of(SIGN_IN_SUCCEEDED, SIGN_IN_FAILED, SIGN_IN_EMAIL_CHANGED, PASSWORD_CHANGED, PASSWORD_RESET),
            "prices", List.of(DISH_PRICE_CHANGED, SPECIAL_PRICE_CHANGED, CATEGORY_DISCOUNT_CHANGED),
            "publishing", List.of(MENU_PUBLISHED, MENU_UNPUBLISHED),
            "deletes", List.of(MENU_DELETED, CATEGORY_DELETED, DISH_DELETED, SPECIAL_DELETED, CATEGORY_DISCOUNT_DELETED));

    private final OwnerActivityEventRepository events;
    private final BusinessRepository businesses;
    private final CurrentUser currentUser;
    private final TransactionTemplate ownTransaction;
    private final Clock clock = Clock.systemUTC();

    public OwnerActivityService(OwnerActivityEventRepository events, BusinessRepository businesses, CurrentUser currentUser,
                                PlatformTransactionManager transactions) {
        this.events = events;
        this.businesses = businesses;
        this.currentUser = currentUser;
        this.ownTransaction = new TransactionTemplate(transactions);
        this.ownTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** A change by the signed-in owner to something in their restaurant, in the caller's transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void change(String action, String targetType, String targetId, String targetName, String oldValue, String newValue) {
        events.save(new OwnerActivityEvent(clock.instant(), currentUser.businessId(), currentUser.userId(),
                LogMasking.maskEmail(currentUser.email()), action, targetType, targetId, targetName, oldValue, newValue));
    }

    /** A change to an owner's own account, in the caller's transaction. Accounts without a restaurant have no history here. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void account(String action, User user) {
        saveForAccount(action, user, null, null);
    }

    /** As above; the addresses are stored masked. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void emailChanged(User user, String oldEmail, String newEmail) {
        saveForAccount(SIGN_IN_EMAIL_CHANGED, user, LogMasking.maskEmail(oldEmail), LogMasking.maskEmail(newEmail));
    }

    /** A sign-in, in its own transaction. The owner gets the same answer when the entry can't be saved. */
    public void signIn(String action, User user) {
        try {
            ownTransaction.executeWithoutResult(status -> saveForAccount(action, user, null, null));
        } catch (RuntimeException e) {
            log.error("event=owner_activity.not_recorded action={} userId={} errorClass={}", action, user.getId(), e.getClass().getSimpleName());
        }
    }

    private void saveForAccount(String action, User user, String oldValue, String newValue) {
        if (user.getRole() == UserRole.ADMIN) return; // Super Admins have the admin audit log
        businesses.findByOwnerId(user.getId()).ifPresent(business -> events.save(new OwnerActivityEvent(clock.instant(), business.getId(),
                user.getId(), LogMasking.maskEmail(user.getEmail()), action, null, null, null, oldValue, newValue)));
    }

    /** "9.50"; null when there is no price. */
    public static String price(BigDecimal price) {
        return price == null ? null : price.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();
    }

    /** "20%"; null when there is no discount. */
    public static String percent(Integer percent) {
        return percent == null ? null : percent + "%";
    }
}

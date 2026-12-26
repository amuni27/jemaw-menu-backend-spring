package com.agafari.com.service;

import com.agafari.com.dto.request.MenuColorsSwitchRequest;
import com.agafari.com.dto.response.MenuColorsSwitchResponse;
import com.agafari.com.exception.ConflictException;
import com.agafari.com.exception.FieldValidationException;
import com.agafari.com.exception.MenuColorsVersionConflictException;
import com.agafari.com.jpa.entity.MenuColorsSwitch;
import com.agafari.com.jpa.repository.BusinessMenuPaletteRepository;
import com.agafari.com.jpa.repository.MenuColorsSwitchRepository;
import com.agafari.com.jpa.repository.UserRepository;
import com.agafari.com.security.AdminAuditService;
import com.agafari.com.security.LogMasking;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.Map;
import java.util.Objects;

/**
 * AGF-S2-62: whether owners can choose menu colors, for all restaurants. Two locks: the server setting
 * {@code app.menu-palettes-enabled} releases the feature (default false), then a Super Admin turns it on or off, off at
 * first. It is read for each request, so a change works at once on every server. Each change is audited together with it.
 */
@Service
public class MenuColorsSwitchService {

    public static final String CHANGED = "MENU_COLORS_CHANGED";
    private static final String TARGET = "MENU_COLORS";

    private final MenuColorsSwitchRepository switches;
    private final BusinessMenuPaletteRepository palettes;
    private final UserRepository users;
    private final AdminAuditService audit;
    private final TransactionTemplate transaction;
    private final Clock clock = Clock.systemUTC();
    private volatile boolean released;

    public MenuColorsSwitchService(MenuColorsSwitchRepository switches, BusinessMenuPaletteRepository palettes, UserRepository users,
                                   AdminAuditService audit, PlatformTransactionManager transactionManager,
                                   @Value("${app.menu-palettes-enabled:false}") boolean released) {
        this.switches = switches;
        this.palettes = palettes;
        this.users = users;
        this.audit = audit;
        this.transaction = new TransactionTemplate(transactionManager); // the change and its audit row commit together
        this.released = released;
    }

    /** Tests only: the release itself comes from configuration. */
    public void setReleased(boolean released) {
        this.released = released;
    }

    /** Whether owners can choose colors and guests see them. */
    public boolean isOn() {
        return released && switches.findById(MenuColorsSwitch.ID).map(MenuColorsSwitch::isEnabled).orElse(false);
    }

    public MenuColorsSwitchResponse current() {
        return response(switches.findById(MenuColorsSwitch.ID).orElse(null));
    }

    public MenuColorsSwitchResponse change(MenuColorsSwitchRequest request, String adminId, String adminEmail) {
        if (!released) throw new ConflictException("Menu colors aren't released on this server yet.");
        if (request.enabled() == null) throw new FieldValidationException(Map.of("enabled", "Choose on or off"));
        try {
            return transaction.execute(status -> apply(request.enabled(), request.rowVersion(), adminId, LogMasking.maskEmail(adminEmail)));
        } catch (OptimisticLockingFailureException e) { // changed at the same moment
            throw new MenuColorsVersionConflictException();
        } catch (DataIntegrityViolationException e) { // first changed at the same moment; anything else is a real error
            if (request.rowVersion() != null || !switches.existsById(MenuColorsSwitch.ID)) throw e;
            throw new MenuColorsVersionConflictException();
        }
    }

    private MenuColorsSwitchResponse apply(boolean on, Long seen, String adminId, String actor) {
        MenuColorsSwitch saved = switches.findById(MenuColorsSwitch.ID).orElse(null);
        if (!Objects.equals(saved == null ? null : saved.getRowVersion(), seen)) throw new MenuColorsVersionConflictException();
        boolean was = saved != null && saved.isEnabled();
        if (was == on) return response(saved); // unchanged, so nothing is saved or audited
        MenuColorsSwitch next = saved == null ? new MenuColorsSwitch() : saved;
        next.turn(on, clock.instant(), adminId);
        next = switches.saveAndFlush(next);
        audit.success(CHANGED, adminId, actor, TARGET, null, (on ? "on" : "off") + " (was " + (was ? "on" : "off") + ")");
        return response(next);
    }

    private MenuColorsSwitchResponse response(MenuColorsSwitch s) {
        long choices = palettes.countByPaletteIn(MenuPaletteService.PALETTES.stream().filter(p -> !MenuPaletteService.CLASSIC.equals(p)).toList());
        if (s == null) return new MenuColorsSwitchResponse(released, false, null, null, null, choices);
        String changedBy = users.findById(s.getUpdatedBy()).map(u -> LogMasking.maskEmail(u.getEmail())).orElse("unknown");
        return new MenuColorsSwitchResponse(released, s.isEnabled(), s.getRowVersion(), s.getUpdatedAt(), changedBy, choices);
    }
}

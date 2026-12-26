package com.agafari.com.service;

import com.agafari.com.dto.request.MenuPaletteRequest;
import com.agafari.com.dto.response.MenuPaletteResponse;
import com.agafari.com.dto.response.PublicBusinessMenuResponse;
import com.agafari.com.exception.ConflictException;
import com.agafari.com.exception.FieldValidationException;
import com.agafari.com.exception.MenuPaletteVersionConflictException;
import com.agafari.com.jpa.entity.BusinessMenuPalette;
import com.agafari.com.jpa.repository.BusinessMenuPaletteRepository;
import com.agafari.com.security.CurrentUser;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * AGF-S2-41: one approved guest menu palette per restaurant, stored by name. Only while menu colors are released and turned
 * on ({@link MenuColorsSwitchService}, AGF-S2-62); while off every menu is Agafari Classic, publishing is refused and saved
 * choices are kept. Guests get a name only for an approved palette other than Classic; anything else, also an
 * error, means Classic and never stops the menu.
 */
@Slf4j
@Service
public class MenuPaletteService {

    public static final String CLASSIC = "classic";
    /** The approved palettes; the website's menuPalettes.ts holds their colors. */
    public static final Set<String> PALETTES = Set.of(CLASSIC, "coffee-house", "berbere", "blue-nile", "honey", "jacaranda");

    private final BusinessMenuPaletteRepository palettes;
    private final CurrentUser currentUser;
    private final MenuColorsSwitchService colors;

    public MenuPaletteService(BusinessMenuPaletteRepository palettes, CurrentUser currentUser, MenuColorsSwitchService colors) {
        this.palettes = palettes;
        this.currentUser = currentUser;
        this.colors = colors;
    }

    public MenuPaletteResponse get(String businessId) {
        String own = currentUser.requireOwnBusiness(businessId);
        if (!colors.isOn()) return new MenuPaletteResponse(false, CLASSIC, null);
        return palettes.findById(own).map(MenuPaletteService::response).orElseGet(() -> new MenuPaletteResponse(true, CLASSIC, null));
    }

    public MenuPaletteResponse publish(String businessId, MenuPaletteRequest request) {
        String own = currentUser.requireOwnBusiness(businessId);
        if (!colors.isOn()) throw new ConflictException("Menu colors aren't available yet. Your menu keeps its current look.");
        if (!PALETTES.contains(request.palette())) throw new FieldValidationException(Map.of("palette", "Choose one of the listed palettes"));
        BusinessMenuPalette saved = palettes.findById(own).orElseGet(() -> new BusinessMenuPalette(own));
        if (!Objects.equals(saved.getRowVersion(), request.rowVersion())) throw new MenuPaletteVersionConflictException();
        saved.publish(request.palette(), Instant.now(), currentUser.userId());
        try {
            return response(palettes.saveAndFlush(saved));
        } catch (OptimisticLockingFailureException | DataIntegrityViolationException e) { // changed, or first saved, at the same moment
            throw new MenuPaletteVersionConflictException();
        }
    }

    /** Adds the published palette's name to a loaded guest menu or owner preview. Never fails the menu. */
    public void apply(PublicBusinessMenuResponse menu) {
        String businessId = menu.getBusiness().getId();
        try {
            if (!colors.isOn()) return;
            palettes.findById(businessId).map(BusinessMenuPalette::getPalette)
                    .filter(p -> PALETTES.contains(p) && !CLASSIC.equals(p))
                    .ifPresent(menu.getBusiness()::setMenuPalette);
        } catch (RuntimeException e) {
            log.warn("event=menu_palette.not_applied businessId={} errorClass={}", businessId, e.getClass().getSimpleName());
        }
    }

    private static MenuPaletteResponse response(BusinessMenuPalette p) {
        return new MenuPaletteResponse(true, PALETTES.contains(p.getPalette()) ? p.getPalette() : CLASSIC, p.getRowVersion());
    }
}

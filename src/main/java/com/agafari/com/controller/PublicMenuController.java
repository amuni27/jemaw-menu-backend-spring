package com.agafari.com.controller;


import com.agafari.com.dto.response.MenuItemPublicResponse;
import com.agafari.com.dto.response.PublicBusinessMenuResponse;
import com.agafari.com.service.AgafariAdDelivery;
import com.agafari.com.service.RestaurantAdDelivery;
import com.agafari.com.service.MenuPaletteService;
import com.agafari.com.service.MenuViewCounter;
import com.agafari.com.service.PublicMenuService;
import io.swagger.v3.oas.annotations.Operation;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/venue")
@RequiredArgsConstructor
public class PublicMenuController {

    private final PublicMenuService publicMenuService;
    private final MenuViewCounter menuViews; // AGF-S2-24
    private final AgafariAdDelivery ads; // AGF E4-M7
    private final RestaurantAdDelivery restaurantAds; // AGF E4-M8
    private final MenuPaletteService palettes; // AGF-S2-41

    @GetMapping("/{businessId}/menu")
    public ResponseEntity<PublicBusinessMenuResponse> getBusinessMenu(@PathVariable String businessId) {
        PublicBusinessMenuResponse menu = publicMenuService.getBusinessMenu(businessId);
        // AGF-S2-24: a successful load counts once, outside the read-only menu transaction; never affects the response
        menuViews.record(menu.getBusiness().getId(), menu.getBusiness().getTimeZone());
        ads.serve(menu); // AGF E4-M7: one Agafari ad for an eligible Model 2 restaurant; never affects the menu
        restaurantAds.serve(menu); // AGF E4-M8: one of its own ads for an eligible Model 3 restaurant; never a second ad
        palettes.apply(menu); // AGF-S2-41: the published palette's name; never affects the menu
        return ResponseEntity.ok(menu);
    }

    @GetMapping("/{businessId}/items/{itemId}")
    @Operation(summary = "Guest-visible item of a business (404 if hidden, unknown or another business's)")
    public ResponseEntity<MenuItemPublicResponse> getBusinessItem(@PathVariable String businessId,
                                                                  @PathVariable String itemId) {
        return ResponseEntity.ok(publicMenuService.getPublicItem(businessId, itemId));
    }

    /** Kept for already-loaded clients; use /venue/{businessId}/items/{itemId}. */
    @Deprecated
    @GetMapping("/items/{itemId}")
    @Operation(summary = "Deprecated: use /venue/{businessId}/items/{itemId}", deprecated = true)
    public ResponseEntity<MenuItemPublicResponse> get(@PathVariable String itemId) {
        return ResponseEntity.ok(publicMenuService.getPublicItem(itemId));
    }
}

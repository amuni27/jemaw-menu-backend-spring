package com.agafari.com.controller;

import com.agafari.com.dto.request.MenuPaletteRequest;
import com.agafari.com.dto.response.MenuPaletteResponse;
import com.agafari.com.service.MenuPaletteService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** AGF-S2-41: the signed-in owner's guest menu palette, for all their menus ({@code /api/business/**} needs ROLE_VENUE). */
@RestController
@RequestMapping("/api/business/{businessId}/menu-palette")
@RequiredArgsConstructor
public class MenuPaletteController {

    private final MenuPaletteService palettes;

    @GetMapping
    public ResponseEntity<MenuPaletteResponse> get(@PathVariable String businessId) {
        return ResponseEntity.ok(palettes.get(businessId));
    }

    @PutMapping
    public ResponseEntity<MenuPaletteResponse> publish(@PathVariable String businessId, @Valid @RequestBody MenuPaletteRequest request) {
        return ResponseEntity.ok(palettes.publish(businessId, request));
    }
}

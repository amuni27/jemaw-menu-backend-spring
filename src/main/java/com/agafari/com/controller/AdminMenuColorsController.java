package com.agafari.com.controller;

import com.agafari.com.dto.request.MenuColorsSwitchRequest;
import com.agafari.com.dto.response.MenuColorsSwitchResponse;
import com.agafari.com.security.CurrentUser;
import com.agafari.com.service.MenuColorsSwitchService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** AGF-S2-62: menu colors on or off for all restaurants, Super Admin only ({@code SecurityConfig}: {@code /api/admin/**}). */
@RestController
@RequestMapping("/api/admin/menu-colors")
@RequiredArgsConstructor
public class AdminMenuColorsController {

    private final CurrentUser currentUser;
    private final MenuColorsSwitchService service;

    @GetMapping
    public ResponseEntity<MenuColorsSwitchResponse> current() {
        return ResponseEntity.ok(service.current());
    }

    @PutMapping
    public ResponseEntity<MenuColorsSwitchResponse> change(@RequestBody MenuColorsSwitchRequest request) {
        return ResponseEntity.ok(service.change(request, currentUser.userId(), currentUser.email()));
    }
}

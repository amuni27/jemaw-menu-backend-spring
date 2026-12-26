package com.agafari.com.controller;

import com.agafari.com.dto.request.AdminCodeRequest;
import com.agafari.com.dto.response.AdminBackupCodes;
import com.agafari.com.dto.response.AdminTwoStepState;
import com.agafari.com.security.AdminTwoStepService;
import com.agafari.com.security.AppUserDetails;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** AGF-S2-69: a signed-in Super Admin's own second step (ROLE_ADMIN, as every /api/admin/** path). */
@RestController
@RequestMapping("/api/admin/two-step")
@RequiredArgsConstructor
public class AdminTwoStepController {

    private final AdminTwoStepService twoStep;

    @GetMapping
    public AdminTwoStepState state(@AuthenticationPrincipal AppUserDetails admin) {
        return twoStep.state(admin.getId());
    }

    @PostMapping("/backup-codes")
    public AdminBackupCodes renewBackupCodes(@AuthenticationPrincipal AppUserDetails admin, @RequestBody AdminCodeRequest req) {
        return twoStep.renewBackupCodes(admin.getId(), req.code());
    }
}

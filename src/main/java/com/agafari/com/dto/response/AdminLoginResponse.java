package com.agafari.com.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * AGF E4-M1: a short-lived Super Admin token and the admin it belongs to. AGF-S2-69: where a second step is required, only
 * {@code twoStep} is present and there is no token yet.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AdminLoginResponse(String token, AdminSummary admin, AdminTwoStepChallenge twoStep) {
}

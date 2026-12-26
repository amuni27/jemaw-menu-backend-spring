package com.agafari.com.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/** AGF-S2-69: the finished sign-in. {@code backupCodes} only right after the setup, the one time they are shown. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AdminTwoStepResponse(String token, AdminSummary admin, List<String> backupCodes, int backupCodesLeft) {

    @Override
    public String toString() {
        return "AdminTwoStepResponse[]";
    }
}

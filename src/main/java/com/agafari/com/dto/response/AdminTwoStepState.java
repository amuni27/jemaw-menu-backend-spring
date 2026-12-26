package com.agafari.com.dto.response;

/** AGF-S2-69: whether this server requires the second step, and how many unused backup codes the admin has. */
public record AdminTwoStepState(boolean required, int backupCodesLeft) {
}

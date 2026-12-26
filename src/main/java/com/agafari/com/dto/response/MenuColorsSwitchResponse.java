package com.agafari.com.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;

/**
 * AGF-S2-62: the Super Admin's menu colors switch. Owners and guests have colors only while {@code released} (server
 * setting) and {@code enabled} (switch) are both true. {@code restaurantsWithColors} counts saved choices other than Classic.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record MenuColorsSwitchResponse(boolean released, boolean enabled, Long rowVersion, Instant changedAt, String changedBy,
                                       long restaurantsWithColors) {
}

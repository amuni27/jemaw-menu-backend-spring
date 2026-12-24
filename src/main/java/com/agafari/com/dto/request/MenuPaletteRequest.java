package com.agafari.com.dto.request;

import jakarta.validation.constraints.NotBlank;

/** AGF-S2-41: the palette name to publish and the version last seen (null when the restaurant never published one). */
public record MenuPaletteRequest(@NotBlank(message = "Choose a palette") String palette, Long rowVersion) {
}

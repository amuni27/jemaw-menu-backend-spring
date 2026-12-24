package com.agafari.com.dto.response;

/**
 * AGF-S2-41: the restaurant's published palette. {@code rowVersion} is null when none was ever published. While the feature
 * is off, {@code enabled} is false and the palette is Agafari Classic, which is what guests see.
 */
public record MenuPaletteResponse(boolean enabled, String palette, Long rowVersion) {
}

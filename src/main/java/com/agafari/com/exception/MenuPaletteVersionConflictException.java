package com.agafari.com.exception;

/** AGF-S2-41: the palette changed since the owner loaded it. */
public class MenuPaletteVersionConflictException extends RuntimeException {

    public static final String CODE = "MENU_PALETTE_VERSION_CONFLICT";

    public MenuPaletteVersionConflictException() {
        super("The menu colors were changed in another tab or device. Reload and try again.");
    }
}

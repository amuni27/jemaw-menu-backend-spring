package com.agafari.com.exception;

/** AGF-S2-62: another admin changed the menu colors switch since this one loaded it. */
public class MenuColorsVersionConflictException extends RuntimeException {

    public static final String CODE = "MENU_COLORS_VERSION_CONFLICT";

    public MenuColorsVersionConflictException() {
        super("Another admin changed this setting. Reload and try again.");
    }
}

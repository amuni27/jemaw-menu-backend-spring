package com.agafari.com.dto.request;

/** AGF-S2-62: the wanted state, and the version the admin saw (null when it was never changed). */
public record MenuColorsSwitchRequest(Boolean enabled, Long rowVersion) {
}

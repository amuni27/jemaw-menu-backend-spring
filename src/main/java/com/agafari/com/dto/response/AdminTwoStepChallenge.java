package com.agafari.com.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;

/** AGF-S2-69: the password was right and a code is needed. {@code key} and {@code uri} only while setting up. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AdminTwoStepChallenge(Status status, String ticket, String key, String uri) {

    public enum Status { SETUP_REQUIRED, CODE_REQUIRED }

    @Override
    public String toString() { // never the ticket or the key, wherever this is printed
        return "AdminTwoStepChallenge[" + status + "]";
    }
}

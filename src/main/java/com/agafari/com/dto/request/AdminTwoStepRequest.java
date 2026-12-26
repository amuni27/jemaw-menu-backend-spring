package com.agafari.com.dto.request;

/** AGF-S2-69: the second step: the ticket from the password step and a code from the app, or a backup code. */
public record AdminTwoStepRequest(String ticket, String code) {

    @Override
    public String toString() {
        return "AdminTwoStepRequest[]";
    }
}

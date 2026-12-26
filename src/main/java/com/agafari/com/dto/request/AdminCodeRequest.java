package com.agafari.com.dto.request;

/** AGF-S2-69: a code from the authenticator app. */
public record AdminCodeRequest(String code) {

    @Override
    public String toString() {
        return "AdminCodeRequest[]";
    }
}

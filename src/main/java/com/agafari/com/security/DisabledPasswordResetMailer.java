package com.agafari.com.security;

import lombok.extern.slf4j.Slf4j;

/** Default delivery while no email provider is configured (AGF-S2-32): nothing is sent, and only a masked event is logged. */
@Slf4j
public class DisabledPasswordResetMailer implements PasswordResetMailer {

    @Override
    public void sendResetLink(String email, String resetUrl) {
        log.warn("event=password_reset.delivery_disabled email={} reason=\"no email provider configured\"",
                LogMasking.maskEmail(email));
    }
}

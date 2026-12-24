package com.agafari.com.email;

/** AGF-S2-32: one rendered message. The body holds a link, so the text form never shows it. */
public record EmailMessage(String subject, String text, String html) {

    @Override
    public String toString() {
        return "EmailMessage[hidden]";
    }
}

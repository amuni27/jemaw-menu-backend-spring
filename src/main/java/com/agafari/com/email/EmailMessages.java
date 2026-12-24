package com.agafari.com.email;

import org.springframework.web.util.HtmlUtils;

import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * AGF-S2-32: message texts, English first, then Amharic. No names, images or tracking. <b>The Amharic is a proposal: the
 * final wording needs separate PO review before any real email is sent (PO T5).</b>
 */
public final class EmailMessages {

    private record Part(String lang, String opening, String action, String button, String limit, String notYou) {
    }

    private EmailMessages() {
    }

    public static EmailMessage passwordReset(String link, Duration validFor) {
        return render("Reset your Agafari password | የአጋፋሪ የይለፍ ቃልዎን ይቀይሩ", link,
                new Part("en", "We received a request to reset the password for your Agafari account.",
                        "To choose a new password, open this link:", "Choose a new password",
                        "The link works once and expires in " + english(validFor) + ".",
                        "If you didn't ask for this, ignore this email. Your password won't change."),
                new Part("am", "የአጋፋሪ መለያዎን የይለፍ ቃል ለመቀየር ጥያቄ ደርሶናል።",
                        "አዲስ የይለፍ ቃል ለመምረጥ ይህን ሊንክ ይክፈቱ፦", "አዲስ የይለፍ ቃል ይምረጡ",
                        "ሊንኩ የሚሠራው አንድ ጊዜ ብቻ ሲሆን፣ ከ" + amharic(validFor) + " በኋላ አይሠራም።",
                        "ይህን ካልጠየቁ ኢሜይሉን ችላ ይበሉት። የይለፍ ቃልዎ አይቀየርም።"));
    }

    public static EmailMessage emailVerification(String link, Duration validFor) {
        return render("Confirm your email for Agafari | ለአጋፋሪ ኢሜይልዎን ያረጋግጡ", link,
                new Part("en", "This email address was entered for an Agafari account.",
                        "To confirm that it's yours, open this link:", "Confirm email",
                        "The link expires in " + english(validFor) + ".",
                        "If this wasn't you, ignore this email."),
                new Part("am", "ይህ የኢሜይል አድራሻ ለአጋፋሪ መለያ ገብቷል።",
                        "አድራሻው የእርስዎ መሆኑን ለማረጋገጥ ይህን ሊንክ ይክፈቱ፦", "ኢሜይል ያረጋግጡ",
                        "ሊንኩ ከ" + amharic(validFor) + " በኋላ አይሠራም።",
                        "ይህን ያደረጉት እርስዎ ካልሆኑ ኢሜይሉን ችላ ይበሉት።"));
    }

    private static EmailMessage render(String subject, String link, Part... parts) {
        StringBuilder text = new StringBuilder();
        StringBuilder html = new StringBuilder("<!DOCTYPE html><html><body style=\"font-family:Arial,sans-serif;font-size:16px;color:#222\">");
        for (Part p : parts) {
            if (!text.isEmpty()) {
                text.append("\n----------\n\n");
                html.append("<hr>");
            }
            text.append(p.opening()).append("\n\n").append(p.action()).append("\n").append(link).append("\n\n")
                    .append(p.limit()).append("\n").append(p.notYou()).append("\n");
            html.append("<div lang=\"").append(p.lang()).append("\"><p>").append(escape(p.opening())).append("</p><p>").append(escape(p.action()))
                    .append("</p><p><a href=\"").append(escape(link)).append("\">").append(escape(p.button())).append("</a></p><p>")
                    .append(escape(p.limit())).append("</p><p>").append(escape(p.notYou())).append("</p></div>");
        }
        return new EmailMessage(subject, text.toString(), html.append("</body></html>").toString());
    }

    private static String escape(String s) {
        return HtmlUtils.htmlEscape(s, StandardCharsets.UTF_8.name());
    }

    private static boolean wholeHours(Duration d) {
        return d.toHours() >= 1 && d.equals(Duration.ofHours(d.toHours()));
    }

    private static String english(Duration d) {
        long n = wholeHours(d) ? d.toHours() : d.toMinutes();
        return n + (wholeHours(d) ? " hour" : " minute") + (n == 1 ? "" : "s");
    }

    private static String amharic(Duration d) {
        return wholeHours(d) ? d.toHours() + " ሰዓት" : d.toMinutes() + " ደቂቃ";
    }
}

package com.agafari.com.email;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** AGF-S2-32: English first, then the proposed Amharic (PO review pending); the link intact; nothing else to click or load. */
class EmailMessagesTest {

    private static final String LINK = "https://site.test/auth/reset-password#token=abc_D-1.x_Y";

    @Test
    void passwordReset() {
        EmailMessage m = EmailMessages.passwordReset(LINK, Duration.ofMinutes(30));
        assertThat(m.subject()).isEqualTo("Reset your Agafari password | የአጋፋሪ የይለፍ ቃልዎን ይቀይሩ");
        for (String body : new String[]{m.text(), m.html()}) {
            assertThat(body).containsSubsequence(
                    "We received a request to reset the password for your Agafari account.",
                    "The link works once and expires in 30 minutes.",
                    "ask for this, ignore this email.",
                    "የአጋፋሪ መለያዎን የይለፍ ቃል ለመቀየር ጥያቄ ደርሶናል።",
                    "ሊንኩ የሚሠራው አንድ ጊዜ ብቻ ሲሆን፣ ከ30 ደቂቃ በኋላ አይሠራም።",
                    "ይህን ካልጠየቁ ኢሜይሉን ችላ ይበሉት። የይለፍ ቃልዎ አይቀየርም።");
        }
        onlyOurLink(m);
    }

    @Test
    void emailVerification() {
        EmailMessage m = EmailMessages.emailVerification(LINK, Duration.ofHours(24));
        assertThat(m.subject()).isEqualTo("Confirm your email for Agafari | ለአጋፋሪ ኢሜይልዎን ያረጋግጡ");
        for (String body : new String[]{m.text(), m.html()}) {
            assertThat(body).containsSubsequence("This email address was entered for an Agafari account.", "The link expires in 24 hours.",
                    "ignore this email.", "ይህ የኢሜይል አድራሻ ለአጋፋሪ መለያ ገብቷል።", "ሊንኩ ከ24 ሰዓት በኋላ አይሠራም።", "ኢሜይሉን ችላ ይበሉት።");
        }
        onlyOurLink(m);
    }

    @Test
    void theLimitFollowsTheConfiguredLifetime() {
        assertThat(EmailMessages.passwordReset(LINK, Duration.ofMinutes(45)).text()).contains("expires in 45 minutes", "ከ45 ደቂቃ በኋላ");
    }

    @Test
    void theLinkIsEscapedInHtml() {
        assertThat(EmailMessages.passwordReset("https://site.test/?a=1&b=\"<x>", Duration.ofMinutes(30)).html())
                .contains("https://site.test/?a=1&amp;b=&quot;&lt;x&gt;").doesNotContain("\"<x>");
    }

    private static void onlyOurLink(EmailMessage m) {
        assertThat(Pattern.compile("https?://[^\\s\"<]+").matcher(m.text()).results().map(r -> r.group()).toList()).containsExactly(LINK, LINK);
        assertThat(Pattern.compile("href=\"([^\"]+)\"").matcher(m.html()).results().map(r -> r.group(1)).toList()).containsExactly(LINK, LINK);
        assertThat(m.html()).contains("lang=\"am\"").doesNotContainIgnoringCase("<img").doesNotContainIgnoringCase("<script").doesNotContainIgnoringCase("src=");
    }
}

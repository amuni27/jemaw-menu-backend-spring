package com.agafari.com.email;

import java.time.Duration;
import java.util.List;

/** AGF-S2-32: bounded retries. {@code waits} holds the pause before each further attempt; {@code total} caps everything. */
public record SendPolicy(Duration attemptTimeout, List<Duration> waits, Duration total) {

    /** Background delivery: up to 3 attempts within 45 seconds. */
    public static final SendPolicy BACKGROUND = new SendPolicy(Duration.ofSeconds(10), List.of(Duration.ofSeconds(1), Duration.ofSeconds(4)), Duration.ofSeconds(45));
    /** An owner may be waiting for the answer ("send again"): up to 2 attempts within 15 seconds. */
    public static final SendPolicy INTERACTIVE = new SendPolicy(Duration.ofSeconds(10), List.of(Duration.ofSeconds(1)), Duration.ofSeconds(15));

    public SendPolicy {
        waits = List.copyOf(waits);
    }
}

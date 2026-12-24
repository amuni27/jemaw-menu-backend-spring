package com.agafari.com.email;

import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * AGF-S2-32: background email delivery with a bounded queue. When it's full the message is dropped and logged, never
 * raised: an error would reach only visitors whose email is registered, and so reveal who has an account.
 */
@Slf4j
public class EmailDeliveryExecutor extends ThreadPoolExecutor {

    private final String name;
    private final Duration drainTime;

    public EmailDeliveryExecutor(String name) {
        this(name, 2, 200, Duration.ofSeconds(20));
    }

    EmailDeliveryExecutor(String name, int workers, int capacity, Duration drainTime) {
        super(workers, workers, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(capacity), task -> {
            Thread t = new Thread(task, name);
            t.setDaemon(true);
            return t;
        }, (task, executor) -> log.error("event={} queue={}", executor.isShutdown() ? "email.dropped_at_shutdown" : "email.queue_full", name));
        this.name = name;
        this.drainTime = drainTime;
    }

    /** At shutdown: accepts nothing more and gives waiting messages a limited time. */
    public void drain() {
        shutdown();
        try {
            if (awaitTermination(drainTime.toMillis(), TimeUnit.MILLISECONDS)) return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        log.warn("event=email.shutdown_lost queue={} waiting={}", name, shutdownNow().size());
    }
}

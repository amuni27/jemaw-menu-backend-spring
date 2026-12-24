package com.agafari.com.email;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/** AGF-S2-32: a bounded queue that never raises an error to the caller, and an orderly shutdown. */
@ExtendWith(OutputCaptureExtension.class)
class EmailDeliveryExecutorTest {

    @Test
    void aFullQueueDropsAndLogsWithoutAnError(CapturedOutput output) {
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger done = new AtomicInteger();
        EmailDeliveryExecutor executor = new EmailDeliveryExecutor("test-mail", 1, 2, Duration.ofSeconds(5));
        assertThatCode(() -> {
            for (int i = 0; i < 5; i++) executor.execute(() -> { await(release); done.incrementAndGet(); });
        }).doesNotThrowAnyException();
        release.countDown();
        executor.drain();
        assertThat(done).hasValue(3); // one running, two waiting; two dropped
        assertThat(output.getAll()).contains("event=email.queue_full queue=test-mail");
    }

    @Test
    void shutdownFinishesWaitingMessagesAndLaterOnesAreIgnored() {
        AtomicInteger done = new AtomicInteger();
        EmailDeliveryExecutor executor = new EmailDeliveryExecutor("test-mail", 1, 10, Duration.ofSeconds(5));
        for (int i = 0; i < 5; i++) executor.execute(() -> { pause(50); done.incrementAndGet(); });
        executor.drain();
        assertThat(done).hasValue(5);
        assertThatCode(() -> executor.execute(done::incrementAndGet)).doesNotThrowAnyException();
        assertThat(done).hasValue(5);
    }

    @Test
    void shutdownIsLimitedAndReportsWhatWasLost(CapturedOutput output) {
        EmailDeliveryExecutor executor = new EmailDeliveryExecutor("test-mail", 1, 10, Duration.ofMillis(200));
        for (int i = 0; i < 3; i++) executor.execute(() -> pause(10_000));
        long start = System.nanoTime();
        executor.drain();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
        assertThat(output.getAll()).contains("event=email.shutdown_lost queue=test-mail waiting=2");
    }

    @Test
    void theApprovedSizeIsUsed() {
        EmailDeliveryExecutor executor = new EmailDeliveryExecutor("test-mail");
        assertThat(executor.getMaximumPoolSize()).isEqualTo(2);
        assertThat(executor.getQueue().remainingCapacity()).isEqualTo(200);
        assertThat(executor.getThreadFactory().newThread(() -> { }).isDaemon()).isTrue();
        executor.drain();
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}

package com.agafari.com.config;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.s3.S3Client;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/** AGF-S2-65 AC1: a storage that accepts the connection but never answers holds a call for seconds, not minutes. */
class StorageTimeLimitTest {

    @Test
    void everyCallToASilentStorageEndsWithinSevenSeconds() throws Exception {
        // Connections wait in the server's queue: the client is connected and never gets an answer
        try (ServerSocket silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
             S3Client client = client("http://127.0.0.1:" + silent.getLocalPort())) {
            List<Runnable> calls = List.of(
                    () -> client.headObject(r -> r.bucket("b").key("k")),
                    () -> client.deleteObject(r -> r.bucket("b").key("k")),
                    () -> client.copyObject(r -> r.sourceBucket("b").sourceKey("k").destinationBucket("b").destinationKey("k2")));
            List<CompletableFuture<Ended>> all = calls.stream().map(c -> CompletableFuture.supplyAsync(() -> run(c), task -> {
                Thread thread = new Thread(task);
                thread.setDaemon(true);
                thread.start();
            })).toList();

            CompletableFuture.allOf(all.toArray(CompletableFuture[]::new)).get(10, TimeUnit.SECONDS);
            for (CompletableFuture<Ended> call : all) {
                assertThat(call.join().failure()).isInstanceOf(SdkClientException.class);
                assertThat(call.join().after()).isLessThan(Duration.ofSeconds(7));
            }
        }
    }

    private record Ended(Throwable failure, Duration after) {}

    private static Ended run(Runnable call) {
        long start = System.nanoTime();
        return new Ended(catchThrowable(call::run), Duration.ofNanos(System.nanoTime() - start));
    }

    private static S3Client client(String endpoint) {
        CloudflareR2Config config = new CloudflareR2Config();
        for (String setting : List.of("accessKey", "secretKey", "bucket", "publicBaseUrl")) ReflectionTestUtils.setField(config, setting, "test");
        ReflectionTestUtils.setField(config, "endpoint", endpoint);
        return config.s3Client();
    }
}

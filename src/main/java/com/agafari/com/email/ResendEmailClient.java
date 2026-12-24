package com.agafari.com.email;

import com.agafari.com.email.EmailDeliveryException.Category;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * AGF-S2-32: the only class that knows Resend. Sends one email through its web API with bounded retries; every retry has
 * the same {@code Idempotency-Key} and the same bytes, so the provider never sends it twice (it remembers a key for 24 hours).
 * <p>
 * Uses Java's own HTTP client because, unlike Spring's, it doesn't write request bodies to the debug log: the body holds the
 * link. Logs carry only the message type, a random delivery ID, attempts, status, a known error name and the provider's
 * message ID; never the address, link, key, message or the provider's text.
 */
@Slf4j
public class ResendEmailClient {

    /** Fixed in code: as a setting, a mistake could send the key and links elsewhere. */
    static final URI ENDPOINT = URI.create("https://api.resend.com/emails");

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final long MAX_RETRY_AFTER_SECONDS = 10;
    private static final int MAX_ANSWER_BYTES = 16 * 1024;
    private static final Set<String> QUOTA_ERRORS = Set.of("daily_quota_exceeded", "monthly_quota_exceeded");
    /** Error names that may be logged; anything else is provider text and logged as "other". */
    private static final Set<String> KNOWN_ERRORS = Set.of("application_error", "service_unavailable", "dns_lookup_failed", "rate_limit_exceeded",
            "daily_quota_exceeded", "monthly_quota_exceeded", "concurrent_idempotent_requests", "invalid_idempotent_request", "invalid_idempotency_key",
            "validation_error", "missing_required_field", "invalid_parameter", "missing_api_key", "restricted_api_key", "suspended_api_key",
            "invalid_permission", "not_found", "method_not_allowed");

    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(CONNECT_TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build();
    private final JsonMapper json = JsonMapper.shared();
    private final URI endpoint;
    private final String apiKey;
    private final String sender;
    private final String replyTo;

    ResendEmailClient(URI endpoint, String apiKey, String sender, String replyTo) {
        boolean loopback = "127.0.0.1".equals(endpoint.getHost());
        if (!"https".equals(endpoint.getScheme()) && !loopback) throw new IllegalArgumentException("The email provider address must use https");
        this.endpoint = endpoint;
        this.apiKey = apiKey;
        this.sender = sender;
        this.replyTo = replyTo;
    }

    /** What one attempt led to: a message ID, or a failure that may be worth another attempt. */
    private record Attempt(String messageId, Category failure, boolean retry, int status, String error, Duration retryAfter) {

        static Attempt failed(Category category, boolean retry) {
            return new Attempt(null, category, retry, 0, "none", null);
        }
    }

    /**
     * Sends the message, waiting for the provider to accept it. Accepted doesn't mean delivered.
     *
     * @return the provider's message ID, or "unknown" when its answer didn't contain a usable one
     * @throws EmailDeliveryException when it wasn't accepted within the policy
     */
    public String send(String type, String to, EmailMessage message, SendPolicy policy) {
        String deliveryId = UUID.randomUUID().toString();
        byte[] body = body(to, message);
        long start = System.nanoTime();
        long deadline = start + policy.total().toNanos();

        for (int attempt = 1; ; attempt++) {
            Attempt result = attempt(type + "/" + deliveryId, body, min(policy.attemptTimeout(), remaining(deadline)));
            if (result.failure() == null) {
                log.info("event=email.accepted type={} deliveryId={} attempts={} status={} durationMs={} messageId={}",
                        type, deliveryId, attempt, result.status(), millisSince(start), result.messageId());
                return result.messageId();
            }
            log.warn("event=email.attempt_failed type={} deliveryId={} attempt={} category={} status={} error={}",
                    type, deliveryId, attempt, result.failure(), result.status(), result.error());

            Duration wait = result.retry() && attempt <= policy.waits().size() ? policy.waits().get(attempt - 1) : null;
            if (wait != null && result.retryAfter() != null) {
                wait = result.retryAfter().toSeconds() > MAX_RETRY_AFTER_SECONDS ? null : max(wait, result.retryAfter());
            }
            if (wait == null || wait.compareTo(remaining(deadline)) >= 0 || !pause(wait)) {
                Category category = Thread.currentThread().isInterrupted() ? Category.INTERRUPTED : result.failure();
                if (result.retry()) log.warn("event=email.failed type={} deliveryId={} attempts={} category={} durationMs={}", type, deliveryId, attempt, category, millisSince(start));
                else log.error("event=email.failed type={} deliveryId={} attempts={} category={} durationMs={}", type, deliveryId, attempt, category, millisSince(start));
                throw new EmailDeliveryException(category, deliveryId);
            }
        }
    }

    private byte[] body(String to, EmailMessage message) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("from", sender);
        fields.put("to", List.of(to));
        if (replyTo != null) fields.put("reply_to", replyTo);
        fields.put("subject", message.subject());
        fields.put("text", message.text());
        fields.put("html", message.html());
        return json.writeValueAsBytes(fields);
    }

    private Attempt attempt(String idempotencyKey, byte[] body, Duration timeout) {
        if (timeout.isNegative() || timeout.isZero()) return Attempt.failed(Category.TIMEOUT, true);
        HttpRequest request = HttpRequest.newBuilder(endpoint).timeout(timeout)
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .header("User-Agent", "agafari-backend/1.0") // required by the provider
                .header("Idempotency-Key", idempotencyKey)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
        CompletableFuture<HttpResponse<byte[]>> pending = http.sendAsync(request, info -> new LimitedBody(MAX_ANSWER_BYTES));
        try {
            return read(pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS)); // also limits a slow answer body
        } catch (TimeoutException e) {
            pending.cancel(true);
            return Attempt.failed(Category.TIMEOUT, true);
        } catch (InterruptedException e) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            return Attempt.failed(Category.INTERRUPTED, false);
        } catch (ExecutionException e) { // the cause may name the request, so only its kind is used
            boolean timedOut = e.getCause() instanceof java.net.http.HttpTimeoutException;
            return Attempt.failed(timedOut ? Category.TIMEOUT : Category.CONNECTION, true);
        }
    }

    private Attempt read(HttpResponse<byte[]> answer) {
        int status = answer.statusCode();
        if (status >= 200 && status < 300) {
            String id = field(answer.body(), "id");
            return new Attempt(id != null && id.matches("[A-Za-z0-9-]{1,64}") ? id : "unknown", null, false, status, "none", null);
        }
        String name = field(answer.body(), "name");
        String error = name == null || name.isEmpty() ? "none" : KNOWN_ERRORS.contains(name) ? name : "other";
        if (status == 429) {
            if (QUOTA_ERRORS.contains(error)) return new Attempt(null, Category.QUOTA_EXCEEDED, false, status, error, null);
            return new Attempt(null, Category.RATE_LIMITED, true, status, error, retryAfter(answer));
        }
        if (status == 409) {
            if (error.equals("concurrent_idempotent_requests")) return new Attempt(null, Category.IN_PROGRESS, true, status, error, null);
            return new Attempt(null, error.equals("invalid_idempotent_request") ? Category.IDEMPOTENCY_MISMATCH : Category.REJECTED, false, status, error, null);
        }
        if (status >= 500) return new Attempt(null, Category.PROVIDER_UNAVAILABLE, true, status, error, null);
        if (status == 401 || status == 403) return new Attempt(null, Category.NOT_AUTHORIZED, false, status, error, null);
        return new Attempt(null, status >= 400 ? Category.REJECTED : Category.UNEXPECTED_RESPONSE, false, status, error, null);
    }

    /** One text field of a JSON answer; null when the answer is missing, cut off or not JSON. */
    private String field(byte[] body, String name) {
        try {
            JsonNode value = json.readTree(body).get(name);
            return value != null && value.isString() ? value.asString() : null;
        } catch (JacksonException | IllegalArgumentException unreadable) {
            return null;
        }
    }

    private static Duration retryAfter(HttpResponse<?> answer) {
        return answer.headers().firstValue("retry-after").filter(v -> v.matches("\\d{1,9}")).map(v -> Duration.ofSeconds(Long.parseLong(v))).orElse(null);
    }

    /** False when interrupted (shutdown). */
    private static boolean pause(Duration wait) {
        try {
            Thread.sleep(wait);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static Duration remaining(long deadline) {
        return Duration.ofNanos(deadline - System.nanoTime());
    }

    private static Duration min(Duration a, Duration b) {
        return a.compareTo(b) <= 0 ? a : b;
    }

    private static Duration max(Duration a, Duration b) {
        return a.compareTo(b) >= 0 ? a : b;
    }

    private static long millisSince(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    @Override
    public String toString() {
        return "ResendEmailClient[hidden]";
    }

    /** Keeps at most {@code limit} bytes of the answer and stops reading beyond that. */
    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {

        private final int limit;
        private final ByteArrayOutputStream kept = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> done = new CompletableFuture<>();
        private Flow.Subscription subscription;

        LimitedBody(int limit) {
            this.limit = limit;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return done;
        }

        @Override
        public void onSubscribe(Flow.Subscription s) {
            subscription = s;
            s.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                byte[] part = new byte[Math.min(buffer.remaining(), limit - kept.size())];
                buffer.get(part);
                kept.writeBytes(part);
            }
            if (kept.size() >= limit && !done.isDone()) {
                subscription.cancel();
                done.complete(kept.toByteArray());
            }
        }

        @Override
        public void onError(Throwable failure) {
            done.completeExceptionally(failure);
        }

        @Override
        public void onComplete() {
            done.complete(kept.toByteArray());
        }
    }
}

package com.agafari.com.email;

import com.agafari.com.email.EmailDeliveryException.Category;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/** AGF-S2-32: the provider adapter against a local fake server: request, answers, retries, duplicates, time limits. */
class ResendEmailClientTest {

    private static final String TO = "owner@restaurant.test";
    private static final EmailMessage MESSAGE = new EmailMessage("Subject | ርዕስ", "text #token=SECRET", "<p>html</p>");
    private static final SendPolicy FAST = new SendPolicy(Duration.ofSeconds(2), List.of(Duration.ofMillis(10), Duration.ofMillis(20)), Duration.ofSeconds(8));

    private final FakeResend resend = new FakeResend();

    @AfterEach
    void stop() {
        resend.close();
    }

    private EmailDeliveryException failure(SendPolicy policy) {
        EmailDeliveryException e = catchThrowableOfType(EmailDeliveryException.class, () -> resend.client().send("password-reset", TO, MESSAGE, policy));
        assertThat(e).as("delivery must fail").isNotNull();
        return e;
    }

    @Test
    void sendsOneRequestWithTheDocumentedFieldsAndHeaders() {
        String id = resend.client().send("password-reset", TO, MESSAGE, FAST);

        assertThat(id).isEqualTo("49a3999c-0ce1-4ea6-ab68-afcd6dc2e794");
        assertThat(resend.received).hasSize(1);
        FakeResend.Received r = resend.received.get(0);
        assertThat(r.method()).isEqualTo("POST");
        assertThat(r.path()).isEqualTo("/emails");
        assertThat(r.headers()).containsEntry("authorization", "Bearer " + FakeResend.KEY).containsEntry("content-type", "application/json");
        assertThat(r.headers().get("user-agent")).startsWith("agafari-backend");
        assertThat(r.headers().get("idempotency-key")).matches("password-reset/[0-9a-f-]{36}").doesNotContain("owner");
        JsonNode body = JsonMapper.shared().readTree(r.body());
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("from", "to", "subject", "text", "html");
        assertThat(body.get("from").asString()).isEqualTo(FakeResend.FROM);
        assertThat(body.get("to").size()).isEqualTo(1);
        assertThat(body.get("to").get(0).asString()).isEqualTo(TO);
        assertThat(body.get("subject").asString()).isEqualTo(MESSAGE.subject());
        assertThat(body.get("text").asString()).isEqualTo(MESSAGE.text());
        assertThat(body.get("html").asString()).isEqualTo(MESSAGE.html());
    }

    @Test
    void replyToIsSentOnlyWhenConfigured() {
        new ResendEmailClient(resend.uri(), FakeResend.KEY, FakeResend.FROM, "help@sender.test").send("password-reset", TO, MESSAGE, FAST);
        assertThat(JsonMapper.shared().readTree(resend.received.get(0).body()).get("reply_to").asString()).isEqualTo("help@sender.test");
    }

    @ParameterizedTest
    @CsvSource({"500,application_error", "503,service_unavailable", "502,''", "429,rate_limit_exceeded", "429,''", "409,concurrent_idempotent_requests"})
    void temporaryAnswersAreRetriedWithTheSameKeyAndTheSameBytes(int status, String name) {
        resend.error(status, name).error(status, name);

        resend.client().send("password-reset", TO, MESSAGE, FAST);

        assertThat(resend.received).hasSize(3);
        assertThat(resend.received.stream().map(r -> r.headers().get("idempotency-key")).collect(Collectors.toSet())).hasSize(1);
        assertThat(resend.received.stream().map(FakeResend.Received::body).collect(Collectors.toSet())).hasSize(1);
    }

    @ParameterizedTest
    @CsvSource({
            "400,validation_error,REJECTED", "422,missing_required_field,REJECTED", "404,not_found,REJECTED", "405,method_not_allowed,REJECTED",
            "401,missing_api_key,NOT_AUTHORIZED", "403,restricted_api_key,NOT_AUTHORIZED", "403,,NOT_AUTHORIZED",
            "409,invalid_idempotent_request,IDEMPOTENCY_MISMATCH", "409,something_new,REJECTED",
            "429,daily_quota_exceeded,QUOTA_EXCEEDED", "429,monthly_quota_exceeded,QUOTA_EXCEEDED"})
    void permanentAnswersAreNotRetried(int status, String name, Category expected) {
        resend.error(status, name == null ? "" : name);
        assertThat(failure(FAST).category()).isEqualTo(expected);
        assertThat(resend.received).hasSize(1);
    }

    @ParameterizedTest
    @CsvSource({"500,PROVIDER_UNAVAILABLE", "429,RATE_LIMITED"})
    void retriesAreBounded(int status, Category expected) {
        for (int i = 0; i < 10; i++) resend.error(status, "");
        assertThat(failure(FAST).category()).isEqualTo(expected);
        assertThat(resend.received).hasSize(3);
    }

    @Test
    void aShortRetryAfterIsFollowedAndALongOneStops() {
        resend.reply(429, "", "retry-after", "1");
        long start = System.nanoTime();
        resend.client().send("password-reset", TO, MESSAGE, FAST);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofSeconds(1));
        resend.reset();

        resend.reply(429, "", "retry-after", "11");
        assertThat(failure(new SendPolicy(Duration.ofSeconds(2), List.of(Duration.ofMillis(10)), Duration.ofSeconds(60))).category()).isEqualTo(Category.RATE_LIMITED);
        assertThat(resend.received).hasSize(1);
    }

    @Test
    void aSlowAnswerTimesOutAndIsRetriedWithoutADuplicateKey() {
        resend.slow(3000);
        resend.client().send("password-reset", TO, MESSAGE, new SendPolicy(Duration.ofMillis(300), List.of(Duration.ofMillis(10)), Duration.ofSeconds(8)));
        assertThat(resend.received).hasSize(2);
        assertThat(resend.received.get(1).headers().get("idempotency-key")).isEqualTo(resend.received.get(0).headers().get("idempotency-key"));
    }

    @Test
    void theTotalTimeIsLimited() {
        for (int i = 0; i < 5; i++) resend.slow(5000);
        long start = System.nanoTime();
        assertThat(failure(new SendPolicy(Duration.ofSeconds(5), List.of(Duration.ofMillis(10), Duration.ofMillis(10)), Duration.ofMillis(700))).category()).isEqualTo(Category.TIMEOUT);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
    }

    @Test
    void anUnreachableProviderIsAConnectionFailure() {
        ResendEmailClient client = new ResendEmailClient(URI.create("http://127.0.0.1:1/emails"), FakeResend.KEY, FakeResend.FROM, null);
        assertThatThrownBy(() -> client.send("password-reset", TO, MESSAGE, FAST))
                .isInstanceOfSatisfying(EmailDeliveryException.class, e -> assertThat(e.category()).isEqualTo(Category.CONNECTION))
                .hasNoCause();
    }

    @Test
    void redirectsAreNotFollowed() {
        try (FakeResend elsewhere = new FakeResend()) {
            resend.reply(307, "", "location", elsewhere.uri().toString());
            assertThat(failure(FAST).category()).isEqualTo(Category.UNEXPECTED_RESPONSE);
            assertThat(elsewhere.received).as("the key and link never go to another address").isEmpty();
            assertThat(resend.received).hasSize(1);
        }
    }

    @Test
    void brokenOrHugeAnswersAreHandled() {
        resend.reply(200, "not json");
        assertThat(resend.client().send("password-reset", TO, MESSAGE, FAST)).isEqualTo("unknown");
        resend.reply(200, "{\"id\":\"" + "x".repeat(5_000_000) + "\"}");
        assertThat(resend.client().send("password-reset", TO, MESSAGE, FAST)).isEqualTo("unknown");
        resend.reply(200, "{\"id\":\"a\\nevent=forged\"}");
        assertThat(resend.client().send("password-reset", TO, MESSAGE, FAST)).isEqualTo("unknown");
        resend.reply(422, "<html>" + "y".repeat(5_000_000));
        assertThat(failure(FAST).category()).isEqualTo(Category.REJECTED);
    }

    @Test
    void aFailureCarriesOnlyItsCategoryAndRandomId() {
        resend.error(422, "validation_error");
        EmailDeliveryException e = failure(FAST);
        assertThat(e).hasMessage("Email delivery failed: REJECTED").hasNoCause();
        assertThat(resend.received.get(0).headers().get("idempotency-key")).endsWith(e.deliveryId());
        assertThat(MESSAGE.toString()).doesNotContain("SECRET");
        assertThat(resend.client().toString()).doesNotContain(FakeResend.KEY);
    }

    @Test
    void theRealAddressIsFixedAndEncrypted() {
        assertThat(ResendEmailClient.ENDPOINT).isEqualTo(URI.create("https://api.resend.com/emails"));
        assertThatThrownBy(() -> new ResendEmailClient(URI.create("http://api.resend.com/emails"), FakeResend.KEY, FakeResend.FROM, null))
                .as("unencrypted only on this computer").isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theApprovedLimitsAreUsed() {
        assertThat(SendPolicy.BACKGROUND).isEqualTo(new SendPolicy(Duration.ofSeconds(10), List.of(Duration.ofSeconds(1), Duration.ofSeconds(4)), Duration.ofSeconds(45)));
        assertThat(SendPolicy.INTERACTIVE).isEqualTo(new SendPolicy(Duration.ofSeconds(10), List.of(Duration.ofSeconds(1)), Duration.ofSeconds(15)));
    }
}

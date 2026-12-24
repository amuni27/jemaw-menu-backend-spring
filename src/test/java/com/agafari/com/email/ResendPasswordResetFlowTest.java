package com.agafari.com.email;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.agafari.com.jpa.repository.UserRepository;
import com.agafari.com.security.AuthRateLimiter;
import com.agafari.com.security.EmailVerificationMailer;
import com.agafari.com.security.EmailVerificationService;
import com.agafari.com.security.PasswordResetMailer;
import com.agafari.com.service.PlanRequestService;
import com.agafari.com.support.TestDataFactory;
import com.agafari.com.support.TestDataFactory.Tenant;
import com.agafari.com.support.TestcontainersConfiguration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGF-S2-32: the whole reset flow through the Resend mailer and a local fake provider. Only reset email is configured, as
 * planned for the first release: verification must stay off, with everything that depends on it.
 */
@SpringBootTest(properties = {"app.email.provider=resend", "app.email.api-key=" + FakeResend.KEY, "app.email.from=" + FakeResend.FROM,
        "app.email-verification.secret=", "app.email-verification.link-base-url="})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import({TestcontainersConfiguration.class, TestDataFactory.class})
@ExtendWith(OutputCaptureExtension.class)
class ResendPasswordResetFlowTest {

    private static final FakeResend resend = new FakeResend();

    /** Replaces the real client, so this context has no way to reach the provider. */
    @TestBean private ResendEmailClient resendEmailClient;

    static ResendEmailClient resendEmailClient() {
        return resend.client();
    }

    @AfterAll
    static void stop() {
        resend.close();
    }

    private static final String NEW_PASSWORD = "N3w-Secure-Pass!";

    @Autowired private MockMvc mockMvc;
    @Autowired private TestDataFactory data;
    @Autowired private AuthRateLimiter rateLimiter;
    @Autowired private PasswordResetMailer resetMailer;
    @Autowired private EmailVerificationMailer verificationMailer;
    @Autowired private EmailVerificationService verification;
    @Autowired private PlanRequestService planRequests;
    @Autowired private UserRepository users;
    @Autowired private ExecutorService passwordResetDeliveryExecutor;
    @MockitoBean private S3Client s3Client;
    @MockitoBean private S3Presigner s3Presigner;

    private Tenant owner;

    @BeforeEach
    void setUp() {
        resend.reset();
        owner = data.tenant("resend");
    }

    @AfterEach
    void clean() {
        verification.setEnforcePublishGate(false);
        data.deleteAll();
        rateLimiter.reset();
    }

    private MockHttpServletResponse forgot(String email) throws Exception {
        return mockMvc.perform(post("/api/auth/forgot-password").contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"" + email + "\"}")).andReturn().getResponse();
    }

    private int resetWith(String token, String password) throws Exception {
        return mockMvc.perform(post("/api/auth/reset-password").contentType(MediaType.APPLICATION_JSON)
                .content("{\"token\":\"" + token + "\",\"newPassword\":\"" + password + "\"}")).andReturn().getResponse().getStatus();
    }

    private void awaitRequests(int count) throws Exception {
        for (int i = 0; i < 100 && resend.received.size() < count; i++) Thread.sleep(50);
        Thread.sleep(200); // nothing more than expected
        assertThat(resend.received).hasSize(count);
    }

    private static void sameAnswer(MockHttpServletResponse a, MockHttpServletResponse b) throws Exception {
        assertThat(a.getStatus()).isEqualTo(202).isEqualTo(b.getStatus());
        assertThat(a.getContentAsString()).isEqualTo(b.getContentAsString());
        assertThat(a.getHeaderNames()).isEqualTo(b.getHeaderNames());
    }

    @Test
    void aRegisteredOwnerGetsExactlyOneEmailWhoseLinkWorksOnce() throws Exception {
        assertThat(resetMailer).isInstanceOf(ResendPasswordResetMailer.class);
        assertThat(forgot(owner.owner().getEmail()).getStatus()).isEqualTo(202);
        awaitRequests(1);

        var body = JsonMapper.shared().readTree(resend.received.get(0).body());
        assertThat(body.get("to").get(0).asString()).isEqualTo(owner.owner().getEmail());
        Matcher link = Pattern.compile("http://frontend\\.test\\.invalid/auth/reset-password#token=(\\S+)").matcher(body.get("text").asString());
        assertThat(link.find()).isTrue();
        assertThat(resetWith(link.group(1), NEW_PASSWORD)).isEqualTo(200);
        assertThat(resetWith(link.group(1), "An0ther-Pass!")).isEqualTo(400);
    }

    @Test
    void anUnknownEmailGetsTheSameAnswerAndNothingIsSent() throws Exception {
        sameAnswer(forgot(owner.owner().getEmail()), forgot("nobody@unknown.test"));
        awaitRequests(1);
    }

    @ParameterizedTest
    @CsvSource({"401,missing_api_key", "403,validation_error", "422,missing_required_field", "429,daily_quota_exceeded", "307,''"})
    void aProviderFailureIsInvisibleToTheVisitor(int status, String name) throws Exception {
        resend.error(status, name);
        sameAnswer(forgot(owner.owner().getEmail()), forgot("nobody@unknown.test"));
        awaitRequests(1);
    }

    @Test
    void aFullQueueIsInvisibleToTheVisitor(CapturedOutput output) throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        try {
            for (int i = 0; i < 202; i++) {
                passwordResetDeliveryExecutor.execute(() -> {
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            long start = System.nanoTime();
            MockHttpServletResponse known = forgot(owner.owner().getEmail());
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
            sameAnswer(known, forgot("nobody@unknown.test"));
            assertThat(output.getAll()).contains("event=email.queue_full");
        } finally {
            release.countDown();
        }
        awaitRequests(0);
    }

    @Test
    void failureLogsUseTheRandomIdAndNoAddress(CapturedOutput output) throws Exception {
        Logger app = (Logger) LoggerFactory.getLogger("com.agafari.com");
        app.setLevel(Level.TRACE);
        try {
            resend.error(422, "validation_error");
            forgot(owner.owner().getEmail());
            awaitRequests(1);
        } finally {
            app.setLevel(null);
        }
        String key = resend.received.get(0).headers().get("idempotency-key");
        String failed = output.getAll().lines().filter(l -> l.contains("event=password_reset.delivery_failed")).findFirst().orElseThrow();
        assertThat(failed).contains("deliveryId=" + key.substring(key.indexOf('/') + 1)).doesNotContain("@").doesNotContain("***");
        assertThat(output.getAll()).doesNotContain(owner.owner().getEmail(), "#token=", FakeResend.KEY, "PROVIDER-TEXT");
    }

    @Test
    void configuringResetEmailDoesNotTurnVerificationOn() throws Exception {
        assertThat(verificationMailer).isInstanceOf(ResendEmailVerificationMailer.class);
        verification.setEnforcePublishGate(true); // even with the publishing flag on
        assertThat(verification.operational()).as("checkout, plan requests and publishing read this").isFalse();
        assertThat(verification.publishGateEnabled()).isFalse();
        assertThat(planRequests.verificationRequired(owner.businessId())).isFalse();

        mockMvc.perform(get("/api/auth/me").header("Authorization", data.bearer(owner))).andExpect(status().isOk())
                .andExpect(jsonPath("$.user.emailVerification.available").value(false))
                .andExpect(jsonPath("$.user.emailVerification.publishGateEnabled").value(false));

        mockMvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON).content("""
                {"fullName":"New Owner","email":"new@resend.test","password":"Str0ng!Pass","businessName":"New Place",
                 "businessPhone":"+251911000778","customSubdomain":"new-place","open24_7":true,"country":"ET",
                 "locationUrl":"https://maps.app.goo.gl/AbC123xyz"}"""))
                .andExpect(status().isCreated());
        assertThat(users.findByEmail("new@resend.test")).isPresent();
        awaitRequests(0);
    }
}

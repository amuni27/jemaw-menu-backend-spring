package com.agafari.com.email;

import com.agafari.com.enums.UserRole;
import com.agafari.com.enums.UserStatus;
import com.agafari.com.jpa.entity.User;
import com.agafari.com.jpa.repository.UserRepository;
import com.agafari.com.security.AdminBootstrap;
import com.agafari.com.security.AuthRateLimiter;
import com.agafari.com.support.AuthenticatorApp;
import com.agafari.com.support.TestDataFactory;
import com.agafari.com.support.TestcontainersConfiguration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * AGF-S2-66: a production start with only the admin's email creates the first Super Admin, who then sets a password with
 * "Forgot password". Real prod profile; "test" supplies the database and dummy secrets; the email provider is a local fake.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles({"prod", "test"})
@TestPropertySource(properties = {"app.admin.bootstrap.email= First.Admin@Agafari.test ", "app.admin.bootstrap.password=",
        "app.email.provider=resend", "app.email.api-key=" + FakeResend.KEY, "app.email.from=" + FakeResend.FROM,
        "app.password-reset.link-base-url=https://menu.site.test/auth/reset-password",
        "app.admin.two-step.required=false", "app.admin.two-step.secret=test-only-two-step-secret-first-production-admin", // AGF-S2-69: "false" must not matter
        "app.email-verification.secret=", "app.email-verification.link-base-url="})
@Import({TestcontainersConfiguration.class, TestDataFactory.class})
@ExtendWith(OutputCaptureExtension.class)
class FirstProductionAdminTest {

    private static final String EMAIL = "first.admin@agafari.test";
    private static final String PASSWORD = "Ch0sen-By-The-Admin!";
    private static final FakeResend resend = new FakeResend();

    /** Replaces the real client, so this context has no way to reach the provider. */
    @TestBean private ResendEmailClient resendEmailClient;

    static ResendEmailClient resendEmailClient() {
        return resend.client();
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private UserRepository users;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private AdminBootstrap bootstrap;
    @Autowired private AuthRateLimiter rateLimiter;
    @Autowired private TestDataFactory data;
    @MockitoBean private S3Client s3Client;
    @MockitoBean private S3Presigner s3Presigner;

    @AfterEach
    void clean() {
        data.deleteAll();
        rateLimiter.reset();
    }

    @AfterAll
    static void stop() {
        resend.close();
    }

    private int send(String path, String json) throws Exception {
        return mockMvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(json)).andReturn().getResponse().getStatus();
    }

    private List<String> audit() {
        return jdbc.queryForList("select action || '/' || outcome || '/' || actor_label from admin_audit_event order by occurred_at", String.class);
    }

    @Test
    void theAdminIsCreatedAtStartupAndSetsTheirOwnPasswordByEmail(CapturedOutput output) throws Exception {
        // AC1
        List<User> admins = users.findAll().stream().filter(u -> u.getRole() == UserRole.ADMIN).toList();
        assertThat(admins).hasSize(1);
        assertThat(admins.get(0).getEmail()).isEqualTo(EMAIL);
        assertThat(admins.get(0).getStatus()).isEqualTo(UserStatus.ACTIVE);
        assertThat(admins.get(0).getBusiness()).isNull();
        assertThat(audit()).containsExactly("ADMIN_BOOTSTRAP_CREATED/SUCCESS/system");
        assertThat(resend.received).as("nothing is sent until someone asks").isEmpty();

        // AC6
        assertThat(send("/api/auth/forgot-password", "{\"email\":\"" + EMAIL + "\"}")).isEqualTo(202);
        for (int i = 0; i < 100 && resend.received.isEmpty(); i++) Thread.sleep(50);
        var mail = JsonMapper.shared().readTree(resend.received.get(0).body());
        assertThat(mail.get("to").get(0).asString()).isEqualTo(EMAIL);
        Matcher link = Pattern.compile("https://menu\\.site\\.test/auth/reset-password#token=(\\S+)").matcher(mail.get("text").asString());
        assertThat(link.find()).isTrue();
        String reset = "{\"token\":\"" + link.group(1) + "\",\"newPassword\":\"" + PASSWORD + "\"}";
        assertThat(send("/api/auth/reset-password", reset)).isEqualTo(200);
        assertThat(send("/api/auth/reset-password", reset)).as("the link works once").isEqualTo(400);
        // AGF-S2-69 AC1: production asks for the second step although the setting says no
        String login = mockMvc.perform(post("/api/admin/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + EMAIL + "\",\"password\":\"" + PASSWORD + "\"}")).andReturn().getResponse().getContentAsString();
        assertThat(login).contains("SETUP_REQUIRED").doesNotContain("\"token\"");
        var twoStep = JsonMapper.shared().readTree(login).get("twoStep");
        String key = twoStep.get("key").asString();
        assertThat(send("/api/admin/auth/two-step", "{\"ticket\":\"" + twoStep.get("ticket").asString() + "\",\"code\":\"" + AuthenticatorApp.code(key, 0) + "\"}")).isEqualTo(200);
        assertThat(audit()).hasSize(4);
        assertThat(audit().get(1)).startsWith("ADMIN_PASSWORD_RESET/SUCCESS/").doesNotContain(EMAIL);
        assertThat(audit().get(2)).startsWith("ADMIN_TWO_STEP_SET_UP/SUCCESS/");
        assertThat(audit().get(3)).startsWith("ADMIN_LOGIN_SUCCEEDED/SUCCESS/");

        // AC3: the next starts change nothing, with the same address, another one or an invalid one
        String hash = users.findByEmail(EMAIL).orElseThrow().getPasswordHash();
        for (String email : List.of(EMAIL, "second@agafari.test", "not-an-address")) {
            assertThat(bootstrap.bootstrap(email, "", false, true)).isEqualTo(AdminBootstrap.Result.ALREADY_BOOTSTRAPPED);
        }
        assertThat(users.count()).isEqualTo(1);
        assertThat(users.findByEmail(EMAIL).orElseThrow().getPasswordHash()).isEqualTo(hash);

        // AC8
        assertThat(output.getAll()).contains("event=admin.bootstrap.created")
                .doesNotContainIgnoringCase(EMAIL).doesNotContain(PASSWORD, key, link.group(1), "#token=");
    }
}

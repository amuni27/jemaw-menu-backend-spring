package com.agafari.com.admin;

import com.agafari.com.jpa.entity.User;
import com.agafari.com.jpa.repository.UserRepository;
import com.agafari.com.security.AdminTwoStepReset;
import com.agafari.com.security.AuthRateLimiter;
import com.agafari.com.support.AbstractIntegrationTest;
import com.agafari.com.support.TestDataFactory;
import com.agafari.com.support.TestDataFactory.Tenant;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static com.agafari.com.support.AuthenticatorApp.code;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * AGF-S2-69: Super Admins sign in with their password and a code from an authenticator app. The codes here are computed by
 * the test itself, as a phone would do it, from the key shown once at the first sign-in.
 */
@TestPropertySource(properties = {"app.admin.two-step.required=true", "app.admin.two-step.secret=test-only-two-step-secret-distinct-from-others-69"})
@ExtendWith(OutputCaptureExtension.class)
class AdminTwoStepTest extends AbstractIntegrationTest {

    private static final String CODE_INVALID = "TWO_STEP_CODE_INVALID";
    private static final String SIGN_IN_AGAIN = "TWO_STEP_SIGN_IN_AGAIN";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository users;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private AuthRateLimiter limiter;
    @Autowired private AdminTwoStepReset emergency;

    private record SetUp(User admin, String key, String token, List<String> backupCodes) {
    }

    // ------------------------------------------------------------------ first sign-in

    @Test
    void ac1ThePasswordAloneOpensNothingAndStartsTheSetup() throws Exception {
        User admin = data.admin("first");
        MockHttpServletResponse login = login(admin);
        assertThat(login.getStatus()).isEqualTo(200);
        assertThat(login.getContentAsString()).doesNotContain("\"token\"");
        assertThat(text(login, "$.twoStep.status")).isEqualTo("SETUP_REQUIRED");
        assertThat(text(login, "$.twoStep.key")).matches("[A-Z2-7]{32}");
        assertThat(text(login, "$.twoStep.uri")).startsWith("otpauth://totp/Agafari:first%40admin.agafari.local?secret=" + text(login, "$.twoStep.key"))
                .contains("issuer=Agafari", "digits=6", "period=30");
        assertThat(count("admin_two_step")).as("nothing is stored before the first code").isZero();
        assertThat(audit()).isEmpty();
    }

    @Test
    void ac2TheRightCodeFinishesTheSetupAndShowsTenBackupCodesOnce() throws Exception {
        SetUp me = setUp("setup");
        assertThat(me.backupCodes()).hasSize(10).doesNotHaveDuplicates().allMatch(c -> c.matches("[A-HJ-NP-Z2-9]{5}-[A-HJ-NP-Z2-9]{5}"));
        assertThat(adminRequest(me.token())).isEqualTo(200);
        assertThat(audit()).containsExactly("ADMIN_TWO_STEP_SET_UP/SUCCESS", "ADMIN_LOGIN_SUCCEEDED/SUCCESS");

        MockHttpServletResponse next = login(me.admin());
        assertThat(text(next, "$.twoStep.status")).isEqualTo("CODE_REQUIRED");
        assertThat(next.getContentAsString()).doesNotContain("\"key\"", "otpauth", me.key());
    }

    @Test
    void aWrongFirstCodeStoresNothing() throws Exception {
        User admin = data.admin("wrong-first");
        MockHttpServletResponse login = login(admin);
        MockHttpServletResponse answer = second(text(login, "$.twoStep.ticket"), wrongCode(text(login, "$.twoStep.key")));
        assertThat(answer.getStatus()).isEqualTo(400);
        assertThat(text(answer, "$.code")).isEqualTo(CODE_INVALID);
        assertThat(count("admin_two_step") + count("admin_backup_code")).isZero();
    }

    @Test
    void anotherOpenSetupPageCantReplaceTheFinishedOne() throws Exception {
        User admin = data.admin("two-pages");
        MockHttpServletResponse one = login(admin);
        MockHttpServletResponse two = login(admin);
        assertThat(text(one, "$.twoStep.key")).isNotEqualTo(text(two, "$.twoStep.key"));
        assertThat(second(text(one, "$.twoStep.ticket"), code(text(one, "$.twoStep.key"), 0)).getStatus()).isEqualTo(200);
        MockHttpServletResponse late = second(text(two, "$.twoStep.ticket"), code(text(two, "$.twoStep.key"), 0));
        assertThat(late.getStatus()).isEqualTo(400);
        assertThat(text(late, "$.code")).isEqualTo(SIGN_IN_AGAIN);
    }

    // ------------------------------------------------------------------ every later sign-in

    @Test
    void ac3And4ACodeOpensThePortalOnceAndOldOrWrongOnesDont() throws Exception {
        SetUp me = setUp("codes");
        String ticket = ticket(me);
        for (String refused : List.of(code(me.key(), 0), code(me.key(), -4), wrongCode(me.key()), "", "12345")) {
            assertThat(second(ticket, refused).getStatus()).as("used, old, wrong, empty, short").isEqualTo(400);
        }
        limiter.reset();
        MockHttpServletResponse ok = second(ticket, code(me.key(), 1));
        assertThat(ok.getStatus()).isEqualTo(200);
        assertThat(ok.getContentAsString()).doesNotContain("\"backupCodes\":");
        assertThat(((Number) JsonPath.read(ok.getContentAsString(), "$.backupCodesLeft")).intValue()).isEqualTo(10);
        assertThat(adminRequest(text(ok, "$.token"))).isEqualTo(200);
        assertThat(second(ticket(me), code(me.key(), 1)).getStatus()).as("the same code again").isEqualTo(400);
        assertThat(audit()).contains("ADMIN_LOGIN_FAILED/FAILURE").endsWith("ADMIN_LOGIN_SUCCEEDED/SUCCESS", "ADMIN_LOGIN_FAILED/FAILURE");
        assertThat(jdbc.queryForList("select distinct detail from admin_audit_event where outcome = 'FAILURE'", String.class)).containsExactly("wrong_code");
    }

    @Test
    void oneCodeUsedTwiceAtTheSameTimeOpensOneSession() throws Exception {
        SetUp me = setUp("parallel");
        String ticket = ticket(me);
        String code = code(me.key(), 1);
        try (var pool = Executors.newFixedThreadPool(4)) {
            Callable<Integer> attempt = () -> second(ticket, code).getStatus();
            List<Integer> answers = pool.invokeAll(List.of(attempt, attempt, attempt, attempt)).stream().map(f -> {
                try {
                    return f.get();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }).toList();
            assertThat(answers).containsExactlyInAnyOrder(200, 400, 400, 400);
        }
    }

    @Test
    void ac5TheFirstStepAloneIsRefusedOnEveryRequest() throws Exception {
        SetUp me = setUp("first-step");
        assertThat(adminRequest(ticket(me))).as("the ticket is no session").isEqualTo(401);
        assertThat(adminRequest(data.adminBearer(me.admin()).substring(7))).as("a session without the second step").isEqualTo(401);
        assertThat(second("not-a-ticket", code(me.key(), 1)).getStatus()).isEqualTo(400);
        assertThat(second(me.token(), code(me.key(), 1)).getStatus()).as("a session is no ticket").isEqualTo(400);
        for (String path : List.of("/api/admin/two-step/backup-codes", "/api/admin/two-step")) {
            assertThat(mockMvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content("{\"code\":\"000000\"}")).andReturn().getResponse().getStatus()).isEqualTo(401);
        }
    }

    @Test
    void ac6FiveWrongCodesBlockTheRightOneToo() throws Exception {
        SetUp me = setUp("limited");
        String ticket = ticket(me);
        for (int i = 0; i < 5; i++) assertThat(second(ticket, wrongCode(me.key())).getStatus()).isEqualTo(400);
        MockHttpServletResponse blocked = second(ticket, code(me.key(), 1));
        assertThat(blocked.getStatus()).isEqualTo(429);
        assertThat(blocked.getHeader("Retry-After")).isNotNull();
        assertThat(second(ticket(me), me.backupCodes().get(0)).getStatus()).as("a new password step doesn't help").isEqualTo(429);
        assertThat(regenerate(me.token(), code(me.key(), 1)).getStatus()).isEqualTo(429);
    }

    // ------------------------------------------------------------------ backup codes

    @Test
    void ac7ABackupCodeWorksOnce() throws Exception {
        SetUp me = setUp("backup");
        MockHttpServletResponse ok = second(ticket(me), " " + me.backupCodes().get(3).toLowerCase().replace("-", " "));
        assertThat(ok.getStatus()).isEqualTo(200);
        assertThat(((Number) JsonPath.read(ok.getContentAsString(), "$.backupCodesLeft")).intValue()).isEqualTo(9);
        assertThat(second(ticket(me), me.backupCodes().get(3)).getStatus()).isEqualTo(400);
        assertThat(audit()).contains("ADMIN_TWO_STEP_BACKUP_CODE_USED/SUCCESS");
    }

    @Test
    void aBackupCodeOfAnotherAdminIsRefused() throws Exception {
        SetUp one = setUp("one");
        SetUp two = setUp("two");
        assertThat(second(ticket(one), two.backupCodes().get(0)).getStatus()).isEqualTo(400);
        assertThat(second(ticket(one), code(two.key(), 1)).getStatus()).isEqualTo(400);
    }

    @Test
    void ac9NewBackupCodesNeedACodeFromTheAppAndReplaceTheOldOnes() throws Exception {
        SetUp me = setUp("renew");
        assertThat(regenerate(me.token(), me.backupCodes().get(0)).getStatus()).as("a backup code isn't enough").isEqualTo(400);
        assertThat(regenerate(me.token(), wrongCode(me.key())).getStatus()).isEqualTo(400);
        MockHttpServletResponse ok = regenerate(me.token(), code(me.key(), 1));
        assertThat(ok.getStatus()).isEqualTo(200);
        List<String> fresh = JsonPath.read(ok.getContentAsString(), "$.backupCodes");
        assertThat(fresh).hasSize(10).doesNotContainAnyElementsOf(me.backupCodes());
        assertThat(second(ticket(me), me.backupCodes().get(0)).getStatus()).isEqualTo(400);
        assertThat(second(ticket(me), fresh.get(0)).getStatus()).isEqualTo(200);
        assertThat(audit()).contains("ADMIN_TWO_STEP_BACKUP_CODES_RENEWED/SUCCESS");

        String state = mockMvc.perform(get("/api/admin/two-step").header("Authorization", "Bearer " + me.token())).andReturn().getResponse().getContentAsString();
        assertThat((Boolean) JsonPath.read(state, "$.required")).isTrue();
        assertThat(((Number) JsonPath.read(state, "$.backupCodesLeft")).intValue()).isEqualTo(9);
    }

    // ------------------------------------------------------------------ passwords, accounts, owners

    @Test
    void ac8ANewPasswordKeepsTheSecondStepAndEndsAnOpenFirstStep() throws Exception {
        SetUp me = setUp("reset");
        String before = ticket(me);
        User admin = users.findById(me.admin().getId()).orElseThrow();
        admin.setPasswordHash(passwordEncoder.encode("An0ther-Passw0rd!"));
        users.save(admin);
        MockHttpServletResponse stale = second(before, code(me.key(), 1));
        assertThat(text(stale, "$.code")).isEqualTo(SIGN_IN_AGAIN);
        MockHttpServletResponse login = login(admin.getEmail(), "An0ther-Passw0rd!");
        assertThat(login.getContentAsString()).doesNotContain("\"token\"");
        assertThat(text(login, "$.twoStep.status")).isEqualTo("CODE_REQUIRED");
    }

    @Test
    void anAccountSuspendedBetweenTheStepsIsRefused() throws Exception {
        SetUp me = setUp("suspended");
        String ticket = ticket(me);
        jdbc.update("update users set status = 'SUSPENDED' where id = ?", me.admin().getId());
        assertThat(second(ticket, code(me.key(), 1)).getStatus()).isEqualTo(400);
    }

    @Test
    void aWrongPasswordStillGetsTheSameAnswer() throws Exception {
        SetUp me = setUp("wrong-password");
        MockHttpServletResponse known = login(me.admin().getEmail(), "Wrong-Passw0rd!");
        MockHttpServletResponse unknown = login("nobody@admin.agafari.local", "Wrong-Passw0rd!");
        assertThat(known.getStatus()).isEqualTo(400).isEqualTo(unknown.getStatus());
        assertThat(text(known, "$.message")).isEqualTo("Invalid credentials").isEqualTo(text(unknown, "$.message"));
        assertThat(known.getContentAsString()).doesNotContain("twoStep");
    }

    @Test
    void ac13OwnersSignInAsBefore() throws Exception {
        Tenant owner = data.tenant("owner-as-before");
        MockHttpServletResponse login = mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + owner.owner().getEmail() + "\",\"password\":\"" + TestDataFactory.PASSWORD + "\"}")).andReturn().getResponse();
        assertThat(login.getStatus()).isEqualTo(200);
        assertThat(mockMvc.perform(get("/api/menus").header("Authorization", "Bearer " + text(login, "$.token"))).andReturn().getResponse().getStatus()).isNotIn(401, 403);
    }

    @Test
    void ac12NoReadableSecretInTheDatabaseOrTheLog(CapturedOutput output) throws Exception {
        SetUp me = setUp("secrets");
        String ticket = ticket(me);
        String code = code(me.key(), 1);
        second(ticket, code);
        second(ticket(me), me.backupCodes().get(0));
        String stored = jdbc.queryForList("select * from admin_two_step").toString() + jdbc.queryForList("select * from admin_backup_code")
                + jdbc.queryForList("select * from admin_audit_event");
        for (String text : List.of(stored, output.getAll())) {
            assertThat(text).doesNotContain(me.key(), ticket, me.token());
            for (String backup : me.backupCodes()) assertThat(text).doesNotContain(backup, backup.replace("-", ""));
        }
        assertThat(output.getAll()).doesNotContain(me.admin().getEmail());
    }

    // ------------------------------------------------------------------ emergency reset

    @Test
    void ac10TheEmergencyResetWorksOncePerSetting() throws Exception {
        SetUp me = setUp("lost-phone");
        String email = me.admin().getEmail();
        String before = ticket(me);
        assertThat(emergency.reset(" " + email.toUpperCase() + " ")).isEqualTo(AdminTwoStepReset.Result.RESET);
        assertThat(count("admin_backup_code")).isZero();
        assertThat(second(before, code(me.key(), 1)).getStatus()).as("an open first step ends").isEqualTo(400);

        MockHttpServletResponse login = login(me.admin());
        assertThat(text(login, "$.twoStep.status")).isEqualTo("SETUP_REQUIRED");
        assertThat(second(text(login, "$.twoStep.ticket"), code(text(login, "$.twoStep.key"), 1)).getStatus()).isEqualTo(200);

        assertThat(emergency.reset(email)).as("a restart with the same setting").isEqualTo(AdminTwoStepReset.Result.ALREADY_DONE);
        assertThat(text(login(me.admin()), "$.twoStep.status")).isEqualTo("CODE_REQUIRED");

        assertThat(emergency.reset("")).as("the setting was removed").isEqualTo(AdminTwoStepReset.Result.NOT_REQUESTED);
        assertThat(text(login(me.admin()), "$.twoStep.status")).isEqualTo("CODE_REQUIRED");
        assertThat(emergency.reset(email)).as("a later emergency").isEqualTo(AdminTwoStepReset.Result.RESET);
        assertThat(audit()).filteredOn(a -> a.equals("ADMIN_TWO_STEP_RESET/SUCCESS")).hasSize(2);
    }

    @Test
    void ac10AnyOtherAddressChangesNothingAndDoesntStopTheStart(CapturedOutput output) throws Exception {
        SetUp me = setUp("stays");
        Tenant owner = data.tenant("reset-owner");
        for (String email : List.of("nobody@admin.agafari.local", owner.owner().getEmail(), "not-an-address")) {
            assertThat(emergency.reset(email)).isEqualTo(AdminTwoStepReset.Result.NO_SUCH_ADMIN);
            assertThat(output.getAll()).doesNotContain(email);
        }
        assertThat(text(login(me.admin()), "$.twoStep.status")).isEqualTo("CODE_REQUIRED");
    }

    // ------------------------------------------------------------------ helpers

    private SetUp setUp(String label) throws Exception {
        User admin = data.admin(label);
        MockHttpServletResponse login = login(admin);
        String key = text(login, "$.twoStep.key");
        MockHttpServletResponse done = second(text(login, "$.twoStep.ticket"), code(key, 0));
        assertThat(done.getStatus()).isEqualTo(200);
        return new SetUp(admin, key, text(done, "$.token"), JsonPath.read(done.getContentAsString(), "$.backupCodes"));
    }

    private MockHttpServletResponse login(User admin) throws Exception {
        return login(admin.getEmail(), TestDataFactory.PASSWORD);
    }

    private MockHttpServletResponse login(String email, String password) throws Exception {
        return send("/api/admin/auth/login", "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}", null);
    }

    private String ticket(SetUp me) throws Exception {
        return text(login(me.admin()), "$.twoStep.ticket");
    }

    private MockHttpServletResponse second(String ticket, String code) throws Exception {
        return send("/api/admin/auth/two-step", "{\"ticket\":\"" + ticket + "\",\"code\":\"" + code + "\"}", null);
    }

    private MockHttpServletResponse regenerate(String token, String code) throws Exception {
        return send("/api/admin/two-step/backup-codes", "{\"code\":\"" + code + "\"}", token);
    }

    private MockHttpServletResponse send(String path, String json, String token) throws Exception {
        var request = post(path).contentType(MediaType.APPLICATION_JSON).content(json);
        if (token != null) request.header("Authorization", "Bearer " + token);
        return mockMvc.perform(request).andReturn().getResponse();
    }

    private int adminRequest(String token) throws Exception {
        return mockMvc.perform(get("/api/admin/audit-events").header("Authorization", "Bearer " + token)).andReturn().getResponse().getStatus();
    }

    private List<String> audit() {
        return jdbc.queryForList("select action || '/' || outcome from admin_audit_event order by occurred_at", String.class);
    }

    private int count(String table) {
        return jdbc.queryForObject("select count(*) from " + table, Integer.class);
    }

    private static String text(MockHttpServletResponse response, String path) throws Exception {
        return JsonPath.read(response.getContentAsString(), path);
    }

    /** A 6-digit code that is none of the codes accepted around now. */
    private static String wrongCode(String key) {
        for (int i = 0; ; i++) {
            String candidate = "%06d".formatted(i);
            boolean near = false;
            for (int step = -3; step <= 3; step++) near |= candidate.equals(code(key, step));
            if (!near) return candidate;
        }
    }
}

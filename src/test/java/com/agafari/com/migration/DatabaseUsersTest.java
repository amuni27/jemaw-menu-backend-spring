package com.agafari.com.migration;

import com.agafari.com.AgafariMenuBackendApplication;
import com.agafari.com.support.AbstractIntegrationTest;
import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * AGF-S2-70: production works with two database users. Starts the real application with the prod profile on a throwaway
 * database whose owner is, as on Render, not a superuser but may create users.
 */
@ExtendWith(OutputCaptureExtension.class)
class DatabaseUsersTest extends AbstractIntegrationTest {

    private static final String DB = "s270_users", OWNER = "s270_owner", APP = "s270-app"; // the hyphen needs quoting
    private static final String OWNER_PASSWORD = "test-only-owner-pw-1", APP_PASSWORD = "test-only-app-pw-1", NEW_PASSWORD = "test-only-app-pw-2";

    @Autowired private DataSource dataSource;
    @Autowired private JdbcTemplate admin;
    private String url;
    private JdbcTemplate asSuperuser;

    @BeforeEach
    void anEmptyDatabaseWithItsOwner() throws Exception {
        HikariDataSource pool = dataSource.unwrap(HikariDataSource.class);
        url = pool.getJdbcUrl().replaceFirst("(jdbc:postgresql://[^/]+/)[^?]+", "$1" + DB);
        dropEverything();
        admin.execute("create role " + OWNER + " login createrole createdb password '" + OWNER_PASSWORD + "'");
        admin.execute("create database " + DB + " owner " + OWNER);
        asSuperuser = new JdbcTemplate(new DriverManagerDataSource(url, pool.getUsername(), pool.getPassword()));
    }

    @AfterEach
    void dropEverything() {
        admin.execute("drop database if exists " + DB + " with (force)");
        admin.execute("drop role if exists \"" + APP + "\"");
        admin.execute("drop role if exists " + OWNER);
    }

    @Test
    void aReleaseBuildsTheTablesAndTheApplicationWorksWithFewRights(CapturedOutput output) {
        try (ConfigurableApplicationContext app = release(APP_PASSWORD)) { // AC1
            JdbcTemplate jdbc = app.getBean(JdbcTemplate.class);
            assertThat(jdbc.queryForObject("select current_user", String.class)).isEqualTo(APP);
            assertThat(app.getBean(Flyway.class).info().pending()).isEmpty();
            assertThat(jdbc.update("insert into menu_type (id, name, \"createdAt\", \"updatedAt\") values ('mt-test', 'Test', now(), now())")).isOne();
            assertThat(jdbc.update("delete from menu_type where id = 'mt-test'")).isOne();
        }
        assertThat(owners()).containsOnly(OWNER);

        JdbcTemplate app = as(APP, APP_PASSWORD);
        for (String sql : List.of("create table x (id int)", "create schema x", "alter table users add column x int", "truncate users cascade", // AC2
                "truncate admin_audit_event", "drop table special", "alter table payment disable trigger all", "drop trigger payment_append_only on payment",
                "create role x", "create database x", "set session_replication_role = replica", "set role " + OWNER,
                "create or replace function payment_append_only() returns trigger language plpgsql as 'begin return new; end'",
                "update admin_audit_event set action = 'x'", "delete from admin_audit_event", // AC3
                "update payment set amount_minor = 1", "delete from payment", "update plan_price set amount_minor = 1", "delete from plan_price",
                "insert into subscription_plan select * from subscription_plan", "delete from subscription_plan",
                "update monetization_config set version = 9", "delete from monetization_config", "update owner_activity_event set action = 'x'",
                "delete from flyway_schema_history", "update flyway_schema_history set success = false"))
            assertThatThrownBy(() -> app.execute(sql)).as(sql).hasStackTraceContaining("ERROR: ")
                    .satisfies(e -> assertThat(trace(e)).containsAnyOf("permission denied", "must be owner"));
        // The code locks these rows, which needs an update right on one column; the trigger still refuses the change
        app.queryForList("select id from payment for share");
        assertThat(app.queryForList("select code from subscription_plan for update")).isNotEmpty();
        assertThatThrownBy(() -> app.execute("update subscription_plan set code = 'X'")).hasStackTraceContaining("subscription_plan is read-only");
        noPasswordIn(output.getAll()); // AC11
    }

    @Test
    void betweenReleasesItStartsWithoutTheOwner() { // AC5
        release(APP_PASSWORD).close();
        try (ConfigurableApplicationContext app = start(APP, APP_PASSWORD)) {
            assertThat(app.getBean(JdbcTemplate.class).queryForObject("select current_user", String.class)).isEqualTo(APP);
        }
    }

    @Test
    void anOutdatedDatabaseWithoutTheOwnerStopsTheStart(CapturedOutput output) { // AC6, AC11
        release(APP_PASSWORD).close();
        asSuperuser.execute("drop table admin_backup_code, admin_two_step");
        asSuperuser.execute("delete from flyway_schema_history where version = '28'");

        assertThatThrownBy(() -> start(APP, APP_PASSWORD)).hasStackTraceContaining("DB_OWNER_USERNAME").satisfies(e -> noPasswordIn(trace(e)));

        assertThat(asSuperuser.queryForObject("select count(*) from flyway_schema_history where version = '28'", Integer.class)).isZero();
        assertThat(asSuperuser.queryForObject("select to_regclass('admin_two_step') is null", Boolean.class)).isTrue();
        noPasswordIn(output.getAll());
        release(APP_PASSWORD).close(); // the release then works
    }

    @Test
    void anApplicationUserWithTooManyRightsStopsTheStart() { // AC7
        assertThatThrownBy(() -> start(OWNER, OWNER_PASSWORD)).hasStackTraceContaining("too many rights");
        assertThatThrownBy(() -> start(OWNER, OWNER_PASSWORD, owner(OWNER, OWNER_PASSWORD))).hasStackTraceContaining("must be two different users");
        assertThat(tables()).as("nothing was created").isZero();

        admin.execute("create role \"" + APP + "\" login password '" + APP_PASSWORD + "' in role " + OWNER);
        assertThatThrownBy(() -> release(APP_PASSWORD)).hasStackTraceContaining("too many rights");
        assertThat(tables()).as("refused before the tables were built").isZero();
        admin.execute("revoke " + OWNER + " from \"" + APP + "\"");
        admin.execute("grant \"" + APP + "\" to " + OWNER + " with admin option");

        release(APP_PASSWORD).close();
        asSuperuser.execute("grant truncate on payment to \"" + APP + "\"");
        assertThatThrownBy(() -> start(APP, APP_PASSWORD)).hasStackTraceContaining("too many rights").hasStackTraceContaining("payment");
        release(APP_PASSWORD).close(); // AC8: a release corrects it
        start(APP, APP_PASSWORD).close();
    }

    @Test
    void anIncompleteOwnerSettingStopsTheStart() {
        assertThatThrownBy(() -> start(APP, APP_PASSWORD, owner(OWNER, ""))).hasStackTraceContaining("DB_OWNER_PASSWORD");
        assertThatThrownBy(() -> start(APP, APP_PASSWORD, owner("", OWNER_PASSWORD))).hasStackTraceContaining("DB_OWNER_USERNAME");
        assertThat(tables()).isZero();
    }

    @Test
    void aLaterReleaseCorrectsTheRightsAndThePassword() { // AC8
        release(APP_PASSWORD).close();
        String before = storedPassword();
        asSuperuser.execute("grant all on all tables in schema public to \"" + APP + "\"");
        asSuperuser.execute("grant create on schema public to \"" + APP + "\"");
        asSuperuser.execute("revoke select on users from \"" + APP + "\"");

        release(NEW_PASSWORD).close();

        assertThat(storedPassword()).startsWith("SCRAM-SHA-256$").isNotEqualTo(before);
        JdbcTemplate app = as(APP, NEW_PASSWORD);
        assertThat(app.queryForObject("select count(*) from users", Integer.class)).isZero();
        assertThatThrownBy(() -> app.execute("truncate payment")).hasStackTraceContaining("permission denied");
        assertThatThrownBy(() -> app.execute("create table x (id int)")).hasStackTraceContaining("permission denied");
    }

    @Test
    void aDatabaseUsedOnlyByItsOwnerKeepsItsData() { // AC9
        Flyway.configure().dataSource(url, OWNER, OWNER_PASSWORD).load().migrate();
        as(OWNER, OWNER_PASSWORD).execute("insert into menu_type (id, name, \"createdAt\", \"updatedAt\") values ('mt-mine', 'Mine', now(), now())");

        try (ConfigurableApplicationContext app = release(APP_PASSWORD)) {
            assertThat(app.getBean(JdbcTemplate.class).queryForObject("select name from menu_type where id = 'mt-mine'", String.class)).isEqualTo("Mine");
        }
    }

    // ---- helpers ----

    private ConfigurableApplicationContext release(String appPassword) {
        return start(APP, appPassword, owner(OWNER, OWNER_PASSWORD));
    }

    private static String[] owner(String user, String password) {
        return new String[]{"--DB_OWNER_USERNAME=" + user, "--DB_OWNER_PASSWORD=" + password};
    }

    private ConfigurableApplicationContext start(String user, String password, String... extra) {
        List<String> args = new ArrayList<>(List.of("--server.port=0",
                "--spring.datasource.url=" + url, "--spring.datasource.username=" + user, "--spring.datasource.password=" + password,
                "--app.jwt.secret=test-only-jwt-secret-not-used-anywhere-else-0123456789",
                "--cloudflare.accessKey=test-access-key", "--cloudflare.secretKey=test-secret-key", "--cloudflare.bucket=test-bucket",
                "--cloudflare.endpoint=https://r2.test.invalid", "--cloudflare.publicBaseUrl=https://images.test.invalid",
                "--app.email.provider=resend", "--app.email.api-key=synthetic-email-key", "--app.email.from=Agafari <no-reply@mail.sender.test>",
                "--app.password-reset.secret=synthetic-reset-secret-0123456789-abcdef",
                "--app.password-reset.link-base-url=https://menu.site.test/auth/reset-password"));
        args.addAll(List.of(extra));
        return new SpringApplicationBuilder(AgafariMenuBackendApplication.class).profiles("prod").run(args.toArray(String[]::new));
    }

    private JdbcTemplate as(String user, String password) {
        return new JdbcTemplate(new DriverManagerDataSource(url, user, password));
    }

    private int tables() {
        return asSuperuser.queryForObject("select count(*) from information_schema.tables where table_schema = 'public'", Integer.class);
    }

    private List<String> owners() {
        return asSuperuser.queryForList("select distinct tableowner from pg_tables where schemaname = 'public'", String.class);
    }

    private String storedPassword() {
        return admin.queryForObject("select rolpassword from pg_authid where rolname = ?", String.class, APP);
    }

    private static void noPasswordIn(String text) {
        assertThat(text).doesNotContain(OWNER_PASSWORD, APP_PASSWORD, NEW_PASSWORD);
    }

    private static String trace(Throwable e) {
        StringWriter out = new StringWriter();
        e.printStackTrace(new PrintWriter(out));
        return out.toString();
    }
}

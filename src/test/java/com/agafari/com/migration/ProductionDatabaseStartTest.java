package com.agafari.com.migration;

import com.agafari.com.AgafariMenuBackendApplication;
import com.agafari.com.support.AbstractIntegrationTest;
import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * AGF-S1-08B: starts the real application with the prod profile alone (no test profile) on a throwaway database of its
 * own. Only the connection and dummy secrets are supplied; the schema settings come from {@code application-prod.yml}.
 */
@ExtendWith(OutputCaptureExtension.class)
class ProductionDatabaseStartTest extends AbstractIntegrationTest {

    private static final String DB = "s108b_prod_start", APP = "s108b_app";
    private static final String ADOPT = "--spring.flyway.baseline-on-migrate=true"; // the documented one-time override

    @Autowired private DataSource dataSource;
    @Autowired private JdbcTemplate admin;
    private String url, username, password;
    private JdbcTemplate prod;

    @BeforeEach
    void anEmptyDatabase() throws Exception {
        HikariDataSource pool = dataSource.unwrap(HikariDataSource.class);
        url = pool.getJdbcUrl().replaceFirst("(jdbc:postgresql://[^/]+/)[^?]+", "$1" + DB);
        username = pool.getUsername();
        password = pool.getPassword();
        admin.execute("drop database if exists " + DB + " with (force)");
        admin.execute("drop role if exists " + APP);
        admin.execute("create database " + DB);
        prod = new JdbcTemplate(new DriverManagerDataSource(url, username, password));
    }

    @AfterEach
    void dropDatabase() {
        admin.execute("drop database if exists " + DB + " with (force)");
        admin.execute("drop role if exists " + APP);
    }

    @Test
    void anEmptyDatabaseIsBuiltFromTheMigrations() {
        try (ConfigurableApplicationContext app = startProduction()) {
            assertThat(app.getBean(Flyway.class).info().pending()).isEmpty();
        }
        assertThat(table("flyway_schema_history")).isTrue();
        assertThat(table("billing_account")).as("a table no entity creates").isTrue();
        assertThat(count("select count(*) from information_schema.triggers where trigger_schema = 'public'")).isPositive();
        assertThat(count("select count(*) from menu_type")).isEqualTo(9);
    }

    @Test
    void anExistingDatabaseIsRefusedAndLeftUnchanged() throws Exception {
        existingDatabaseWithAUser();
        String before = columns();

        assertThatThrownBy(this::startProduction).hasStackTraceContaining("no schema history table");

        assertThat(columns()).isEqualTo(before);
        assertThat(table("flyway_schema_history")).isFalse();
    }

    @Test
    void anExistingDatabaseIsAdoptedOnlyWithTheOneTimeOverrideAndKeepsItsData() throws Exception {
        existingDatabaseWithAUser();

        startProduction(ADOPT).close();

        assertThat(prod.queryForObject("select type from flyway_schema_history where version = '1'", String.class)).isEqualTo("BASELINE");
        assertThat(prod.queryForObject("select email from users where id = 'u1'", String.class)).isEqualTo("owner@test.local");
        startProduction().close(); // the next start works without the override
    }

    @Test
    void aMissingColumnStopsTheStartInsteadOfBeingAdded() throws Exception {
        existingDatabaseWithAUser();
        prod.execute("alter table business drop column logo_key");

        assertThatThrownBy(() -> startProduction(ADOPT)).hasStackTraceContaining("missing column [logo_key]");
    }

    /** AGF-S2-32: refused before a connection is opened, so the refusal can't migrate or change a database. */
    @Test
    void invalidEmailSettingsAreRefusedBeforeTheDatabaseIsOpened(CapturedOutput output) {
        assertThatThrownBy(() -> startProduction("--app.email.api-key=", "--app.password-reset.link-base-url=http://PRIVATE-VALUE.test"))
                .hasStackTraceContaining("APP_EMAIL_API_KEY").hasStackTraceContaining("APP_PASSWORD_RESET_LINK_BASE_URL")
                .satisfies(e -> assertThat(stackTrace(e)).doesNotContain("PRIVATE-VALUE"));

        String started = "The following 1 profile is active: \"prod\"";
        assertThat(output.getAll()).contains(started).doesNotContain("PRIVATE-VALUE");
        assertThat(output.getAll().substring(output.getAll().lastIndexOf(started))).as("no connection pool was started").doesNotContain("HikariPool", "Flyway");
        assertThat(table("flyway_schema_history")).isFalse();
        assertThat(count("select count(*) from information_schema.tables where table_schema = 'public'")).isZero();
    }

    private static String stackTrace(Throwable e) {
        java.io.StringWriter out = new java.io.StringWriter();
        e.printStackTrace(new java.io.PrintWriter(out));
        return out.toString();
    }

    private ConfigurableApplicationContext startProduction(String... extra) {
        List<String> args = new ArrayList<>(List.of("--server.port=0",
                "--spring.datasource.url=" + url, "--spring.datasource.username=" + APP, "--spring.datasource.password=synthetic-app-password",
                "--DB_OWNER_USERNAME=" + username, "--DB_OWNER_PASSWORD=" + password, // AGF-S2-70: a release
                "--app.jwt.secret=test-only-jwt-secret-not-used-anywhere-else-0123456789",
                "--cloudflare.accessKey=test-access-key", "--cloudflare.secretKey=test-secret-key", "--cloudflare.bucket=test-bucket",
                "--cloudflare.endpoint=https://r2.test.invalid", "--cloudflare.publicBaseUrl=https://images.test.invalid",
                // AGF-S2-32: production requires complete email settings (synthetic; nothing is sent)
                "--app.email.provider=resend", "--app.email.api-key=synthetic-email-key", "--app.email.from=Agafari <no-reply@mail.sender.test>",
                "--app.password-reset.secret=synthetic-reset-secret-0123456789-abcdef",
                "--app.password-reset.link-base-url=https://menu.site.test/auth/reset-password"));
        for (String e : extra) args.removeIf(a -> a.startsWith(e.substring(0, e.indexOf('=') + 1))); // a repeated option would be joined, not replaced
        args.addAll(List.of(extra));
        return new SpringApplicationBuilder(AgafariMenuBackendApplication.class).profiles("prod").run(args.toArray(String[]::new));
    }

    private void existingDatabaseWithAUser() throws Exception {
        String ddl = new ClassPathResource("db/legacy/ddl-auto-schema.sql").getContentAsString(StandardCharsets.UTF_8);
        for (String statement : ddl.split(";")) {
            String sql = statement.lines().filter(l -> !l.strip().startsWith("--")).reduce("", (a, b) -> a + "\n" + b).strip();
            if (!sql.isEmpty()) prod.execute(sql);
        }
        prod.execute("insert into users (id, email, full_name, password_hash, role, status, \"createdAt\", \"updatedAt\") "
                + "values ('u1', 'owner@test.local', 'Owner', 'hash', 'VENUE', 'ACTIVE', now(), now())");
    }

    private String columns() {
        return prod.queryForObject("select string_agg(table_name || '.' || column_name || ' ' || data_type, ',' order by table_name, column_name) "
                + "from information_schema.columns where table_schema = 'public'", String.class);
    }

    private boolean table(String name) {
        return Boolean.TRUE.equals(prod.queryForObject("select to_regclass(?) is not null", Boolean.class, "public." + name));
    }

    private int count(String sql) {
        return prod.queryForObject(sql, Integer.class);
    }
}

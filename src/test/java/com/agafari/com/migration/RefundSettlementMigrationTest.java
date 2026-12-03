package com.agafari.com.migration;

import com.agafari.com.support.AbstractIntegrationTest;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * AGF SUB-R5-07 (V23.8, PO S-D): the additive refund-settlement migration on a fresh database and on a V23.7 database with
 * ledger rows, and its refusal of REFUND rows it can't link to a charge. All data is SYNTHETIC.
 */
class RefundSettlementMigrationTest extends AbstractIntegrationTest {

    private static final String DEV = "v238_dev";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private DataSource dataSource;

    @BeforeEach
    @AfterEach
    void dropSchema() {
        jdbc.execute("drop schema if exists " + DEV + " cascade");
    }

    private Flyway flyway(String target) {
        return Flyway.configure().dataSource(dataSource).schemas(DEV).locations("classpath:db/migration").baselineOnMigrate(true).baselineVersion("1")
                .target(MigrationVersion.fromVersion(target)).load();
    }

    private void atV23_7() throws Exception {
        jdbc.execute("create schema " + DEV);
        String ddl = new ClassPathResource("db/legacy/ddl-auto-schema.sql").getContentAsString(StandardCharsets.UTF_8);
        try (Connection c = dataSource.getConnection()) {
            c.createStatement().execute("set search_path to " + DEV);
            for (String statement : ddl.split(";")) {
                String sql = statement.lines().filter(l -> !l.strip().startsWith("--")).reduce("", (a, b) -> a + "\n" + b).strip();
                if (!sql.isEmpty()) c.createStatement().execute(sql);
            }
            c.createStatement().execute("set search_path to public");
        }
        flyway("23.7").migrate();
        String d = DEV + ".";
        jdbc.update("insert into " + d + "users (id, email, full_name, password_hash, role, status, \"createdAt\", \"updatedAt\") values ('u1', 'u1@example.test', 'x', 'x', 'VENUE', 'ACTIVE', now(), now())");
        jdbc.update("insert into " + d + "business (id, owner_user_id, name, business_phone, street_address, city, state, zipcode, custom_subdomain, currency, open24_7, \"createdAt\", \"updatedAt\") values ('b1', 'u1', 'B', '1', 'r', 'c', 's', '', 's1', 'ETB', true, now(), now())");
    }

    private void devPayment(String id, String kind) {
        jdbc.update("insert into " + DEV + ".payment (id, business_id, provider, provider_payment_ref, amount_minor, currency, kind, status, occurred_at, verified_at, verification) "
                + "values (?, 'b1', 'P1', ?, 1000, 'ETB', ?, 'SUCCEEDED', now(), now(), 'SIGNED_WEBHOOK+API_FETCH')", id, "ref_" + id, kind);
    }

    private List<Map<String, Object>> payments() {
        return jdbc.queryForList("select id, business_id, provider, provider_payment_ref, amount_minor, currency, kind, status, verification from " + DEV + ".payment order by id");
    }

    private List<String> history() {
        return jdbc.queryForList("select version from " + DEV + ".flyway_schema_history where version is not null and success order by installed_rank", String.class);
    }

    private int column() {
        return jdbc.queryForObject("select count(*) from information_schema.columns where table_schema = ? and table_name = 'payment' and column_name = 'refund_of_payment_id'",
                Integer.class, DEV);
    }

    @Test
    void theFreshTestDatabaseHasTheLinkTheCeilingAndTheSettlementGuard() {
        assertThat(jdbc.queryForObject("select count(*) from information_schema.columns where table_schema = 'public' and table_name = 'payment' and column_name = 'refund_of_payment_id'",
                Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForList("select tgname from pg_trigger where not tgisinternal and tgname in ('payment_refund_guard', 'refund_request_settled_evidence')", String.class))
                .containsExactlyInAnyOrder("payment_refund_guard", "refund_request_settled_evidence");
    }

    @Test
    void aV23_7DatabaseWithChargesUpgradesKeepingEveryRow() throws Exception {
        atV23_7();
        devPayment("p1", "CHARGE");
        devPayment("p2", "CHARGEBACK");
        List<Map<String, Object>> before = payments();

        assertThat(flyway("23.8").migrate().migrationsExecuted).isEqualTo(1);

        assertThat(payments()).isEqualTo(before);
        assertThat(jdbc.queryForObject("select count(*) from " + DEV + ".payment where refund_of_payment_id is null", Integer.class)).isEqualTo(2);
        assertThat(history()).endsWith("23.7", "23.8");
        assertThat(flyway("23.8").migrate().migrationsExecuted).as("repeating it changes nothing").isZero();
        flyway("23.8").validate();
    }

    @Test
    void theMigrationRefusesARefundRowItCantLinkAndChangesNothing() throws Exception {
        atV23_7();
        devPayment("p1", "CHARGE");
        devPayment("p2", "REFUND");
        List<Map<String, Object>> before = payments();

        assertThatThrownBy(() -> flyway("23.8").migrate()).hasMessageContaining("V23.8 refused: REFUND ledger rows exist without a link to the charge they refund");

        assertThat(payments()).isEqualTo(before);
        assertThat(history()).endsWith("23.7").doesNotContain("23.8");
        assertThat(column()).isZero();
    }
}

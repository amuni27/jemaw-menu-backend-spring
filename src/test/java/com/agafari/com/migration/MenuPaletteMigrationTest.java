package com.agafari.com.migration;

import com.agafari.com.support.AbstractIntegrationTest;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * AGF-S2-41: V24 adds business_menu_palette (one optional row per restaurant; no row means Agafari Classic, deleted with
 * the restaurant). An existing V23.8 database keeps every table, column and row it had.
 */
class MenuPaletteMigrationTest extends AbstractIntegrationTest {

    private static final String DEV = "palette_dev";

    @Autowired private DataSource dataSource;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void v238DatabaseWithARestaurant() {
        jdbc.execute("drop schema if exists " + DEV + " cascade");
        flyway("23.8").migrate();
        jdbc.update("insert into " + DEV + ".users (id, email, full_name, password_hash, role, status, \"createdAt\", \"updatedAt\") "
                + "values ('u1', 'dev@test.local', 'Dev', 'x', 'VENUE', 'ACTIVE', now(), now())");
        jdbc.update("insert into " + DEV + ".business (id, owner_user_id, name, business_phone, street_address, city, state, zipcode, "
                + "custom_subdomain, currency, open24_7, \"createdAt\", \"updatedAt\") values ('b1', 'u1', 'Dev Cafe', '+251911', "
                + "'Bole Road 1', 'Addis Ababa', 'AA', '', 'dev', 'ETB', true, now(), now())");
    }

    @AfterEach
    void dropSchema() {
        jdbc.execute("drop schema if exists " + DEV + " cascade");
    }

    private Flyway flyway(String target) {
        return Flyway.configure().dataSource(dataSource).schemas(DEV).locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion(target)).load();
    }

    /** Every table's columns and rows, except Flyway's history and the new table. */
    private Map<String, Object> contents() {
        Map<String, Object> result = new TreeMap<>();
        for (String table : jdbc.queryForList("select table_name from information_schema.tables where table_schema = ? and table_type = 'BASE TABLE' "
                + "and table_name not in ('flyway_schema_history', 'business_menu_palette')", String.class, DEV)) {
            result.put(table + " columns", jdbc.queryForList("select column_name, data_type, is_nullable, column_default, character_maximum_length "
                    + "from information_schema.columns where table_schema = ? and table_name = ? order by ordinal_position", DEV, table));
            result.put(table + " rows", jdbc.queryForObject("select coalesce(md5(string_agg(t::text, '|' order by t::text)), '-') from " + DEV + ".\"" + table + "\" t", String.class));
        }
        return result;
    }

    private void insert(String business, String palette) {
        jdbc.update("insert into " + DEV + ".business_menu_palette (business_id, palette, row_version, updated_at, updated_by) values (?, ?, 0, now(), 'u1')", business, palette);
    }

    @Test
    void anExistingDatabaseGetsOnlyTheEmptyTable() {
        Map<String, Object> before = contents();
        assertThat(flyway("24").migrate().migrationsExecuted).isEqualTo(1);
        assertThat(contents()).isEqualTo(before);
        assertThat(jdbc.queryForObject("select count(*) from " + DEV + ".business_menu_palette", Integer.class)).isZero();
        assertThat(flyway("24").migrate().migrationsExecuted).as("repeating it changes nothing").isZero();
        flyway("24").validate();
    }

    @Test
    void freshAndUpgradedDatabasesHaveTheSameTable() {
        flyway("24").migrate();
        String columns = "select column_name, data_type, is_nullable, column_default, character_maximum_length from information_schema.columns "
                + "where table_schema = ? and table_name = 'business_menu_palette' order by ordinal_position";
        assertThat(jdbc.queryForList(columns, DEV)).hasSize(5).isEqualTo(jdbc.queryForList(columns, "public"));
        for (String schema : List.of("public", DEV)) {
            assertThat(jdbc.queryForList("select constraint_name from information_schema.table_constraints where table_schema = ? "
                    + "and table_name = 'business_menu_palette'", String.class, schema)).as(schema)
                    .contains("pk_business_menu_palette", "fk_business_menu_palette_business", "ck_business_menu_palette_name");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"#ffffff", "Coffee House", "coffee_house", "-berbere", "berbere-", "", "red;}"})
    void aColorValueOrMalformedNameIsRefusedByTheDatabase(String palette) {
        flyway("24").migrate();
        assertThatThrownBy(() -> insert("b1", palette)).hasMessageContaining("ck_business_menu_palette_name");
    }

    @Test
    void oneRowPerRestaurantAndItGoesWithTheRestaurant() {
        flyway("24").migrate();
        insert("b1", "coffee-house");
        assertThatThrownBy(() -> insert("b1", "honey")).hasMessageContaining("pk_business_menu_palette");
        assertThatThrownBy(() -> insert("nobody", "honey")).hasMessageContaining("fk_business_menu_palette_business");
        jdbc.update("delete from " + DEV + ".business where id = 'b1'");
        assertThat(jdbc.queryForObject("select count(*) from " + DEV + ".business_menu_palette", Integer.class)).isZero();
    }

    @Test
    void v24OnlyAddsOneTable() throws Exception {
        String sql = new ClassPathResource("db/migration/V24__business_menu_palette.sql").getContentAsString(StandardCharsets.UTF_8)
                .lines().filter(l -> !l.strip().startsWith("--")).reduce("", (a, b) -> a + "\n" + b).toLowerCase();
        assertThat(sql).contains("create table business_menu_palette").doesNotContain("alter ", "drop ", "update ", "insert ", "trigger", "function");
    }
}

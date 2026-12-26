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
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** AGF-S2-62: V25 adds menu_colors_switch (at most one row; none means off). An existing V24 database keeps everything it had. */
class MenuColorsSwitchMigrationTest extends AbstractIntegrationTest {

    private static final String DEV = "colors_dev";

    @Autowired private DataSource dataSource;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void v24Database() {
        dropSchema();
        flyway("24").migrate();
    }

    @AfterEach
    void dropSchema() {
        jdbc.execute("drop schema if exists " + DEV + " cascade");
    }

    private Flyway flyway(String target) {
        return Flyway.configure().dataSource(dataSource).schemas(DEV).locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion(target)).load();
    }

    private List<String> columns(String schema, String condition) {
        return jdbc.queryForList("select table_name || '.' || column_name || ' ' || data_type || ' ' || is_nullable || ' ' || coalesce(column_default, '-') "
                + "from information_schema.columns where table_schema = ? and table_name <> 'flyway_schema_history' and table_name " + condition
                + " order by table_name, ordinal_position", String.class, schema);
    }

    private void insert(int id) {
        jdbc.update("insert into " + DEV + ".menu_colors_switch (id, enabled, updated_at, updated_by) values (?, true, now(), 'u')", id);
    }

    @Test
    void anExistingDatabaseGetsOnlyTheEmptyTableAndTheSwitchIsOff() {
        List<String> before = columns(DEV, "<> 'menu_colors_switch'");
        assertThat(flyway("25").migrate().migrationsExecuted).isEqualTo(1);
        assertThat(columns(DEV, "<> 'menu_colors_switch'")).isNotEmpty().isEqualTo(before);
        assertThat(columns(DEV, "= 'menu_colors_switch'")).hasSize(5).isEqualTo(columns("public", "= 'menu_colors_switch'"));
        assertThat(jdbc.queryForObject("select count(*) from " + DEV + ".menu_colors_switch", Integer.class)).isZero();
        assertThat(flyway("25").migrate().migrationsExecuted).as("repeating it changes nothing").isZero();
        flyway("25").validate();
    }

    @Test
    void thereIsAtMostOneSwitch() {
        flyway("25").migrate();
        insert(1);
        assertThatThrownBy(() -> insert(1)).hasMessageContaining("pk_menu_colors_switch");
        assertThatThrownBy(() -> insert(2)).hasMessageContaining("ck_menu_colors_switch_single");
    }

    @Test
    void v25OnlyAddsOneTable() throws Exception {
        String sql = new ClassPathResource("db/migration/V25__menu_colors_switch.sql").getContentAsString(StandardCharsets.UTF_8)
                .lines().filter(l -> !l.strip().startsWith("--")).reduce("", (a, b) -> a + "\n" + b).toLowerCase();
        assertThat(sql).contains("create table menu_colors_switch").doesNotContain("alter ", "drop ", "update ", "insert ", "trigger", "function");
    }
}

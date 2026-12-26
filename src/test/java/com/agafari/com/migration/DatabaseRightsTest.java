package com.agafari.com.migration;

import com.agafari.com.config.DatabaseRights;
import com.agafari.com.support.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** AGF-S2-70: every table has a decision about the application user's rights, and tables that never change are strict. */
class DatabaseRightsTest extends AbstractIntegrationTest {

    @Autowired private JdbcTemplate jdbc;

    @Test
    void everyTableHasADecision() { // AC10
        assertThat(DatabaseRights.BY_TABLE.keySet()).as("add a new table to DatabaseRights")
                .containsExactlyInAnyOrderElementsOf(jdbc.queryForList("select table_name from information_schema.tables where table_schema = current_schema()", String.class));
    }

    @Test
    void tablesThatNeverChangeCannotBeChanged() {
        Map<String, String> strict = DatabaseRights.BY_TABLE.entrySet().stream().filter(e -> e.getValue().privileges().size() < 4)
                .collect(Collectors.toMap(Map.Entry::getKey, e -> String.join(",", e.getValue().privileges())
                        + (e.getValue().lockColumn() == null ? "" : " lock " + e.getValue().lockColumn())));
        assertThat(strict).isEqualTo(Map.of("flyway_schema_history", "SELECT", "subscription_plan", "SELECT lock code",
                "admin_audit_event", "SELECT,INSERT", "monetization_config", "SELECT,INSERT", "plan_price", "SELECT,INSERT",
                "payment", "SELECT,INSERT lock id", "owner_activity_event", "SELECT,INSERT,DELETE"));
    }
}

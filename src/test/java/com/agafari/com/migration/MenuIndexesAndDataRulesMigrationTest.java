package com.agafari.com.migration;

import com.agafari.com.support.AbstractIntegrationTest;
import com.agafari.com.support.TestDataFactory.Tenant;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** AGF-S2-64: V26 adds indexes and data rules only. Valid data stays as it is; a database that breaks a rule is refused whole. */
class MenuIndexesAndDataRulesMigrationTest extends AbstractIntegrationTest {

    private static final String DEV = "rules_dev";

    @Autowired private DataSource dataSource;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;

    @BeforeEach
    @AfterEach
    void dropSchema() {
        jdbc.execute("drop schema if exists " + DEV + " cascade");
    }

    // ---- upgrading a V25 database

    private Flyway flyway(String target) {
        return Flyway.configure().dataSource(dataSource).schemas(DEV).locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion(target)).load();
    }

    private void v25DatabaseWithARestaurant() {
        flyway("25").migrate();
        String now = "now(), now()";
        for (String sql : List.of(
                "insert into %s.users (id, email, full_name, password_hash, role, status, \"createdAt\", \"updatedAt\") values ('u', 'dev@test.agafari.local', 'Dev', 'hash', 'VENUE', 'ACTIVE', " + now + ")",
                "insert into %s.business (id, owner_user_id, name, business_phone, street_address, city, state, zipcode, currency, custom_subdomain, open24_7, \"createdAt\", \"updatedAt\") "
                        + "values ('b', 'u', 'Dev', '+251911000000', '', '', '', '', 'GBP', 'dev', false, " + now + ")",
                "insert into %s.menu (id, business_id, menu_type_id, name, visibility, is_active, \"createdAt\", \"updatedAt\") select 'm', 'b', min(id), 'Lunch', 'PUBLIC', true, " + now + " from %<s.menu_type",
                "insert into %s.category (id, menu_id, name, sort_order, is_active, \"createdAt\", \"updatedAt\") values ('c', 'm', 'Mains', 0, true, " + now + ")",
                "insert into %s.menu_item (id, menu_id, category_id, name, price, sort_order, is_featured, status, allergens, tags, \"createdAt\", \"updatedAt\") "
                        + "values ('i', 'm', 'c', 'Shiro', 0, 0, false, 'AVAILABLE', '[]', '[]', " + now + ")",
                "insert into %s.admin_audit_event (id, occurred_at, actor_label, action, target_id, outcome) values ('a', now(), 'system', 'TEST', 'b', 'SUCCESS')")) {
            jdbc.execute(String.format(sql, DEV));
        }
        hours(DEV, "b", "MONDAY");
        hours(DEV, "b", "TUESDAY");
    }

    private void hours(String schema, String business, String day) {
        jdbc.update("insert into " + schema + ".business_hours (id, business_id, day_of_week, is_open, \"createdAt\", \"updatedAt\") values (?, ?, ?, false, now(), now())",
                UUID.randomUUID().toString(), business, day);
    }

    /** Every row of every table as text. */
    private Map<String, List<String>> rows() {
        Map<String, List<String>> all = new TreeMap<>();
        for (String table : jdbc.queryForList("select table_name from information_schema.tables where table_schema = ? and table_name <> 'flyway_schema_history'", String.class, DEV)) {
            all.put(table, jdbc.queryForList("select t::text from " + DEV + "." + table + " t order by 1", String.class));
        }
        return all;
    }

    private List<String> columns() {
        return jdbc.queryForList("select table_name || '.' || column_name || ' ' || data_type || ' ' || is_nullable from information_schema.columns "
                + "where table_schema = ? and table_name <> 'flyway_schema_history' order by 1", String.class, DEV);
    }

    /** Definitions of all indexes and rules, without the schema name. */
    private List<String> indexesAndRules(String schema) {
        return jdbc.queryForList("select replace(d, ? || '.', '') from (select indexdef d from pg_indexes where schemaname = ? and tablename <> 'flyway_schema_history' "
                + "union all select c.conname || ' ' || pg_get_constraintdef(c.oid) from pg_constraint c join pg_namespace n on n.oid = c.connamespace "
                + "where n.nspname = ? and c.conrelid::regclass::text not like '%flyway_schema_history') x order by 1", String.class, schema, schema, schema);
    }

    @Test
    void validDataStaysExactlyAsItIs() {
        v25DatabaseWithARestaurant();
        Map<String, List<String>> before = rows();
        List<String> columnsBefore = columns(), rulesBefore = indexesAndRules(DEV);

        assertThat(flyway("26").migrate().migrationsExecuted).isEqualTo(1);

        assertThat(rows()).isEqualTo(before);
        assertThat(before.get("menu_item")).hasSize(1);
        assertThat(columns()).isEqualTo(columnsBefore);
        assertThat(indexesAndRules(DEV)).as("nothing is removed").containsAll(rulesBefore);
        assertThat(flyway("26").migrate().migrationsExecuted).as("repeating it changes nothing").isZero();
        flyway("26").validate();
    }

    @Test
    void aDayStoredTwiceStopsTheMigrationAndNothingOfItRemains() {
        v25DatabaseWithARestaurant();
        hours(DEV, "b", "MONDAY");
        Map<String, List<String>> before = rows();
        List<String> rulesBefore = indexesAndRules(DEV);

        assertThatThrownBy(() -> flyway("26").migrate()).hasMessageContaining("uk_business_hours_business_day");

        assertThat(rows()).isEqualTo(before);
        assertThat(indexesAndRules(DEV)).isEqualTo(rulesBefore);
        assertThat(flyway("26").info().current().getVersion().getVersion()).isEqualTo("25");
    }

    // ---- the application's own database

    @Test
    void theIndexesExist() {
        assertThat(jdbc.queryForList("select replace(indexdef, 'public.', '') from pg_indexes where schemaname = 'public'", String.class)).contains(
                "CREATE INDEX ix_menu_business ON menu USING btree (business_id)",
                "CREATE INDEX ix_category_menu ON category USING btree (menu_id, sort_order)",
                "CREATE INDEX ix_menu_item_category ON menu_item USING btree (category_id, sort_order)",
                "CREATE INDEX ix_menu_item_menu ON menu_item USING btree (menu_id)",
                "CREATE UNIQUE INDEX uk_business_hours_business_day ON business_hours USING btree (business_id, day_of_week)",
                "CREATE INDEX ix_admin_audit_event_target ON admin_audit_event USING btree (target_id, action, occurred_at DESC)");
    }

    @Test
    void aRestaurantHasEachDayOnce() {
        Tenant alpha = data.tenant("alpha"), beta = data.tenant("beta");
        hours("public", alpha.businessId(), "MONDAY");
        hours("public", alpha.businessId(), "TUESDAY");
        hours("public", beta.businessId(), "MONDAY");
        assertThatThrownBy(() -> hours("public", alpha.businessId(), "MONDAY")).isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("uk_business_hours_business_day");
    }

    @Test
    void aDishPriceIsNeverNegative() {
        Tenant owner = data.tenant("alpha");
        jdbc.update("insert into menu (id, business_id, menu_type_id, name, visibility, is_active, \"createdAt\", \"updatedAt\") select 'm', ?, min(id), 'Lunch', 'PUBLIC', true, now(), now() from menu_type", owner.businessId());
        jdbc.update("insert into category (id, menu_id, name, sort_order, is_active, \"createdAt\", \"updatedAt\") values ('c', 'm', 'Mains', 0, true, now(), now())");
        jdbc.update("insert into menu_item (id, menu_id, category_id, name, price, sort_order, is_featured, status, allergens, tags, \"createdAt\", \"updatedAt\") "
                + "values ('i', 'm', 'c', 'Shiro', 10, 0, false, 'AVAILABLE', '[]', '[]', now(), now())");
        assertThat(jdbc.update("update menu_item set price = 0")).isEqualTo(1);
        assertThatThrownBy(() -> jdbc.update("update menu_item set price = -0.01")).isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_menu_item_price");
    }

    private String subscription(Tenant t) {
        String id = UUID.randomUUID().toString();
        jdbc.update("insert into business_subscription (id, business_id, plan_code, status, config_version, source, created_at, created_by_user_id, updated_at, updated_by_user_id, row_version) "
                + "values (?, ?, 'MODEL_4', 'ACTIVE', 1, 'MANUAL', now(), 'admin', now(), 'admin', 0)", id, t.businessId());
        return id;
    }

    private void end(String id, String successor) {
        jdbc.update("update business_subscription set status = 'EXPIRED', ended_at = now(), ended_reason = 'CHANGED', replaced_by_id = ? where id = ?", successor, id);
    }

    private Tenant ownerWithConfiguration() {
        jdbc.update("insert into monetization_config (version, setting, model_2_enabled, model_3_enabled, model_4_enabled, effective_from, created_at, created_by_user_id) "
                + "values (1, 'SETTING_2', true, true, true, now(), now(), ?)", data.admin("rules").getId());
        return data.tenant("alpha");
    }

    @Test
    void aScheduledChangeNamesAnExistingPrice() {
        Tenant owner = ownerWithConfiguration();
        String sub = subscription(owner);
        assertThatThrownBy(() -> jdbc.update("insert into scheduled_change (id, business_id, from_subscription_id, kind, target_plan_code, target_price_id, effective_at, status) "
                + "values ('s', ?, ?, 'DOWNGRADE', 'MODEL_3', 'no-such-price', now(), 'PENDING')", owner.businessId(), sub))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("fk_scheduled_change_target_price");
    }

    @Test
    void theNextSubscriptionMayBeSavedLaterInTheSameTransactionButMustExistAtItsEnd() {
        Tenant owner = ownerWithConfiguration();
        String first = subscription(owner);
        TransactionTemplate tx = new TransactionTemplate(transactions);

        assertThatThrownBy(() -> tx.executeWithoutResult(s -> end(first, "no-such-subscription"))).rootCause()
                .hasMessageContaining("fk_business_subscription_replaced_by");
        assertThat(jdbc.queryForObject("select status from business_subscription where id = ?", String.class, first)).isEqualTo("ACTIVE");

        // the order every plan replacement uses: the old row names its successor before that row is saved
        assertThatCode(() -> tx.executeWithoutResult(s -> {
            String next = UUID.randomUUID().toString();
            end(first, next);
            jdbc.update("insert into business_subscription (id, business_id, plan_code, status, config_version, source, created_at, created_by_user_id, updated_at, updated_by_user_id, row_version) "
                    + "values (?, ?, 'MODEL_2', 'ACTIVE', 1, 'OWNER', now(), 'owner', now(), 'owner', 0)", next, owner.businessId());
        })).doesNotThrowAnyException();
        assertThat(jdbc.queryForObject("select count(*) from business_subscription o join business_subscription n on n.id = o.replaced_by_id where o.id = ?", Integer.class, first)).isEqualTo(1);
    }
}

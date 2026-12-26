package com.agafari.com.config;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * AGF-S2-70: what the application's database user may do in each table. A new table needs a line here
 * (DatabaseRightsTest names a missing one).
 *
 * @param privileges the table privileges; never TRUNCATE, TRIGGER or REFERENCES
 * @param lockColumn a key column with an update right, only because {@code select ... for update/share} needs one; the
 *                   table's own trigger still refuses the change. Null when the code never locks these rows
 */
public record DatabaseRights(List<String> privileges, String lockColumn) {

    public static final String HISTORY = "flyway_schema_history";

    private static final DatabaseRights ALL = new DatabaseRights(List.of("SELECT", "INSERT", "UPDATE", "DELETE"), null);
    private static final DatabaseRights READ = new DatabaseRights(List.of("SELECT"), null);
    private static final DatabaseRights ADD = new DatabaseRights(List.of("SELECT", "INSERT"), null);

    public static final Map<String, DatabaseRights> BY_TABLE = byTable();

    private static Map<String, DatabaseRights> byTable() {
        Map<String, DatabaseRights> rights = new LinkedHashMap<>();
        // Rows that never change
        rights.put(HISTORY, READ);
        rights.put("subscription_plan", new DatabaseRights(READ.privileges(), "code"));
        rights.put("admin_audit_event", ADD);
        rights.put("monetization_config", ADD);
        rights.put("plan_price", ADD);
        rights.put("payment", new DatabaseRights(ADD.privileges(), "id"));
        rights.put("owner_activity_event", new DatabaseRights(List.of("SELECT", "INSERT", "DELETE"), null)); // deleted after 12 months
        // Daily work
        for (String table : List.of("users", "business", "business_hours", "business_menu_palette", "menu", "menu_type", "category", "menu_item",
                "special", "category_special", "menu_view_daily", "menu_colors_switch", "admin_two_step", "admin_backup_code",
                "business_subscription", "plan_request", "trial_intent", "scheduled_change", "agafari_ad", "ad_impression_daily", "restaurant_ad",
                "job", "notification", "billing_account", "checkout_session", "provider_event", "billing_invoice", "subscription_period",
                "refund_request", "billing_exception", "market_calendar_day", "market_calendar_year"))
            rights.put(table, ALL);
        return Map.copyOf(rights);
    }
}

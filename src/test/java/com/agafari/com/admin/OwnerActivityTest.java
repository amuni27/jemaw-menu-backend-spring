package com.agafari.com.admin;

import com.agafari.com.jpa.entity.Category;
import com.agafari.com.jpa.entity.Menu;
import com.agafari.com.jpa.entity.MenuItem;
import com.agafari.com.security.PasswordResetTokens;
import com.agafari.com.service.OwnerActivityCleanup;
import com.agafari.com.support.AbstractIntegrationTest;
import com.agafari.com.support.TestDataFactory;
import com.agafari.com.support.TestDataFactory.Tenant;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGF-S2-67: sign-in security, prices, publishing and deletes of an owner are recorded with their old and new values,
 * together with the change itself; entries can't be edited, are deleted after 12 months, and only Super Admins read them.
 */
@ExtendWith(OutputCaptureExtension.class)
class OwnerActivityTest extends AbstractIntegrationTest {

    private static final String NEW_PASSWORD = "N3w-Secure-Pass!";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private PasswordResetTokens tokens;
    @Autowired private OwnerActivityCleanup cleanup;

    private Tenant owner;
    private String email;

    @BeforeEach
    void setUp() {
        owner = data.tenant("history");
        email = owner.owner().getEmail();
    }

    // ---- helpers

    private MvcResult send(HttpMethod method, String path, String json) throws Exception {
        return send(method, path, json, data.bearer(owner));
    }

    private MvcResult send(HttpMethod method, String path, String json, String bearer) throws Exception {
        var request = request(method, path).contentType(MediaType.APPLICATION_JSON).content(json == null ? "" : json);
        if (bearer != null) request.header("Authorization", bearer);
        return mockMvc.perform(request).andReturn();
    }

    private String ok(HttpMethod method, String path, String json) throws Exception {
        MvcResult result = send(method, path, json);
        assertThat(result.getResponse().getStatus()).as(path + " " + result.getResponse().getContentAsString()).isBetween(200, 299);
        return result.getResponse().getContentAsString();
    }

    private MvcResult login(String address, String password) throws Exception {
        return send(HttpMethod.POST, "/api/auth/login", "{\"email\":\"" + address + "\",\"password\":\"" + password + "\"}", null);
    }

    /** "ACTION name old->new", oldest first. */
    private List<String> history() {
        return jdbc.queryForList("select action || ' ' || coalesce(target_name, '-') || ' ' || coalesce(old_value, '-') || '->' || coalesce(new_value, '-') "
                + "from owner_activity_event order by occurred_at", String.class);
    }

    /** Runs a step while no entry can be saved. */
    private void whileHistoryIsBroken(org.junit.jupiter.api.function.Executable step) throws Exception {
        jdbc.execute("alter table owner_activity_event add constraint broken_for_test check (false) not valid");
        try {
            step.execute();
        } catch (Exception | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        } finally {
            jdbc.execute("alter table owner_activity_event drop constraint broken_for_test");
        }
    }

    private void entry(String id, String business, String age) {
        jdbc.update("insert into owner_activity_event (id, occurred_at, business_id, actor_user_id, actor_label, action, target_name) "
                + "values (?, now() - cast(? as interval), ?, 'u', 'h***@test', 'DISH_DELETED', ?)", UUID.randomUUID().toString(), age, business, id);
    }

    private MenuItem dish(String name) {
        return data.item(data.category(data.menu(owner, "Lunch"), "Mains"), name);
    }

    // ---- prices

    @Test
    void aPriceChangeKeepsTheOldAndNewPriceAndAnythingElseAddsNothing() throws Exception {
        MenuItem dish = dish("Shiro"); // 10.00
        ok(HttpMethod.PATCH, "/api/items/" + dish.getId(), "{\"price\":9.5}"); // AC1
        ok(HttpMethod.PATCH, "/api/items/" + dish.getId(), "{\"price\":9.50,\"description\":\"With injera\"}"); // AC2
        ok(HttpMethod.PATCH, "/api/items/" + dish.getId(), "{\"name\":\"Shiro wot\"}");
        ok(HttpMethod.PUT, "/api/items/" + dish.getId() + "/status", "{\"status\":\"OUT_OF_STOCK\"}");
        assertThat(send(HttpMethod.PATCH, "/api/items/" + dish.getId(), "{\"price\":1,\"imageUrl\":\"x\"}").getResponse().getStatus()).isEqualTo(400);

        assertThat(history()).containsExactly("DISH_PRICE_CHANGED Shiro 10.00->9.50");
        Map<String, Object> row = jdbc.queryForMap("select * from owner_activity_event");
        assertThat(row).containsEntry("business_id", owner.businessId()).containsEntry("actor_user_id", owner.owner().getId())
                .containsEntry("actor_label", "h***@test.agafari.local").containsEntry("target_type", "DISH").containsEntry("target_id", dish.getId());
        assertThat(row.get("occurred_at")).isNotNull();
    }

    @Test
    void specialPricesAndCategoryDiscountsAreRecordedToo() throws Exception {
        MenuItem dish = dish("Tibs");
        MenuItem other = data.item(dish.getCategory(), "Kitfo");
        String special = JsonPath.read(ok(HttpMethod.POST, "/api/specials", "{\"menuItemId\":\"" + dish.getId() + "\",\"specialPrice\":8}"), "$.id");
        ok(HttpMethod.PATCH, "/api/specials/" + special, "{\"specialPrice\":8.00,\"paused\":true}"); // same price
        ok(HttpMethod.PATCH, "/api/specials/" + special, "{\"specialPrice\":7.5}");
        ok(HttpMethod.PATCH, "/api/specials/" + special, "{\"menuItemId\":\"" + other.getId() + "\"}"); // moves to another dish
        ok(HttpMethod.DELETE, "/api/specials/" + special, null);
        String discount = JsonPath.read(ok(HttpMethod.POST, "/api/category-specials",
                "{\"categoryId\":\"" + dish.getCategory().getId() + "\",\"discountPercent\":20}"), "$.id");
        ok(HttpMethod.PATCH, "/api/category-specials/" + discount, "{\"discountPercent\":20,\"paused\":true}");
        ok(HttpMethod.PATCH, "/api/category-specials/" + discount, "{\"discountPercent\":25}");
        ok(HttpMethod.DELETE, "/api/category-specials/" + discount, null);

        assertThat(history()).containsExactly(
                "SPECIAL_PRICE_CHANGED Tibs -->8.00", "SPECIAL_PRICE_CHANGED Tibs 8.00->7.50",
                "SPECIAL_PRICE_CHANGED Tibs 7.50->-", "SPECIAL_PRICE_CHANGED Kitfo -->7.50", "SPECIAL_DELETED Kitfo 7.50->-",
                "CATEGORY_DISCOUNT_CHANGED Mains -->20%", "CATEGORY_DISCOUNT_CHANGED Mains 20%->25%", "CATEGORY_DISCOUNT_DELETED Mains 25%->-");
    }

    @Test
    void aPriceIsNotChangedWhenItsEntryCannotBeSaved() throws Exception { // AC8
        MenuItem dish = dish("Shiro");
        whileHistoryIsBroken(() -> assertThat(send(HttpMethod.PATCH, "/api/items/" + dish.getId(), "{\"price\":9.5}").getResponse().getStatus())
                .isGreaterThanOrEqualTo(400));
        assertThat(jdbc.queryForObject("select price::text from menu_item where id = ?", String.class, dish.getId())).isEqualTo("10.00");
        assertThat(history()).isEmpty();
    }

    // ---- publishing and deletes

    @Test
    void publishingAndUnpublishingAreRecordedOnceEach() throws Exception { // AC3
        String menu = JsonPath.read(ok(HttpMethod.POST, "/api/menus", "{\"name\":\"Dinner\",\"menuTypeId\":\"mt-lunch\"}"), "$.id");
        ok(HttpMethod.PATCH, "/api/menus/" + menu, "{\"isActive\":true}");
        ok(HttpMethod.PATCH, "/api/menus/" + menu, "{\"isActive\":true,\"description\":\"Evenings\"}");
        ok(HttpMethod.PATCH, "/api/menus/" + menu, "{\"isActive\":false}");
        assertThat(history()).containsExactly("MENU_PUBLISHED Dinner -->-", "MENU_UNPUBLISHED Dinner -->-");

        ok(HttpMethod.POST, "/api/menus", "{\"name\":\"Brunch\",\"menuTypeId\":\"mt-lunch\",\"isActive\":true}");
        assertThat(history()).hasSize(3).last().isEqualTo("MENU_PUBLISHED Brunch -->-");
    }

    @Test
    void deletesKeepTheNameOfWhatIsGone() throws Exception { // AC4, AC5
        Menu menu = data.menu(owner, "Lunch");
        Category mains = data.category(menu, "Mains"), empty = data.category(menu, "Drinks");
        MenuItem first = data.item(mains, "Shiro");
        data.item(mains, "Tibs");
        data.item(mains, "Kitfo");
        ok(HttpMethod.DELETE, "/api/items/" + first.getId(), null);
        ok(HttpMethod.DELETE, "/api/categories/" + empty.getId(), null);
        assertThat(send(HttpMethod.DELETE, "/api/categories/" + mains.getId(), null).getResponse().getStatus()).as("has dishes").isEqualTo(400);
        ok(HttpMethod.DELETE, "/api/menus/" + menu.getId(), null);

        assertThat(history()).containsExactly("DISH_DELETED Shiro 10.00->-", "CATEGORY_DELETED Drinks -->-", "MENU_DELETED Lunch 2->-");
        assertThat(jdbc.queryForObject("select count(*) from menu", Integer.class)).isZero();
    }

    // ---- sign-in security

    @Test
    void signInsAndAccountChangesAreRecordedWithoutSecrets() throws Exception { // AC6
        assertThat(login(email, TestDataFactory.PASSWORD).getResponse().getStatus()).isEqualTo(200);
        assertThat(login(email, "Wrong-Passw0rd!").getResponse().getStatus()).isEqualTo(400);
        ok(HttpMethod.POST, "/api/auth/change-password", "{\"currentPassword\":\"" + TestDataFactory.PASSWORD + "\",\"newPassword\":\"" + NEW_PASSWORD + "\"}");
        String hash = jdbc.queryForObject("select password_hash from users where id = ?", String.class, owner.owner().getId());
        String token = tokens.issue(owner.owner().getId(), hash), third = "Th1rd-Secure-Pass!";
        String reset = "{\"token\":\"" + token + "\",\"newPassword\":\"" + third + "\"}";
        assertThat(send(HttpMethod.POST, "/api/auth/reset-password", reset, null).getResponse().getStatus()).isEqualTo(200);
        assertThat(send(HttpMethod.POST, "/api/auth/reset-password", reset, null).getResponse().getStatus()).isEqualTo(400);
        ok(HttpMethod.PATCH, "/api/user", "{\"fullName\":\"New Name\",\"phoneNumber\":\"+251922334455\"}");
        ok(HttpMethod.PATCH, "/api/user", "{\"email\":\"new.address@test.agafari.local\",\"currentPassword\":\"" + third + "\"}");

        assertThat(history()).containsExactly("SIGN_IN_SUCCEEDED - -->-", "SIGN_IN_FAILED - -->-", "PASSWORD_CHANGED - -->-", "PASSWORD_RESET - -->-",
                "SIGN_IN_EMAIL_CHANGED - h***@test.agafari.local->n***@test.agafari.local");
        String everything = jdbc.queryForList("select t::text from owner_activity_event t", String.class).toString();
        assertThat(everything).contains(owner.businessId(), owner.owner().getId())
                .doesNotContain(TestDataFactory.PASSWORD, "Wrong-Passw0rd!", NEW_PASSWORD, third, token, email, "new.address", "+251922334455", "127.0.0.1");
        assertThat(jdbc.queryForObject("select count(*) from admin_audit_event", Integer.class)).isZero();
    }

    @Test
    void anUnknownEmailGetsTheSameAnswerAndIsNotRecorded() throws Exception { // AC7
        MvcResult known = login(email, "Wrong-Passw0rd!");
        MvcResult unknown = login("nobody@test.agafari.local", "Wrong-Passw0rd!");
        assertThat(unknown.getResponse().getStatus()).isEqualTo(known.getResponse().getStatus()).isEqualTo(400);
        assertThat((String) JsonPath.read(unknown.getResponse().getContentAsString(), "$.message"))
                .isEqualTo(JsonPath.read(known.getResponse().getContentAsString(), "$.message"));
        assertThat(history()).containsExactly("SIGN_IN_FAILED - -->-"); // the known one
    }

    @Test
    void signInWorksWhenItsEntryCannotBeSaved(CapturedOutput output) throws Exception { // AC9
        whileHistoryIsBroken(() -> {
            assertThat(login(email, TestDataFactory.PASSWORD).getResponse().getStatus()).isEqualTo(200);
            assertThat(login(email, "Wrong-Passw0rd!").getResponse().getStatus()).isEqualTo(400);
        });
        assertThat(history()).isEmpty();
        assertThat(output.getAll()).contains("event=owner_activity.not_recorded action=SIGN_IN_SUCCEEDED", "event=owner_activity.not_recorded action=SIGN_IN_FAILED");
    }

    // ---- keeping and reading

    @Test
    void anEntryCannotBeEditedOrDeletedBeforeItsTime() { // AC10
        entry("recent", owner.businessId(), "11 months");
        entry("old", owner.businessId(), "13 months");
        assertThatThrownBy(() -> jdbc.update("update owner_activity_event set target_name = 'x' where target_name = 'recent'")).hasMessageContaining("can't be changed");
        assertThatThrownBy(() -> jdbc.update("update owner_activity_event set occurred_at = now() - interval '5 years'")).hasMessageContaining("can't be changed");
        assertThatThrownBy(() -> jdbc.update("delete from owner_activity_event")).hasMessageContaining("12 months");
        assertThat(jdbc.queryForObject("select count(*) from owner_activity_event", Integer.class)).isEqualTo(2);
    }

    @Test
    void theCleanupDeletesOnlyEntriesOlderThan12Months() { // AC11
        entry("recent", owner.businessId(), "11 months 29 days");
        entry("old", owner.businessId(), "12 months 1 day");
        entry("older", "another", "3 years");
        cleanup.run();
        cleanup.run();
        assertThat(jdbc.queryForList("select target_name from owner_activity_event", String.class)).containsExactly("recent");
    }

    @Test
    void aSuperAdminReadsOneRestaurantNewestFirstInPagesAndNobodyElseCan() throws Exception { // AC12, AC13
        Tenant other = data.tenant("other");
        entry("first", owner.businessId(), "3 days");
        entry("second", owner.businessId(), "2 days");
        entry("third", owner.businessId(), "1 day");
        entry("not mine", other.businessId(), "1 hour");
        String path = "/api/admin/businesses/" + owner.businessId() + "/activity";
        String admin = data.adminBearer(data.admin("reader"));

        mockMvc.perform(get(path).param("size", "2").header("Authorization", admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(3)).andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].targetName").value("third")).andExpect(jsonPath("$.items[1].targetName").value("second"))
                .andExpect(jsonPath("$.items[0].action").value("DISH_DELETED")).andExpect(jsonPath("$.items[0].actorLabel").value("h***@test"));
        mockMvc.perform(get(path).param("size", "2").param("page", "1").header("Authorization", admin))
                .andExpect(jsonPath("$.items.length()").value(1)).andExpect(jsonPath("$.items[0].targetName").value("first"));
        mockMvc.perform(get(path).param("size", "101").header("Authorization", admin)).andExpect(status().isBadRequest());

        mockMvc.perform(get(path)).andExpect(status().isUnauthorized());
        mockMvc.perform(get(path).header("Authorization", data.bearer(owner))).andExpect(status().isForbidden());
    }

    /** AGF-S2-68: the tabs of the portal's owner history page. */
    @Test
    void aGroupNarrowsTheHistoryAndEveryActionIsInExactlyOne() throws Exception { // S2-68 AC5, AC12, AC13
        Map<String, List<String>> groups = Map.of(
                "account", List.of("SIGN_IN_SUCCEEDED", "SIGN_IN_FAILED", "SIGN_IN_EMAIL_CHANGED", "PASSWORD_CHANGED", "PASSWORD_RESET"),
                "prices", List.of("DISH_PRICE_CHANGED", "SPECIAL_PRICE_CHANGED", "CATEGORY_DISCOUNT_CHANGED"),
                "publishing", List.of("MENU_PUBLISHED", "MENU_UNPUBLISHED"),
                "deletes", List.of("MENU_DELETED", "CATEGORY_DELETED", "DISH_DELETED", "SPECIAL_DELETED", "CATEGORY_DISCOUNT_DELETED"));
        Tenant other = data.tenant("other");
        groups.values().forEach(actions -> actions.forEach(action -> {
            action(action, owner.businessId());
            action(action, other.businessId());
        }));
        String path = "/api/admin/businesses/" + owner.businessId() + "/activity";
        String admin = data.adminBearer(data.admin("reader"));

        for (var group : groups.entrySet()) {
            String json = mockMvc.perform(get(path).param("group", group.getKey()).header("Authorization", admin)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.total").value(group.getValue().size())).andReturn().getResponse().getContentAsString();
            assertThat(JsonPath.<List<String>>read(json, "$.items[*].action")).containsExactlyInAnyOrderElementsOf(group.getValue());
            mockMvc.perform(get(path).param("group", group.getKey())).andExpect(status().isUnauthorized());
            mockMvc.perform(get(path).param("group", group.getKey()).header("Authorization", data.bearer(owner))).andExpect(status().isForbidden());
        }
        mockMvc.perform(get(path).header("Authorization", admin)).andExpect(jsonPath("$.total").value(15)); // as before
        mockMvc.perform(get(path).param("group", "deletes").param("size", "2").param("page", "2").header("Authorization", admin))
                .andExpect(jsonPath("$.total").value(5)).andExpect(jsonPath("$.items.length()").value(1));
        for (String unknown : List.of("everything", "PRICES", "")) {
            mockMvc.perform(get(path).param("group", unknown).header("Authorization", admin)).andExpect(status().isBadRequest());
        }
    }

    private void action(String action, String business) {
        jdbc.update("insert into owner_activity_event (id, occurred_at, business_id, actor_user_id, actor_label, action) values (?, now(), ?, 'u', 'h***@test', ?)",
                UUID.randomUUID().toString(), business, action);
    }
}

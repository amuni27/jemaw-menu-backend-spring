package com.agafari.com.palette;

import com.agafari.com.jpa.entity.User;
import com.agafari.com.jpa.repository.MenuColorsSwitchRepository;
import com.agafari.com.security.AdminAuditService;
import com.agafari.com.service.MenuColorsSwitchService;
import com.agafari.com.support.AbstractIntegrationTest;
import com.agafari.com.support.TestDataFactory.Tenant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.ResultActions;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** AGF-S2-62: the Super Admin turns menu colors on or off for all restaurants; the server setting stays a release lock. */
class MenuColorsSwitchTest extends AbstractIntegrationTest {

    private static final String PATH = "/api/admin/menu-colors";

    @Autowired private MenuColorsSwitchService colors;
    @MockitoSpyBean private MenuColorsSwitchRepository repository;
    @MockitoSpyBean private AdminAuditService audit;
    @Autowired private JdbcTemplate jdbc;

    private User adminUser;
    private String admin;
    private Tenant owner;

    @BeforeEach
    void released() {
        colors.setReleased(true);
        adminUser = data.admin("colors");
        admin = data.adminBearer(adminUser);
        owner = data.tenant("alpha");
        data.item(data.category(data.menu(owner, "Guest Menu"), "Mains"), "Doro Wat");
    }

    @AfterEach
    void locked() {
        colors.setReleased(false);
        reset(repository, audit);
    }

    private ResultActions read() throws Exception {
        return mockMvc.perform(get(PATH).header("Authorization", admin));
    }

    private ResultActions turn(String body) throws Exception {
        return mockMvc.perform(put(PATH).header("Authorization", admin).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions turn(boolean on, Long version) throws Exception {
        return turn("{\"enabled\":" + on + ",\"rowVersion\":" + version + "}");
    }

    private ResultActions publish(String palette, Long version) throws Exception {
        return mockMvc.perform(put("/api/business/{id}/menu-palette", owner.businessId()).header("Authorization", data.bearer(owner))
                .contentType(MediaType.APPLICATION_JSON).content("{\"palette\":\"" + palette + "\",\"rowVersion\":" + version + "}"));
    }

    private ResultActions guest() throws Exception {
        return mockMvc.perform(get("/venue/{id}/menu", owner.businessId())).andExpect(status().isOk());
    }

    private List<String> saved() {
        return jdbc.queryForList("select enabled || ':' || row_version from menu_colors_switch", String.class);
    }

    private List<String> audited() {
        return jdbc.queryForList("select action || '/' || outcome || '/' || actor_user_id || '/' || detail from admin_audit_event "
                + "where action like 'MENU_COLORS%' order by occurred_at", String.class);
    }

    @Test
    void itStartsOffAndReadingSavesNothing() throws Exception {
        read().andExpect(status().isOk()).andExpect(jsonPath("$.released").value(true)).andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.rowVersion").doesNotExist()).andExpect(jsonPath("$.changedAt").doesNotExist())
                .andExpect(jsonPath("$.changedBy").doesNotExist()).andExpect(jsonPath("$.restaurantsWithColors").value(0));
        assertThat(saved()).isEmpty();
        publish("honey", null).andExpect(status().isConflict());
    }

    @Test
    void turningItOnWorksAtOnceAndTurningItOffKeepsTheChoices() throws Exception {
        turn(true, null).andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(true)).andExpect(jsonPath("$.rowVersion").value(0))
                .andExpect(jsonPath("$.changedAt").isNotEmpty()).andExpect(jsonPath("$.changedBy").value("c***@admin.agafari.local"));
        publish("honey", null).andExpect(status().isOk());
        guest().andExpect(jsonPath("$.business.menuPalette").value("honey"));

        turn(false, 0L).andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(false)).andExpect(jsonPath("$.rowVersion").value(1))
                .andExpect(jsonPath("$.restaurantsWithColors").value(1));
        guest().andExpect(jsonPath("$.business.menuPalette").doesNotExist());
        mockMvc.perform(get("/api/business/{id}/menu-palette", owner.businessId()).header("Authorization", data.bearer(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(false)).andExpect(jsonPath("$.palette").value("classic"));

        turn(true, 1L).andExpect(status().isOk());
        guest().andExpect(jsonPath("$.business.menuPalette").value("honey"));
        assertThat(audited()).containsExactly("MENU_COLORS_CHANGED/SUCCESS/" + adminUser.getId() + "/on (was off)",
                "MENU_COLORS_CHANGED/SUCCESS/" + adminUser.getId() + "/off (was on)", "MENU_COLORS_CHANGED/SUCCESS/" + adminUser.getId() + "/on (was off)");
    }

    @Test
    void theReleaseLockWinsOverTheSwitchInEveryCombination() throws Exception {
        turn(true, null).andExpect(status().isOk());
        publish("honey", null).andExpect(status().isOk());
        for (boolean released : new boolean[]{false, true}) for (boolean on : new boolean[]{false, true}) {
            jdbc.update("update menu_colors_switch set enabled = ?", on);
            colors.setReleased(released);
            String shown = released + " " + on;
            assertThat(guest().andReturn().getResponse().getContentAsString().contains("\"menuPalette\":\"honey\"")).as(shown).isEqualTo(released && on);
            read().andExpect(jsonPath("$.released").value(released)).andExpect(jsonPath("$.enabled").value(on));
        }
    }

    @Test
    void whileNotReleasedItCannotBeChanged() throws Exception {
        colors.setReleased(false);
        for (boolean on : new boolean[]{true, false}) {
            turn(on, null).andExpect(status().isConflict()).andExpect(jsonPath("$.message").value("Menu colors aren't released on this server yet."));
        }
        assertThat(saved()).isEmpty();
        assertThat(audited()).isEmpty();
    }

    @Test
    void onlySuperAdminsCanReadOrChangeIt() throws Exception {
        for (String bearer : new String[]{null, data.bearer(owner)}) {
            var read = get(PATH);
            var change = put(PATH).contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":true,\"rowVersion\":null}");
            if (bearer != null) {
                read.header("Authorization", bearer);
                change.header("Authorization", bearer);
            }
            int expected = bearer == null ? 401 : 403;
            mockMvc.perform(read).andExpect(status().is(expected));
            mockMvc.perform(change).andExpect(status().is(expected));
        }
        assertThat(saved()).isEmpty();
    }

    @Test
    void anOutdatedPageIsRefusedAndTheSameStateAgainChangesNothing() throws Exception {
        turn(false, null).andExpect(status().isOk()).andExpect(jsonPath("$.rowVersion").doesNotExist());
        assertThat(saved()).as("off stays off").isEmpty();
        turn(true, null).andExpect(status().isOk());
        turn(true, 0L).andExpect(status().isOk()).andExpect(jsonPath("$.rowVersion").value(0));
        for (Long stale : new Long[]{null, 7L}) {
            turn(false, stale).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("MENU_COLORS_VERSION_CONFLICT"));
        }
        assertThat(saved()).containsExactly("true:0");
        assertThat(audited()).hasSize(1);
    }

    @Test
    void aRequestWithoutAStateIsRefused() throws Exception {
        turn("{\"rowVersion\":null}").andExpect(status().isBadRequest()).andExpect(jsonPath("$.fieldErrors[0].field").value("enabled"));
        assertThat(saved()).isEmpty();
    }

    /** Two first changes, and two changes of one version, at the same moment: exactly one of each wins, and only it is audited. */
    @RepeatedTest(5)
    void ofTwoChangesAtOnceExactlyOneWins() throws Exception {
        for (Long version : new Long[]{null, 0L}) {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Integer>> results = new ArrayList<>();
            boolean on = version == null;
            try (var pool = Executors.newFixedThreadPool(2)) {
                for (int i = 0; i < 2; i++) results.add(pool.submit(() -> {
                    start.await();
                    return turn(on, version).andReturn().getResponse().getStatus();
                }));
                start.countDown();
                assertThat(List.of(results.get(0).get(), results.get(1).get())).containsExactlyInAnyOrder(200, 409);
            }
            assertThat(saved()).containsExactly(on + ":" + (on ? 0 : 1));
            assertThat(audited()).hasSize(on ? 1 : 2);
        }
    }

    @Test
    void withoutItsAuditEntryNothingIsChanged() throws Exception {
        doThrow(new DataAccessResourceFailureException("audit unavailable")).when(audit)
                .success(eq("MENU_COLORS_CHANGED"), any(), any(), any(), any(), any());
        turn(true, null).andExpect(status().is5xxServerError());
        assertThat(saved()).isEmpty();
    }

    @Test
    void theCountLeavesOutClassicAndUnknownNames() throws Exception {
        for (String palette : List.of("honey", "classic", "midnight", "berbere")) {
            jdbc.update("insert into business_menu_palette (business_id, palette, updated_at, updated_by) values (?, ?, now(), 'u')",
                    data.tenant("t-" + palette).businessId(), palette);
        }
        read().andExpect(jsonPath("$.restaurantsWithColors").value(2));
    }

    @Test
    void whenTheSwitchCannotBeReadGuestsStillGetTheMenuInClassic() throws Exception {
        turn(true, null).andExpect(status().isOk());
        publish("honey", null).andExpect(status().isOk());
        doThrow(new DataAccessResourceFailureException("switch unavailable")).when(repository).findById(any());
        guest().andExpect(jsonPath("$.business.menuPalette").doesNotExist()).andExpect(jsonPath("$.menus.length()").value(1));
    }
}

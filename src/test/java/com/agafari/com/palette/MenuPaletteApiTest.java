package com.agafari.com.palette;

import com.agafari.com.dto.request.MenuPaletteRequest;
import com.agafari.com.service.MenuColorsSwitchService;
import com.agafari.com.support.AbstractIntegrationTest;
import com.agafari.com.support.TestDataFactory.Tenant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** AGF-S2-41 (AC3, AC8, AC9, AC10): the owner's palette endpoints. */
class MenuPaletteApiTest extends AbstractIntegrationTest {

    @Autowired private MenuColorsSwitchService colors;
    @Autowired private JdbcTemplate jdbc;

    private Tenant owner;

    @BeforeEach
    void on() {
        turn(true);
        owner = data.tenant("alpha");
    }

    @AfterEach
    void off() {
        colors.setReleased(false);
    }

    /** Released and turned on, or turned off by the Super Admin (AGF-S2-62) */
    private void turn(boolean on) {
        colors.setReleased(true);
        jdbc.update("insert into menu_colors_switch (id, enabled, updated_at, updated_by) values (1, ?, now(), 'u') on conflict (id) do update set enabled = excluded.enabled", on);
    }

    private ResultActions read(Tenant who, String businessId) throws Exception {
        return mockMvc.perform(get("/api/business/{id}/menu-palette", businessId).header("Authorization", data.bearer(who)));
    }

    private ResultActions publish(Tenant who, String businessId, String palette, Long version) throws Exception {
        return publishBody(who, businessId, "{\"palette\":\"" + palette + "\",\"rowVersion\":" + version + "}");
    }

    private ResultActions publishBody(Tenant who, String businessId, String body) throws Exception {
        return mockMvc.perform(put("/api/business/{id}/menu-palette", businessId).header("Authorization", data.bearer(who))
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private List<String> saved(String businessId) {
        return jdbc.queryForList("select palette || ':' || row_version from business_menu_palette where business_id = ?", String.class, businessId);
    }

    @Test
    void aRestaurantStartsOnClassic() throws Exception {
        read(owner, owner.businessId()).andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.palette").value("classic")).andExpect(jsonPath("$.rowVersion").value(nullValue()));
        assertThat(saved(owner.businessId())).as("reading saves nothing").isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"classic", "coffee-house", "berbere", "blue-nile", "honey", "jacaranda"})
    void eachApprovedPaletteCanBePublishedAndClassicRestored(String palette) throws Exception {
        publish(owner, owner.businessId(), palette, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.palette").value(palette)).andExpect(jsonPath("$.rowVersion").value(0));
        read(owner, owner.businessId()).andExpect(jsonPath("$.palette").value(palette)).andExpect(jsonPath("$.rowVersion").value(0));
        publish(owner, owner.businessId(), "classic", 0L).andExpect(status().isOk())
                .andExpect(jsonPath("$.palette").value("classic")).andExpect(jsonPath("$.rowVersion").value(1));
        assertThat(jdbc.queryForObject("select updated_by from business_menu_palette where business_id = ?", String.class, owner.businessId()))
                .isEqualTo(owner.owner().getId());
    }

    @ParameterizedTest
    @ValueSource(strings = {"#a0410d", "rgb(1,2,3)", "Berbere", "midnight", "", " "})
    void anythingElseIsRefusedAndNothingIsSaved(String palette) throws Exception {
        publish(owner, owner.businessId(), palette, null).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("palette"));
        assertThat(saved(owner.businessId())).isEmpty();
    }

    @Test
    void aRequestWithoutAPaletteIsRefusedAndExtraColorValuesAreIgnored() throws Exception {
        publishBody(owner, owner.businessId(), "{}").andExpect(status().isBadRequest());
        publishBody(owner, owner.businessId(), "{\"palette\":\"honey\",\"brand\":\"#ff0000\"}").andExpect(status().isOk())
                .andExpect(jsonPath("$.brand").doesNotExist());
        assertThat(saved(owner.businessId())).containsExactly("honey:0");
    }

    @Test
    void anotherRestaurantCanNeitherReadNorChangeIt() throws Exception {
        Tenant other = data.tenant("beta");
        publish(owner, owner.businessId(), "honey", null).andExpect(status().isOk());

        read(other, owner.businessId()).andExpect(status().isForbidden()).andExpect(jsonPath("$.palette").doesNotExist());
        publish(other, owner.businessId(), "berbere", 0L).andExpect(status().isForbidden());

        assertThat(saved(owner.businessId())).containsExactly("honey:0");
        assertThat(saved(other.businessId())).isEmpty();
        read(other, other.businessId()).andExpect(jsonPath("$.palette").value("classic"));
    }

    @Test
    void guestsAndAdminsAreRefused() throws Exception {
        mockMvc.perform(get("/api/business/{id}/menu-palette", owner.businessId())).andExpect(status().isUnauthorized());
        mockMvc.perform(put("/api/business/{id}/menu-palette", owner.businessId()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"palette\":\"honey\"}")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/business/{id}/menu-palette", owner.businessId())
                .header("Authorization", data.adminBearer(data.admin("palette")))).andExpect(status().isForbidden());
        assertThat(saved(owner.businessId())).isEmpty();
    }

    @Test
    void anOutdatedTabCannotOverwriteANewerChoice() throws Exception {
        publish(owner, owner.businessId(), "honey", null).andExpect(status().isOk());
        publish(owner, owner.businessId(), "berbere", 0L).andExpect(status().isOk());
        for (Long stale : new Long[]{null, 0L, 7L}) {
            publish(owner, owner.businessId(), "jacaranda", stale).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("MENU_PALETTE_VERSION_CONFLICT"));
        }
        assertThat(saved(owner.businessId())).containsExactly("berbere:1");
    }

    /** AC9: two first-time publishes, and two updates of one version, at the same moment: exactly one of each wins. */
    @RepeatedTest(5)
    void ofTwoPublishesAtOnceExactlyOneWins() throws Exception {
        for (Long version : new Long[]{null, 0L}) {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Integer>> results = new ArrayList<>();
            try (var pool = Executors.newFixedThreadPool(2)) {
                for (String palette : List.of("honey", "berbere")) {
                    results.add(pool.submit(() -> {
                        start.await();
                        return publish(owner, owner.businessId(), palette, version).andReturn().getResponse().getStatus();
                    }));
                }
                start.countDown();
                assertThat(List.of(results.get(0).get(), results.get(1).get())).containsExactlyInAnyOrder(200, 409);
            }
            assertThat(saved(owner.businessId())).hasSize(1).first().asString().endsWith(version == null ? ":0" : ":1");
        }
    }

    @Test
    void savingTheBusinessProfileKeepsThePalette() throws Exception {
        publish(owner, owner.businessId(), "blue-nile", null).andExpect(status().isOk());
        mockMvc.perform(patch("/api/business/{id}", owner.businessId()).header("Authorization", data.bearer(owner))
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"Renamed Cafe\"}")).andExpect(status().isOk());
        assertThat(saved(owner.businessId())).containsExactly("blue-nile:0");
    }

    @Test
    void whileTheSwitchIsOffPublishingIsRefusedAndTheSavedChoiceIsKept() throws Exception {
        publish(owner, owner.businessId(), "honey", null).andExpect(status().isOk());
        turn(false);

        read(owner, owner.businessId()).andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.palette").value("classic")).andExpect(jsonPath("$.rowVersion").value(nullValue()));
        publish(owner, owner.businessId(), "classic", 0L).andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("Menu colors aren't available yet. Your menu keeps its current look."));
        Tenant other = data.tenant("beta");
        read(other, owner.businessId()).andExpect(status().isForbidden());

        assertThat(saved(owner.businessId())).containsExactly("honey:0");
        turn(true);
        read(owner, owner.businessId()).andExpect(jsonPath("$.palette").value("honey"));
    }

    @Test
    void theRequestHoldsOnlyANameAndAVersion() {
        assertThat(MenuPaletteRequest.class.getRecordComponents()).extracting(c -> c.getName()).containsExactly("palette", "rowVersion");
    }
}

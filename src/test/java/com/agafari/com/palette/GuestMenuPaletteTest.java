package com.agafari.com.palette;

import com.agafari.com.jpa.repository.BusinessMenuPaletteRepository;
import com.agafari.com.service.MenuColorsSwitchService;
import com.agafari.com.support.AbstractIntegrationTest;
import com.agafari.com.support.TestDataFactory.Tenant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** AGF-S2-41 (AC1, AC10, AC14): guests get only a published palette's name; everything else is exactly today's response. */
class GuestMenuPaletteTest extends AbstractIntegrationTest {

    @MockitoSpyBean private BusinessMenuPaletteRepository repository;
    @Autowired private MenuColorsSwitchService colors;
    @Autowired private JdbcTemplate jdbc;
    @Value("${app.menu-palettes-enabled}") private boolean configured;

    private Tenant owner;
    private String menuId;
    private String original;

    @BeforeEach
    void menu() throws Exception {
        owner = data.tenant("alpha");
        var menu = data.menu(owner, "Guest Menu");
        menuId = menu.getId();
        data.item(data.category(menu, "Mains"), "Doro Wat");
        original = guest(); // the switch is off: today's response
        turn(true);
    }

    @AfterEach
    void off() {
        colors.setReleased(false);
        reset(repository);
    }

    /** Released and turned on, or turned off by the Super Admin (AGF-S2-62) */
    private void turn(boolean on) {
        colors.setReleased(true);
        jdbc.update("insert into menu_colors_switch (id, enabled, updated_at, updated_by) values (1, ?, now(), 'u') on conflict (id) do update set enabled = excluded.enabled", on);
    }

    private String guest() throws Exception {
        return mockMvc.perform(get("/venue/{id}/menu", owner.businessId())).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    private String preview() throws Exception {
        return mockMvc.perform(get("/api/menus/{id}/preview", menuId).header("Authorization", data.bearer(owner)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    private void save(String palette) {
        jdbc.update("delete from business_menu_palette");
        jdbc.update("insert into business_menu_palette (business_id, palette, updated_at, updated_by) values (?, ?, now(), 'u')", owner.businessId(), palette);
    }

    @Test
    void theSwitchIsOffByDefault() {
        assertThat(configured).isFalse();
    }

    @Test
    void aPublishedPaletteAddsOnlyItsName() throws Exception {
        save("blue-nile");
        String field = ",\"menuPalette\":\"blue-nile\"";
        assertThat(guest()).contains(field);
        assertThat(guest().replace(field, "")).as("nothing else changes").isEqualTo(original);
        assertThat(preview()).contains(field);
    }

    @Test
    void itAppliesToEveryMenuOfThatRestaurantOnly() throws Exception {
        data.item(data.category(data.menu(owner, "Drinks Menu"), "Hot"), "Tea");
        Tenant other = data.tenant("beta");
        data.item(data.category(data.menu(other, "Beta Menu"), "Mains"), "Tibs");
        save("honey");
        mockMvc.perform(get("/venue/{id}/menu", owner.businessId())).andExpect(jsonPath("$.menus.length()").value(2))
                .andExpect(jsonPath("$.business.menuPalette").value("honey"));
        mockMvc.perform(get("/venue/{id}/menu", other.businessId())).andExpect(status().isOk())
                .andExpect(jsonPath("$.business.menuPalette").doesNotExist());
    }

    @Test
    void classicNoChoiceAnUnknownNameAndTheSwitchOffAreExactlyTodaysResponse() throws Exception {
        assertThat(guest()).as("no choice").isEqualTo(original);
        for (String name : new String[]{"classic", "midnight"}) {
            save(name);
            assertThat(guest()).as(name).isEqualTo(original);
            assertThat(preview()).as(name).doesNotContain("menuPalette");
        }
        save("honey");
        turn(false);
        assertThat(guest()).as("switch off").isEqualTo(original);
        assertThat(preview()).doesNotContain("menuPalette");
    }

    @Test
    void aReadFailureStillServesTheMenuInClassic() throws Exception {
        save("honey");
        doThrow(new DataAccessResourceFailureException("palettes unavailable")).when(repository).findById(anyString());
        assertThat(guest()).isEqualTo(original);
        assertThat(preview()).doesNotContain("menuPalette");
    }
}

package com.agafari.com.support;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** AGF-S2-70: proves that a suite run with the application user really uses it. */
@EnabledIfEnvironmentVariable(named = "AGAFARI_TEST_APPLICATION_USER", matches = "true")
class ApplicationUserTest extends AbstractIntegrationTest {

    @Autowired private DataSource dataSource;
    @Autowired private JdbcTemplate jdbc;

    @Test
    void applicationCodeUsesTheApplicationUserAndTestCodeTheOwner() throws Exception {
        TestDataFactory.Tenant a = data.tenant("alpha");
        ApplicationUserTestConfiguration.TwoUsers users = dataSource.unwrap(ApplicationUserTestConfiguration.TwoUsers.class);
        long before = users.applicationConnections();
        assertThat(jdbc.queryForObject("select current_user", String.class)).isNotEqualTo(ApplicationUserTestConfiguration.USER);
        assertThat(users.applicationConnections()).isEqualTo(before);

        mockMvc.perform(get("/api/menus").header("Authorization", data.bearer(a))).andExpect(status().isOk());

        assertThat(users.applicationConnections()).isGreaterThan(before);
        assertThat(jdbc.queryForObject("select count(*) from pg_stat_activity where usename = ?", Integer.class, ApplicationUserTestConfiguration.USER)).isPositive();
    }
}

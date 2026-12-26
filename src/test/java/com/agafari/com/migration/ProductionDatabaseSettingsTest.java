package com.agafari.com.migration;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

import java.util.List;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AGF-S1-08B: pins the database settings in {@code application-prod.yml} itself. ProductionProfileTest can't see them,
 * because it layers the test profile on top. An environment variable on the host can still override them.
 */
class ProductionDatabaseSettingsTest {

    @Test
    void productionBuildsItsSchemaFromMigrationsOnly() throws Exception {
        assertThat(prod("spring.flyway.enabled")).isEqualTo(true);
    }

    @Test
    void hibernateNeverChangesTheProductionSchema() throws Exception {
        assertThat(prod("spring.jpa.hibernate.ddl-auto")).isEqualTo("validate");
    }

    @Test
    void anExistingProductionDatabaseIsNeverAdoptedByDefault() throws Exception {
        assertThat(prod("spring.flyway.baseline-on-migrate")).isEqualTo(false);
    }

    /** AGF-S2-70 */
    @Test
    void productionAlwaysUsesTwoDatabaseUsers() throws Exception {
        assertThat(prod("app.database.separate-users")).isEqualTo(true);
        assertThat(prod("app.database.owner-username")).hasToString("${DB_OWNER_USERNAME:}");
        assertThat(prod("app.database.owner-password")).hasToString("${DB_OWNER_PASSWORD:}");
    }

    private static Object prod(String key) throws Exception {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader().load("prod", new ClassPathResource("application-prod.yml"));
        return sources.stream().map(s -> s.getProperty(key)).filter(Objects::nonNull).findFirst().orElse(null);
    }
}

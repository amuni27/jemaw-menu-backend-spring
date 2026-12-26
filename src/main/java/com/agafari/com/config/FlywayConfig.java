package com.agafari.com.config;

import org.flywaydb.core.Flyway;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;

/**
 * Decision A: run the baseline guard before every Flyway migration (only active where Flyway is enabled).
 *
 * <p>AGF-S2-70: with an owner in the settings, the owner migrates and gives the application's user its rights. Without one,
 * production ({@code app.database.separate-users}) only checks: up-to-date tables and a user with exactly those rights.
 * Elsewhere one user does everything, as before.
 */
@Configuration
public class FlywayConfig {

    @Bean
    public FlywayMigrationStrategy guardedMigration(@Value("${app.database.separate-users:false}") boolean separateUsers,
                                                    @Value("${app.database.owner-username:}") String ownerUser,
                                                    @Value("${app.database.owner-password:}") String ownerPassword,
                                                    ObjectProvider<JdbcConnectionDetails> connection) {
        return flyway -> {
            try {
                if (!ownerUser.isBlank() || !ownerPassword.isBlank()) release(flyway, ownerUser, ownerPassword, connection.getObject());
                else if (separateUsers) checkOnly(flyway);
                else migrate(flyway);
            } catch (SQLException e) {
                throw new IllegalStateException("Could not prepare the database", e);
            }
        };
    }

    private static void release(Flyway flyway, String ownerUser, String ownerPassword, JdbcConnectionDetails app) throws SQLException {
        if (ownerUser.isBlank()) throw new IllegalStateException("DB_OWNER_PASSWORD is set, but DB_OWNER_USERNAME is missing");
        if (ownerPassword.isBlank()) throw new IllegalStateException("DB_OWNER_USERNAME is set, but DB_OWNER_PASSWORD is missing");
        String user = app.getUsername(), password = app.getPassword();
        if (user == null || user.isBlank() || password == null || password.isBlank())
            throw new IllegalStateException("DB_USERNAME and DB_PASSWORD of the application's own database user are missing");
        if (user.equals(ownerUser)) throw new IllegalStateException("DB_USERNAME and DB_OWNER_USERNAME must be two different users");

        DataSource owner = new DriverManagerDataSource(app.getJdbcUrl(), ownerUser, ownerPassword);
        Flyway asOwner = Flyway.configure(flyway.getConfiguration().getClassLoader()).configuration(flyway.getConfiguration()).dataSource(owner).load();
        String schema = guard(asOwner);
        try (Connection c = owner.getConnection()) {
            DatabaseUsers.prepare(c, user);
        }
        asOwner.migrate();
        try (Connection c = owner.getConnection()) {
            DatabaseUsers.grant(c, schema, user, password);
        }
        try (Connection c = flyway.getConfiguration().getDataSource().getConnection()) {
            DatabaseUsers.verify(c, schema);
        }
    }

    private static void checkOnly(Flyway flyway) throws SQLException {
        try (Connection c = flyway.getConfiguration().getDataSource().getConnection()) {
            DatabaseUsers.verify(c, schema(flyway, c));
        }
        int pending = flyway.info().pending().length;
        if (pending > 0) {
            throw new IllegalStateException("The database needs " + pending + " update(s) before this version can start. Nothing was changed. "
                    + "Set DB_OWNER_USERNAME and DB_OWNER_PASSWORD for this release. See CONFIGURATION.md");
        }
        flyway.validate();
    }

    private static void migrate(Flyway flyway) throws SQLException {
        guard(flyway);
        flyway.migrate();
    }

    private static String guard(Flyway flyway) throws SQLException {
        try (Connection c = flyway.getConfiguration().getDataSource().getConnection()) {
            String schema = schema(flyway, c);
            FlywayBaselineGuard.verify(c, schema);
            return schema;
        }
    }

    private static String schema(Flyway flyway, Connection c) throws SQLException {
        String[] schemas = flyway.getConfiguration().getSchemas();
        return schemas.length > 0 ? schemas[0] : c.getSchema();
    }
}

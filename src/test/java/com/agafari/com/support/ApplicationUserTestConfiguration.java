package com.agafari.com.support;

import com.agafari.com.config.DatabaseUsers;
import com.agafari.com.config.FlywayBaselineGuard;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.datasource.AbstractDataSource;

import java.net.URL;
import java.security.CodeSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * AGF-S2-70: with AGAFARI_TEST_APPLICATION_USER=true, application code uses a database user with production's few rights,
 * while the tests' own statements (setup, cleanup, checks) keep the owner. The nearest Agafari class on the stack decides.
 * A transaction that a test opens itself stays with the owner.
 */
@TestConfiguration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "agafari.test.application-user", havingValue = "true")
public class ApplicationUserTestConfiguration {

    public static final String USER = "agafari_test_application";
    private static final String PASSWORD = "test-only-application-user";

    @Bean
    static BeanPostProcessor applicationUserForApplicationCode() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String name) {
                return name.equals("dataSource") && bean instanceof HikariDataSource owner ? new TwoUsers(owner) : bean;
            }
        };
    }

    @Bean
    @Primary
    FlywayMigrationStrategy releaseWithTheOwner() {
        return flyway -> {
            try (Connection c = flyway.getConfiguration().getDataSource().getConnection()) {
                FlywayBaselineGuard.verify(c, c.getSchema());
                DatabaseUsers.prepare(c, USER);
                flyway.migrate();
                DatabaseUsers.grant(c, c.getSchema(), USER, PASSWORD);
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        };
    }

    /** Hands out the application user's connections to application code and the owner's to test code. */
    public static class TwoUsers extends AbstractDataSource implements DisposableBean {
        private static final StackWalker STACK = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
        private static final Map<Class<?>, Boolean> TEST_CLASS = new ConcurrentHashMap<>();
        private final HikariDataSource owner, application = new HikariDataSource();
        private final AtomicLong applicationConnections = new AtomicLong();

        TwoUsers(HikariDataSource owner) {
            this.owner = owner;
            application.setJdbcUrl(owner.getJdbcUrl());
            application.setUsername(USER);
            application.setPassword(PASSWORD);
            application.setMaximumPoolSize(owner.getMaximumPoolSize());
            application.setMinimumIdle(0);
        }

        @Override
        public Connection getConnection() throws SQLException {
            boolean test = STACK.walk(frames -> frames.map(StackWalker.StackFrame::getDeclaringClass)
                    .filter(c -> c.getName().startsWith("com.agafari.com.") && c != TwoUsers.class).findFirst()
                    .map(c -> TEST_CLASS.computeIfAbsent(c, TwoUsers::isTestClass)).orElse(false));
            if (test) return owner.getConnection();
            applicationConnections.incrementAndGet();
            return application.getConnection();
        }

        @Override
        public Connection getConnection(String username, String password) {
            throw new UnsupportedOperationException();
        }

        public long applicationConnections() {
            return applicationConnections.get();
        }

        private static boolean isTestClass(Class<?> c) {
            CodeSource source = c.getProtectionDomain().getCodeSource();
            URL location = source == null ? null : source.getLocation();
            return location != null && location.getPath().contains("test-classes");
        }

        @Override
        public <T> T unwrap(Class<T> type) throws SQLException {
            return type.isInstance(this) ? type.cast(this) : owner.unwrap(type);
        }

        @Override
        public boolean isWrapperFor(Class<?> type) throws SQLException {
            return type.isInstance(this) || owner.isWrapperFor(type);
        }

        @Override
        public void destroy() {
            application.close();
        }
    }
}

package com.agafari.com.config;

import org.postgresql.PGConnection;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * AGF-S2-70: the application's own database user, which owns nothing and gets only the rights in {@link DatabaseRights}.
 * The owner (the user that Render creates with the database) builds the tables and sets those rights during a release.
 * PostgreSQL only. Messages name users and tables, never a password.
 */
public final class DatabaseUsers {

    private static final long LOCK_KEY = 2_700_000_001L; // two instances starting at once
    private static final List<String> TABLE_PRIVILEGES = List.of("SELECT", "INSERT", "UPDATE", "DELETE", "TRUNCATE", "REFERENCES", "TRIGGER");

    private DatabaseUsers() {
    }

    /**
     * Owner's connection, before the migrations: refuses an existing user that a correction of its table rights can't make
     * safe, and creates a missing one. It has no password yet, so nobody can sign in with it.
     */
    public static void prepare(Connection owner, String user) throws SQLException {
        inTransaction(owner, () -> {
            if (roleExists(owner, user)) {
                refuse(user, roleProblems(owner, user));
                return;
            }
            try (Statement s = owner.createStatement()) {
                s.execute("create role " + quote(user) + " login"); // every other attribute is off by default
            }
        });
    }

    /** Owner's connection, after the migrations: sets the password and exactly the rights of {@link DatabaseRights}. */
    public static void grant(Connection owner, String schema, String user, String password) throws SQLException {
        inTransaction(owner, () -> {
            Set<String> tables = tables(owner, schema).keySet();
            String to = quote(user), in = quote(schema), database = quote(owner.getCatalog());
            // Hashed by the driver, so the server's log can't show it
            owner.unwrap(PGConnection.class).alterUserPassword(user, password.toCharArray(), "scram-sha-256");
            try (Statement s = owner.createStatement()) {
                s.execute("revoke create, temporary on database " + database + " from public");
                s.execute("revoke create, temporary on database " + database + " from " + to);
                s.execute("grant connect on database " + database + " to " + to);
                s.execute("revoke create on schema " + in + " from public");
                s.execute("revoke all on schema " + in + " from " + to);
                s.execute("grant usage on schema " + in + " to " + to);
                s.execute("revoke all on all tables in schema " + in + " from " + to);
                for (Map.Entry<String, DatabaseRights> e : new TreeMap<>(DatabaseRights.BY_TABLE).entrySet()) {
                    if (!tables.contains(e.getKey())) continue;
                    String on = " on " + in + "." + quote(e.getKey()) + " to " + to;
                    s.execute("grant " + String.join(", ", e.getValue().privileges()) + on);
                    if (e.getValue().lockColumn() != null) s.execute("grant update (" + quote(e.getValue().lockColumn()) + ")" + on);
                }
            }
        });
    }

    /** The application's own connection, on every production start: refuses too many rights, and too few. */
    public static void verify(Connection application, String schema) throws SQLException {
        String user = application.getMetaData().getUserName();
        List<String> tooMany = new ArrayList<>(roleProblems(application, user)), missing = new ArrayList<>();
        if (tooMany.isEmpty() && is(application, "select has_schema_privilege(current_user, ?, 'CREATE')", schema)) tooMany.add("can create tables");
        if (tooMany.isEmpty() && is(application, "select has_database_privilege(current_user, ?, 'CREATE')", application.getCatalog()))
            tooMany.add("can create schemas");
        if (tooMany.isEmpty()) {
            for (Map.Entry<String, Actual> e : tables(application, schema).entrySet()) {
                DatabaseRights expected = DatabaseRights.BY_TABLE.get(e.getKey());
                Set<String> allowed = expected == null ? Set.of() : Set.copyOf(expected.privileges());
                Actual actual = e.getValue();
                for (String p : actual.privileges()) if (!allowed.contains(p)) tooMany.add(p + " on " + e.getKey());
                for (String p : allowed) if (!actual.privileges().contains(p)) missing.add(p + " on " + e.getKey());
                if (!allowed.contains("UPDATE")) {
                    Set<String> columns = expected == null || expected.lockColumn() == null ? Set.of() : Set.of(expected.lockColumn());
                    for (String c : actual.updatable()) if (!columns.contains(c)) tooMany.add("UPDATE on " + e.getKey() + "." + c);
                    for (String c : columns) if (!actual.updatable().contains(c)) missing.add("UPDATE on " + e.getKey() + "." + c);
                }
            }
        }
        refuse(user, tooMany);
        if (!missing.isEmpty()) {
            throw new IllegalStateException("The application's database user '" + user + "' is missing rights (" + String.join(", ", missing)
                    + "). Set DB_OWNER_USERNAME and DB_OWNER_PASSWORD for one start; it sets them again");
        }
    }

    private static void refuse(String user, List<String> tooMany) {
        if (tooMany.isEmpty()) return;
        throw new IllegalStateException("The application's database user '" + user + "' has too many rights (" + String.join(", ", tooMany)
                + "). DB_USERNAME must be a user of its own, not the database's owner; the owner belongs in "
                + "DB_OWNER_USERNAME, only for a release. See CONFIGURATION.md");
    }

    /** What the role itself may do, whatever its rights in the tables are. */
    private static List<String> roleProblems(Connection c, String user) throws SQLException {
        List<String> problems = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("""
                select r.rolsuper, r.rolcreaterole, r.rolcreatedb, r.rolreplication, r.rolbypassrls,
                       exists (select 1 from pg_auth_members m where m.member = r.oid),
                       exists (select 1 from pg_shdepend d where d.refclassid = 'pg_authid'::regclass and d.refobjid = r.oid and d.deptype = 'o')
                  from pg_roles r where r.rolname = ?""")) {
            ps.setString(1, user);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return problems;
                List<String> names = List.of("is a superuser", "can create users", "can create databases", "can copy the whole database",
                        "ignores row rules", "belongs to another user or group", "owns a database, table or function");
                for (int i = 0; i < names.size(); i++) if (rs.getBoolean(i + 1)) problems.add(names.get(i));
            }
        }
        return problems;
    }

    private record Actual(Set<String> privileges, Set<String> updatable) {
    }

    /** Every table, view and sequence of the schema, with the rights of the connected user. */
    private static Map<String, Actual> tables(Connection c, String schema) throws SQLException {
        Map<String, Actual> tables = new TreeMap<>();
        StringBuilder sql = new StringBuilder("select t.relname, array(select a.attname::text from pg_attribute a where a.attrelid = t.oid "
                + "and a.attnum > 0 and not a.attisdropped and has_column_privilege(t.oid, a.attnum, 'UPDATE'))");
        for (String p : TABLE_PRIVILEGES) sql.append(", has_table_privilege(t.oid, '").append(p).append("')");
        sql.append(" from pg_class t join pg_namespace n on n.oid = t.relnamespace where n.nspname = ? and t.relkind in ('r', 'p', 'v', 'm', 'f')");
        try (PreparedStatement ps = c.prepareStatement(sql.toString())) {
            ps.setString(1, schema);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Set<String> privileges = new TreeSet<>();
                    for (int i = 0; i < TABLE_PRIVILEGES.size(); i++) if (rs.getBoolean(i + 3)) privileges.add(TABLE_PRIVILEGES.get(i));
                    tables.put(rs.getString(1), new Actual(privileges, new TreeSet<>(Arrays.asList((String[]) rs.getArray(2).getArray()))));
                }
            }
        }
        return tables;
    }

    private static boolean roleExists(Connection c, String user) throws SQLException {
        return is(c, "select exists (select 1 from pg_roles where rolname = ?)", user);
    }

    private static boolean is(Connection c, String sql, String value) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, value);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }

    private interface Work {
        void run() throws SQLException;
    }

    /** All or nothing, so a running older instance never sees a moment without rights. */
    private static void inTransaction(Connection c, Work work) throws SQLException {
        c.setAutoCommit(false);
        try {
            try (Statement s = c.createStatement()) {
                s.execute("select pg_advisory_xact_lock(" + LOCK_KEY + ")");
            }
            work.run();
            c.commit();
        } catch (SQLException | RuntimeException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(true);
        }
    }

    private static String quote(String identifier) {
        return '"' + identifier.replace("\"", "\"\"") + '"';
    }
}

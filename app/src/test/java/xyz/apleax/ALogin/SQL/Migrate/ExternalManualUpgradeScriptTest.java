package xyz.apleax.ALogin.SQL.Migrate;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * MySQL / SQL Server 手工迁移脚本 {@code SQL/migration/<dialect>/manual-upgrade.sql} 的真实执行测试。
 * 环境变量未设置时由 JUnit Assumptions 跳过；启用后只创建并删除唯一的 {@code alogin_schema_it_<随机>} 临时库。
 * <ul>
 *     <li>1.8.0 基线 5 表 → 整份脚本 → 版本 6、11 表；与自动 bootstrap 新库的结构/列级元数据/CHECK 完全一致；再次执行幂等。</li>
 *     <li>真实 v5 老库（旧 7 列 account_two_factor、无 enabled，data_version=5）→ 整份重跑 → v6 步骤补 enabled，
 *         既有绑定行保留且 enabled=true/1；结构与自动迁移/最新 DDL 一致；再次执行幂等。</li>
 * </ul>
 */
class ExternalManualUpgradeScriptTest {
    private static final List<String> BASELINE_TABLES = List.of("account", "login_throttle", "skin", "skin_library", "user_config");
    private static final String MARKER_CREDENTIAL = "11111111-2222-3333-4444-555555555555";
    private static final byte[] MARKER_CIPHERTEXT = {0x00, 0x01, 0x7f, (byte) 0x80, (byte) 0xff, 0x5a};

    private final List<DialectBackend> opened = new ArrayList<>();

    @AfterEach
    void disposeTemporaryDatabases() {
        for (int i = opened.size() - 1; i >= 0; i--) opened.get(i).dispose();
        opened.clear();
    }

    @Test
    void mysqlManualUpgradeScriptFromBaselineAndFromRealV5() throws Exception {
        Assumptions.assumeTrue(ItEnvironment.mysqlConfigured(),
                "MySQL 手工脚本实机测试跳过：未设置 ALOGIN_IT_MYSQL_ADMIN_URL / ALOGIN_IT_MYSQL_USER / ALOGIN_IT_MYSQL_PASSWORD");
        verifyDialect(DatabaseDialect.MYSQL, () -> new MysqlBackend(ItEnvironment.mysqlUrl(), ItEnvironment.mysqlUser(),
                ItEnvironment.mysqlPassword(), ItEnvironment.uniqueDatabaseName()));
    }

    @Test
    void sqlServerManualUpgradeScriptFromBaselineAndFromRealV5() throws Exception {
        Assumptions.assumeTrue(ItEnvironment.mssqlConfigured(),
                "SQL Server 手工脚本实机测试跳过：未设置 ALOGIN_IT_MSSQL_ADMIN_URL / ALOGIN_IT_MSSQL_USER / ALOGIN_IT_MSSQL_PASSWORD");
        verifyDialect(DatabaseDialect.SQLSERVER, () -> new SqlServerBackend(ItEnvironment.mssqlUrl(), ItEnvironment.mssqlUser(),
                ItEnvironment.mssqlPassword(), ItEnvironment.uniqueDatabaseName()));
    }

    private void verifyDialect(DatabaseDialect dialect, Supplier<DialectBackend> factory) throws Exception {
        verifyBaselinePath(dialect, factory);
        verifyRealV5Path(dialect, factory);
    }

    private void verifyBaselinePath(DatabaseDialect dialect, Supplier<DialectBackend> factory) throws Exception {
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        DialectBackend manualDb = open(factory.get());
        try (Connection c = manualDb.openConnection()) {
            for (String table : BASELINE_TABLES) executeScript(c, readResource("schema/" + dialect.key() + "/" + table + ".sql"));
            LegacyFixtures.seedLegacy(c, dialect, profile);
        }

        runManualUpgrade(manualDb);

        Map<String, List<String>> snapshotAfterFirst;
        Map<String, List<String>> detailsAfterFirst;
        try (Connection c = manualDb.openConnection()) {
            assertVersion(c, 6);
            SchemaInspector.SchemaSnapshot snapshot = SchemaInspector.capture(c, dialect);
            assertEquals(new TreeSet<>(EXPECTED_TABLES), new TreeSet<>(snapshot.columnsByTable().keySet()), "手工脚本应建出全部 11 张表");
            assertEnabledColumn(dialect, c);
            assertFalse(snapshot.columnsByTable().get("two_factor_enrollment").contains("enabled"));
            assertEquals(profile.total(), queryInt(c, "SELECT COUNT(*) FROM account_login_state"));
            assertEquals(profile.total(), queryInt(c, "SELECT COUNT(*) FROM account"));
            assertEquals(profile.expectedSkinWithPropsRows(), queryInt(c, "SELECT COUNT(*) FROM skin WHERE properties IS NOT NULL"));
            assertEquals(profile.expectedSkinNullPropRows(), queryInt(c, "SELECT COUNT(*) FROM skin WHERE properties IS NULL"));
            assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM account_two_factor"));
            assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM two_factor_enrollment"));
            snapshotAfterFirst = snapshotAllTables(c);
            detailsAfterFirst = SchemaInspector.columnDetails(c, dialect);
        }

        // 第二次整份重跑：创建/加列均跳过，回填不覆盖，版本仍为单行 6
        Thread.sleep(15);
        runManualUpgrade(manualDb);
        try (Connection c = manualDb.openConnection()) {
            assertVersion(c, 6);
            assertEquals(snapshotAfterFirst, snapshotAllTables(c), "手工脚本重复执行不得改写任何数据");
            assertEquals(detailsAfterFirst, SchemaInspector.columnDetails(c, dialect), "手工脚本重复执行不得改动列级元数据");
        }

        assertMatchesFreshBootstrap(dialect, manualDb);
    }

    private void verifyRealV5Path(DatabaseDialect dialect, Supplier<DialectBackend> factory) throws Exception {
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        DialectBackend v5Db = open(factory.get());
        try (Connection c = v5Db.openConnection()) {
            for (String table : BASELINE_TABLES) executeScript(c, readResource("schema/" + dialect.key() + "/" + table + ".sql"));
            LegacyFixtures.seedLegacy(c, dialect, profile);
            executeScript(c, readResource("SQL/" + dialect.key() + "/data_version.sql"));
            assertEquals(1, executeUpdate(c, "INSERT INTO data_version (id, version) VALUES (1, 5)"));
            for (String table : List.of("player_playtime", "playtime_session", "account_login_state", "two_factor_enrollment")) {
                executeScript(c, readResource("SQL/" + dialect.key() + "/" + table + ".sql"));
            }
            DialectSql.addSkinPropertiesColumn(c, dialect);
            // 真实 v5 结构：account_two_factor 为旧 7 列、无 enabled
            executeScript(c, readResource("schema-v5/" + dialect.key() + "/account_two_factor.sql"));
            assertFalse(SchemaInspector.capture(c, dialect).columnsByTable().get("account_two_factor").contains("enabled"));
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO account_two_factor (account, credential_id, secret_ciphertext, key_version, last_used_step, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
                ps.setString(1, LegacyFixtures.accountName(0));
                ps.setString(2, MARKER_CREDENTIAL);
                ps.setBytes(3, MARKER_CIPHERTEXT);
                ps.setInt(4, 2);
                ps.setLong(5, 3_000_000_001L);
                ps.setLong(6, 1_765_000_000_001L);
                ps.setLong(7, 1_765_000_000_002L);
                assertEquals(1, ps.executeUpdate());
            }
            assertVersion(c, 5);
        }

        // 已跑过旧 v5 的库整份重跑：前序步骤跳过，3.6 动态/条件 ALTER 补 enabled
        runManualUpgrade(v5Db);
        Map<String, List<String>> snapshotAfterFirst;
        try (Connection c = v5Db.openConnection()) {
            assertVersion(c, 6);
            SchemaInspector.SchemaSnapshot snapshot = SchemaInspector.capture(c, dialect);
            assertEquals(new TreeSet<>(EXPECTED_TABLES), new TreeSet<>(snapshot.columnsByTable().keySet()));
            assertTrue(snapshot.columnsByTable().get("account_two_factor").contains("enabled"), "旧 v5 表必须补出 enabled 列");
            assertEnabledColumn(dialect, c);
            assertMarkerBindingPreserved(c, 1);
            assertEquals(profile.total(), queryInt(c, "SELECT COUNT(*) FROM account_login_state"), "v3 回填应补齐登录态");
            snapshotAfterFirst = snapshotAllTables(c);
        }

        runManualUpgrade(v5Db);
        try (Connection c = v5Db.openConnection()) {
            assertVersion(c, 6);
            assertEquals(snapshotAfterFirst, snapshotAllTables(c), "旧 v5 库重复执行手工脚本不得改写任何数据（含已启用/已暂停值）");
            assertTrue(SchemaInspector.capture(c, dialect).columnsByTable().get("account_two_factor").contains("enabled"));
        }

        assertMatchesFreshBootstrap(dialect, v5Db);
    }

    /**
     * 迁移后结构（列/索引/外键）、列级元数据（类型/默认值/可空/列序/默认约束名）与 CHECK 约束必须与自动 bootstrap 新库一致。
     */
    private void assertMatchesFreshBootstrap(DatabaseDialect dialect, DialectBackend migratedDb) throws Exception {
        DialectBackend freshDb = open(switch (dialect) {
            case MYSQL -> new MysqlBackend(ItEnvironment.mysqlUrl(), ItEnvironment.mysqlUser(), ItEnvironment.mysqlPassword(),
                    ItEnvironment.uniqueDatabaseName());
            case SQLSERVER -> new SqlServerBackend(ItEnvironment.mssqlUrl(), ItEnvironment.mssqlUser(),
                    ItEnvironment.mssqlPassword(), ItEnvironment.uniqueDatabaseName());
            case SQLITE -> throw new IllegalStateException("仅外部数据库");
        });
        new DatabaseSchemaManager(dialect.key()).bootstrap(freshDb.dataSource());
        SchemaInspector.SchemaSnapshot fresh;
        SchemaInspector.SchemaSnapshot migrated;
        Map<String, List<String>> freshDetails;
        Map<String, List<String>> migratedDetails;
        List<String> freshChecks;
        List<String> migratedChecks;
        try (Connection c = freshDb.openConnection()) {
            assertVersion(c, 6);
            fresh = SchemaInspector.capture(c, dialect);
            freshDetails = SchemaInspector.columnDetails(c, dialect);
            freshChecks = SchemaInspector.checkConstraints(c, dialect);
        }
        try (Connection c = migratedDb.openConnection()) {
            migrated = SchemaInspector.capture(c, dialect);
            migratedDetails = SchemaInspector.columnDetails(c, dialect);
            migratedChecks = SchemaInspector.checkConstraints(c, dialect);
        }
        assertEquals(fresh.normalized(dialect), migrated.normalized(dialect), "结构与自动 bootstrap 新库必须一致");
        assertEquals(freshDetails, migratedDetails, "列级元数据与自动 bootstrap 新库必须一致");
        assertEquals(freshChecks, migratedChecks, "CHECK 约束与自动 bootstrap 新库必须一致");
    }

    private static void assertEnabledColumn(DatabaseDialect dialect, Connection c) throws SQLException {
        if (dialect == DatabaseDialect.MYSQL) {
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() "
                    + "AND TABLE_NAME = 'account_two_factor' AND COLUMN_NAME = 'enabled' AND IS_NULLABLE = 'NO' AND COLUMN_DEFAULT = '1'"),
                    "MySQL enabled 列应为 NOT NULL DEFAULT 1");
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS WHERE TABLE_SCHEMA = DATABASE() "
                    + "AND TABLE_NAME = 'account_two_factor' AND CONSTRAINT_NAME = 'ck_account_two_factor_enabled' AND CONSTRAINT_TYPE = 'CHECK'"),
                    "MySQL 应有命名 CHECK ck_account_two_factor_enabled");
        } else {
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM sys.columns WHERE object_id = OBJECT_ID(N'account_two_factor') "
                    + "AND name = N'enabled' AND is_nullable = 0"), "SQL Server enabled 列应为 NOT NULL");
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM sys.default_constraints WHERE parent_object_id = OBJECT_ID(N'account_two_factor') "
                    + "AND name = N'df_account_two_factor_enabled'"), "SQL Server 应有默认约束 df_account_two_factor_enabled");
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM sys.check_constraints WHERE parent_object_id = OBJECT_ID(N'account_two_factor') "
                    + "AND name = N'ck_account_two_factor_enabled'"), "SQL Server 应有 CHECK ck_account_two_factor_enabled");
        }
    }

    private static void assertMarkerBindingPreserved(Connection c, int expectedEnabled) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT credential_id, secret_ciphertext, key_version, last_used_step, created_at, updated_at, enabled FROM account_two_factor WHERE account = ?")) {
            ps.setString(1, LegacyFixtures.accountName(0));
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), "旧绑定行应保留");
                assertEquals(MARKER_CREDENTIAL, rs.getString(1));
                assertEquals(HexFormat.of().formatHex(MARKER_CIPHERTEXT), HexFormat.of().formatHex(rs.getBytes(2)),
                        "密文必须逐字节保留");
                assertEquals(2, rs.getInt(3));
                assertEquals(3_000_000_001L, rs.getLong(4));
                assertEquals(1_765_000_000_001L, rs.getLong(5));
                assertEquals(1_765_000_000_002L, rs.getLong(6));
                assertEquals(expectedEnabled, rs.getInt(7), "既有 v5 行迁移后 enabled 应为 1");
                assertFalse(rs.wasNull(), "enabled 不得为 NULL");
                assertFalse(rs.next());
            }
        }
    }

    private DialectBackend open(DialectBackend backend) throws SQLException {
        backend.provision();
        opened.add(backend);
        return backend;
    }

    private static void runManualUpgrade(DialectBackend db) throws Exception {
        DatabaseDialect dialect = db.dialect();
        String script = readResource("SQL/migration/" + dialect.key() + "/manual-upgrade.sql");
        try (Connection c = db.openConnection()) {
            if (dialect == DatabaseDialect.MYSQL) {
                for (String sql : SqlScriptSplitter.split(script)) {
                    try (Statement statement = c.createStatement()) {
                        statement.execute(sql);
                    }
                }
            } else {
                // SQL Server 整份脚本是一个 T-SQL 批次：不拆分，且必须消费完全部结果才会可靠抛出批次内错误
                try (Statement statement = c.createStatement()) {
                    boolean hasResultSet = statement.execute(script);
                    while (true) {
                        if (hasResultSet) {
                            try (ResultSet rs = statement.getResultSet()) {
                                while (rs.next()) {
                                    // 消费结果行
                                }
                            }
                        } else if (statement.getUpdateCount() == -1) {
                            break;
                        }
                        hasResultSet = statement.getMoreResults();
                    }
                }
            }
        }
    }

    private static void executeScript(Connection c, String script) throws SQLException {
        for (String sql : SqlScriptSplitter.split(script)) execute(c, sql);
    }

    private static void execute(Connection c, String sql) throws SQLException {
        try (Statement statement = c.createStatement()) {
            statement.execute(sql);
        }
    }

    private static int executeUpdate(Connection c, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                Object value = params[i];
                if (value == null) ps.setNull(i + 1, Types.VARCHAR);
                else if (value instanceof String text) ps.setString(i + 1, text);
                else if (value instanceof Integer number) ps.setInt(i + 1, number);
                else if (value instanceof Long number) ps.setLong(i + 1, number);
                else ps.setObject(i + 1, value);
            }
            return ps.executeUpdate();
        }
    }

    private static int queryInt(Connection c, String sql) throws SQLException {
        try (Statement statement = c.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            assertTrue(rs.next(), "查询无结果: " + sql);
            return rs.getInt(1);
        }
    }

    private static void assertVersion(Connection c, int expected) throws SQLException {
        assertEquals(expected, queryInt(c, "SELECT version FROM data_version WHERE id = 1"), "data_version.version");
        assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM data_version"), "data_version 必须仅单行 id=1");
    }

    private static Map<String, List<String>> snapshotAllTables(Connection c) throws SQLException {
        Map<String, List<String>> snapshot = new java.util.LinkedHashMap<>();
        for (String table : EXPECTED_TABLES) {
            List<String> rows = new ArrayList<>();
            String order = table.equals("account") ? "id" : table.equals("skin") || table.equals("skin_library") || table.equals("user_config")
                    ? "id" : table.equals("data_version") ? "id" : table.equals("playtime_session") ? "session_id" : "account";
            try (Statement statement = c.createStatement();
                 ResultSet rs = statement.executeQuery("SELECT * FROM " + table + " ORDER BY " + order)) {
                java.sql.ResultSetMetaData meta = rs.getMetaData();
                while (rs.next()) {
                    StringBuilder row = new StringBuilder();
                    for (int col = 1; col <= meta.getColumnCount(); col++) {
                        if (col > 1) row.append('\u001f');
                        Object value = rs.getObject(col);
                        if (value == null) row.append("\u0000NULL");
                        else if (value instanceof byte[] bytes) row.append("hex:").append(HexFormat.of().formatHex(bytes));
                        else row.append(value.getClass().getSimpleName().toLowerCase(java.util.Locale.ROOT)).append(':').append(value);
                    }
                    rows.add(row.toString());
                }
            }
            snapshot.put(table, rows);
        }
        return snapshot;
    }

    private static String readResource(String path) throws IOException {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        if (loader == null) loader = ExternalManualUpgradeScriptTest.class.getClassLoader();
        try (InputStream in = loader.getResourceAsStream(path)) {
            if (in == null) throw new IllegalStateException("classpath 缺少资源: " + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static final List<String> EXPECTED_TABLES = List.of("account", "account_login_state", "account_two_factor",
            "data_version", "login_throttle", "player_playtime", "playtime_session", "skin", "skin_library",
            "two_factor_enrollment", "user_config");
}

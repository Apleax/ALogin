package xyz.apleax.ALogin.SQL.Migrate;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 手工迁移脚本 SQLite 版的真实执行测试：从 1.8.0 基线临时库执行 {@code SQL/migration/sqlite/manual-upgrade.sql}，
 * 校验升级到 v5 后与自动 bootstrap 新库结构一致、旧列保留、回填正确、二次执行按 README 所述在 ALTER 处失败并回滚、库保持原状。
 */
class SqliteManualUpgradeScriptTest {
    private static final List<String> BASELINE_TABLES = List.of("account", "login_throttle", "skin", "skin_library", "user_config");
    private static final List<String> LATEST_TABLES = List.of("account", "account_login_state", "account_two_factor",
            "data_version", "login_throttle", "player_playtime", "playtime_session", "skin", "skin_library",
            "two_factor_enrollment", "user_config");
    private static final Map<String, String> ORDER_COLUMNS = Map.ofEntries(
            Map.entry("account", "id"),
            Map.entry("account_login_state", "account"),
            Map.entry("account_two_factor", "account"),
            Map.entry("data_version", "id"),
            Map.entry("login_throttle", "account"),
            Map.entry("player_playtime", "account"),
            Map.entry("playtime_session", "session_id"),
            Map.entry("skin", "id"),
            Map.entry("skin_library", "id"),
            Map.entry("two_factor_enrollment", "account"),
            Map.entry("user_config", "id"));

    @TempDir
    Path tempDir;

    @Test
    void manualUpgradeScriptFromBaselineReachesV5AndSecondRunRollsBack() throws Exception {
        String url = "jdbc:sqlite:" + tempDir.resolve("manual-upgrade.db").toAbsolutePath();
        String freshUrl = "jdbc:sqlite:" + tempDir.resolve("fresh-bootstrap.db").toAbsolutePath();
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        List<String> statements = SqlScriptSplitter.split(readResource("SQL/migration/sqlite/manual-upgrade.sql"));
        assertFalse(statements.isEmpty(), "手工迁移脚本应可拆分为语句");

        // 第一次执行：从 1.8.0 基线 5 表开始，按 README 使用 sqlite-jdbc 逐条执行，遇错即停（脚本自带 BEGIN IMMEDIATE ... COMMIT）
        try (Connection c = DriverManager.getConnection(url)) {
            for (String table : BASELINE_TABLES) executeScript(c, readResource("schema/sqlite/" + table + ".sql"));
            LegacyFixtures.seedLegacy(c, DatabaseDialect.SQLITE, profile);
            assertEquals(new TreeSet<>(BASELINE_TABLES),
                    new TreeSet<>(SchemaInspector.capture(c, DatabaseDialect.SQLITE).columnsByTable().keySet()),
                    "测试夹具应只含 1.8.0 基线的 5 张表");
            DialectSql.execute(c, "PRAGMA foreign_keys = ON");
            for (String sql : statements) execute(c, sql);
        }

        DataSource freshDs = new SimpleDataSource(freshUrl, null, null);
        new DatabaseSchemaManager("sqlite").bootstrap(freshDs);

        SchemaInspector.NormalizedSchema manualSchema;
        Map<String, List<String>> manualDetails;
        try (Connection c = DriverManager.getConnection(url); Connection fresh = DriverManager.getConnection(freshUrl)) {
            assertEquals(5, queryInt(c, "SELECT version FROM data_version WHERE id = 1"), "手工脚本应把版本置为 5");
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM data_version"));
            SchemaInspector.SchemaSnapshot manual = SchemaInspector.capture(c, DatabaseDialect.SQLITE);
            assertEquals(new TreeSet<>(LATEST_TABLES), new TreeSet<>(manual.columnsByTable().keySet()), "手工脚本应建出全部 11 张表");
            manualSchema = manual.normalized(DatabaseDialect.SQLITE);
            manualDetails = SchemaInspector.columnDetails(c, DatabaseDialect.SQLITE);
            SchemaInspector.SchemaSnapshot freshSnap = SchemaInspector.capture(fresh, DatabaseDialect.SQLITE);
            assertEquals(freshSnap.normalized(DatabaseDialect.SQLITE), manualSchema, "手工脚本升级后的表/列/索引/外键必须与自动 bootstrap 新库一致");
            assertEquals(SchemaInspector.columnDetails(fresh, DatabaseDialect.SQLITE), manualDetails, "列级元数据必须与自动 bootstrap 新库一致");
            assertTrue(manual.columnsByTable().get("account").containsAll(List.of("last_login_ip", "properties", "avatar")),
                    "v5 不再删旧列：account.last_login_ip / properties / avatar 必须保留");
            assertTrue(manual.columnsByTable().get("skin").contains("properties"), "skin.properties 应已添加");
            for (String table : List.of("account_two_factor", "two_factor_enrollment")) {
                assertTrue(manual.indexes().stream().anyMatch(ix -> ix.table().equals(table) && ix.primary()
                        && ix.columns().equals(List.of("account"))), "缺少主键: " + table);
                assertTrue(manual.foreignKeys().stream().anyMatch(fk -> fk.table().equals(table)
                        && fk.columns().equals(List.of("account")) && fk.refTable().equals("account")
                        && fk.refColumns().equals(List.of("account")) && "CASCADE".equalsIgnoreCase(fk.onDelete())
                        && "CASCADE".equalsIgnoreCase(fk.onUpdate())), "缺少外键: " + table);
            }
            // 回填核对：account_login_state 每个账号一行，IP 与旧列归一一致，last_login_time 为 NULL
            assertEquals(profile.total(), queryInt(c, "SELECT COUNT(*) FROM account_login_state"));
            for (int i = 0; i < profile.total(); i++) {
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT last_login_ip, last_login_time, updated_at FROM account_login_state WHERE account = ?")) {
                    ps.setString(1, LegacyFixtures.accountName(i));
                    try (ResultSet rs = ps.executeQuery()) {
                        assertTrue(rs.next(), "缺少登录态行: " + LegacyFixtures.accountName(i));
                        assertEquals(LegacyFixtures.normalizedLastLoginIp(i), rs.getString(1), "IP 归一, account=" + LegacyFixtures.accountName(i));
                        rs.getLong(2);
                        assertTrue(rs.wasNull(), "last_login_time 迁移后应为 NULL");
                        rs.getLong(3);
                        assertFalse(rs.wasNull(), "updated_at 回填后不得为 NULL");
                    }
                }
            }
            assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM account_login_state WHERE last_login_ip = ''"));
            // 回填核对：skin.properties 仅由 account.properties 非 NULL 的同行复制，NULL 保持 NULL
            assertEquals(profile.expectedSkinRows(), queryInt(c, "SELECT COUNT(*) FROM skin"));
            assertEquals(profile.expectedSkinWithPropsRows(), queryInt(c, "SELECT COUNT(*) FROM skin WHERE properties IS NOT NULL"));
            assertEquals(profile.expectedSkinNullPropRows(), queryInt(c, "SELECT COUNT(*) FROM skin WHERE properties IS NULL"));
            assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM skin s JOIN account a ON a.mc_uuid = s.mc_uuid "
                    + "WHERE s.properties IS NOT NULL AND a.properties IS NULL"));
            assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM skin s JOIN account a ON a.mc_uuid = s.mc_uuid "
                    + "WHERE s.properties IS NULL AND a.properties IS NOT NULL"));
            assertEquals(profile.total(), queryInt(c, "SELECT COUNT(*) FROM account"), "account 行数不得变化");
            assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM account_two_factor"), "v5 新表应为空表");
            assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM two_factor_enrollment"), "v5 新表应为空表");
            assertEquals("ok", queryString(c, "PRAGMA integrity_check"), "完整性检查");
            assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM pragma_foreign_key_check"), "外键检查应无违规行");
        }

        // 第二次执行整份脚本：SQLite 无 ADD COLUMN IF NOT EXISTS，按 README 所述在 ALTER TABLE skin 处失败；回滚后库保持 v5 原状
        Map<String, List<String>> rowsBefore = snapshotAll(url);
        SQLException failure;
        try (Connection c = DriverManager.getConnection(url)) {
            failure = assertThrows(SQLException.class, () -> {
                for (String sql : statements) execute(c, sql);
            }, "对已升级库重复执行整份脚本必须在 ALTER TABLE skin 处失败");
            try (Statement rollback = c.createStatement()) {
                rollback.execute("ROLLBACK");
            } catch (SQLException ignored) {
                // 若驱动已随失败回滚/关闭连接时自动回滚，这里无事务可回滚；最终状态在重开连接后核对
            }
        }
        assertTrue(failure.getMessage().toLowerCase(Locale.ROOT).contains("duplicate column name"), "实际: " + failure.getMessage());
        try (Connection c = DriverManager.getConnection(url)) {
            assertEquals(5, queryInt(c, "SELECT version FROM data_version WHERE id = 1"), "回滚后版本仍为 5");
            assertEquals(manualSchema, SchemaInspector.capture(c, DatabaseDialect.SQLITE).normalized(DatabaseDialect.SQLITE), "回滚后结构不变");
            assertEquals(manualDetails, SchemaInspector.columnDetails(c, DatabaseDialect.SQLITE), "回滚后列级元数据不变");
        }
        assertEquals(rowsBefore, snapshotAll(url), "回滚后全部 11 张表数据不得变化");
    }

    private static Map<String, List<String>> snapshotAll(String url) throws SQLException {
        Map<String, List<String>> snapshot = new LinkedHashMap<>();
        try (Connection c = DriverManager.getConnection(url); Statement st = c.createStatement()) {
            for (String table : LATEST_TABLES) {
                List<String> rows = new ArrayList<>();
                try (ResultSet rs = st.executeQuery("SELECT * FROM " + table + " ORDER BY " + ORDER_COLUMNS.get(table))) {
                    ResultSetMetaData meta = rs.getMetaData();
                    while (rs.next()) {
                        StringBuilder row = new StringBuilder();
                        for (int col = 1; col <= meta.getColumnCount(); col++) {
                            if (col > 1) row.append('\u001f');
                            Object value = rs.getObject(col);
                            if (value == null) row.append("\u0000NULL");
                            else if (value instanceof byte[] bytes) row.append("hex:").append(HexFormat.of().formatHex(bytes));
                            else if (value instanceof String text) row.append("str").append(text.length()).append(':').append(text);
                            else row.append(value.getClass().getSimpleName().toLowerCase(Locale.ROOT)).append(':').append(value);
                        }
                        rows.add(row.toString());
                    }
                }
                snapshot.put(table, rows);
            }
        }
        return snapshot;
    }

    private static void executeScript(Connection c, String script) throws SQLException {
        for (String sql : SqlScriptSplitter.split(script)) execute(c, sql);
    }

    private static void execute(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private static int queryInt(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            assertTrue(rs.next(), "查询无结果: " + sql);
            return rs.getInt(1);
        }
    }

    private static String queryString(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            assertTrue(rs.next(), "查询无结果: " + sql);
            return rs.getString(1);
        }
    }

    private static String readResource(String path) throws IOException {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        if (loader == null) loader = SqliteManualUpgradeScriptTest.class.getClassLoader();
        try (InputStream in = loader.getResourceAsStream(path)) {
            if (in == null) throw new IllegalStateException("classpath 缺少资源: " + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}

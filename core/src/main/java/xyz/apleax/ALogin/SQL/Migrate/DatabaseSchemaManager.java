package xyz.apleax.ALogin.SQL.Migrate;

import lombok.extern.slf4j.Slf4j;
import org.noear.solon.core.util.ResourceUtil;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 启动建表与结构版本迁移（MySQL / SQL Server / SQLite）。
 * <p>
 * 最新完整结构由 {@code SQL/<dialect>/*.sql} 负责新库建表；已有的老库按
 * {@code data_version} 逐版本执行固定、可重入的迁移步骤。
 *
 * @author Apleax
 */
@Slf4j
public class DatabaseSchemaManager {
    /**
     * 当前程序支持的最新结构版本
     */
    public static final int LATEST_SCHEMA_VERSION = 6;
    /**
     * MySQL / SQL Server 的迁移互斥锁名
     */
    public static final String MIGRATION_LOCK_NAME = "alogin_schema_migration";
    private static final int DEFAULT_LOCK_TIMEOUT_SECONDS = 30;
    private static final List<String> ACCOUNT_TWO_FACTOR_COLUMNS = List.of(
            "account", "credential_id", "secret_ciphertext", "key_version", "last_used_step", "created_at", "updated_at",
            "enabled");
    /**
     * v5 时代的 account_two_factor 列集合（无 enabled）。v4 半应用库可能已由旧版 DDL 建出这种表，
     * 允许它通过 v5 校验，再由 v6 统一补 enabled 列并重新严格校验。
     */
    private static final List<String> ACCOUNT_TWO_FACTOR_V5_COLUMNS = List.of(
            "account", "credential_id", "secret_ciphertext", "key_version", "last_used_step", "created_at", "updated_at");
    private static final List<String> TWO_FACTOR_ENROLLMENT_COLUMNS = List.of(
            "account", "credential_id", "secret_ciphertext", "key_version", "expires_at", "created_at");

    private final DatabaseDialect dialect;
    private final int lockTimeoutSeconds;

    public DatabaseSchemaManager(String choose) {
        this(DatabaseDialect.fromKey(choose), DEFAULT_LOCK_TIMEOUT_SECONDS);
    }

    public DatabaseSchemaManager(DatabaseDialect dialect, int lockTimeoutSeconds) {
        this.dialect = dialect;
        this.lockTimeoutSeconds = lockTimeoutSeconds;
    }

    /**
     * 在迁移锁/写锁内完成：检测库状态 → 补齐缺失表（最新完整结构）→ 按版本执行老库迁移。
     * 建表与版本迁移共用同一把锁，避免多实例同时首启时在无锁的建表阶段撞车。
     */
    public void bootstrap(DataSource dataSource) {
        try (Connection connection = dataSource.getConnection()) {
            if (dialect == DatabaseDialect.SQLITE) {
                inSqliteImmediateTransaction(connection, "数据库结构初始化或迁移", () -> {
                    validateStoredVersionBeforeInitialization(connection);
                    boolean newDatabase = !tableExists(connection, "account");
                    initializeTables(connection, true);
                    runMigrations(connection, newDatabase);
                });
                return;
            }
            boolean locked = false;
            try {
                locked = acquireNamedLock(connection);
                if (!locked) throw lockUnavailable();
                validateStoredVersionBeforeInitialization(connection);
                boolean newDatabase = !tableExists(connection, "account");
                initializeTables(connection);
                runMigrations(connection, newDatabase);
            } catch (SQLException e) {
                throw failure("获取迁移锁 / 初始化数据库结构", e);
            } finally {
                if (locked) releaseNamedLock(connection);
            }
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("数据库结构初始化或迁移失败: " + rootMessage(e), e);
        }
    }

    /**
     * 对不存在的表执行 {@code SQL/<dialect>/<table>.sql}；已存在的表不执行任何 DDL。
     */
    public void initializeTables(Connection connection) {
        initializeTables(connection, false);
    }

    /**
     * @param insideTransaction SQLite bootstrap 已在 {@code BEGIN IMMEDIATE} 事务内，脚本不能再切换提交模式
     */
    private void initializeTables(Connection connection, boolean insideTransaction) {
        try {
            List<String> resources = new ArrayList<>(ResourceUtil.scanResources("classpath:SQL/" + dialect.key() + "/*"));
            resources.sort(String::compareTo);
            for (String resource : resources) {
                int slash = resource.lastIndexOf('/');
                int dot = resource.lastIndexOf('.');
                if (slash < 0 || dot <= slash) continue;
                String table = resource.substring(slash + 1, dot);
                if (tableExists(connection, table)) continue;
                String script = ResourceUtil.getResourceAsString(resource);
                if (insideTransaction) executeScript(connection, script);
                else executeScriptAtomically(connection, script);
                log.info("Initialize {} table of {}", table, dialect.key());
            }
        } catch (Exception e) {
            throw new IllegalStateException(initializationFailureMessage(e), e);
        }
    }

    /**
     * 按 {@code data_version} 执行老库迁移；新库直接写入最新版本，版本超前拒绝启动。
     */
    public void migrate(Connection connection, boolean wasNewDatabase) {
        if (dialect == DatabaseDialect.SQLITE) {
            migrateSqlite(connection, wasNewDatabase);
            return;
        }
        boolean locked = false;
        try {
            locked = acquireNamedLock(connection);
            if (!locked) throw lockUnavailable();
            runMigrations(connection, wasNewDatabase);
        } catch (SQLException e) {
            throw failure("获取迁移锁 / 读取版本", e);
        } finally {
            if (locked) releaseNamedLock(connection);
        }
    }

    private IllegalStateException lockUnavailable() {
        return new IllegalStateException("无法获取数据库迁移锁 " + MIGRATION_LOCK_NAME + "（" + lockTimeoutSeconds
                + " 秒内被其他实例占用）；为避免并发迁移已中止启动，请稍后重启。");
    }

    @FunctionalInterface
    private interface SqlWork {
        void run() throws SQLException;
    }

    /**
     * 在 SQLite {@code BEGIN IMMEDIATE} 写事务内执行一组结构操作；失败时整体回滚。
     */
    private void inSqliteImmediateTransaction(Connection connection, String failureStage, SqlWork work) {
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA busy_timeout = " + (lockTimeoutSeconds * 1000L));
            statement.execute("BEGIN IMMEDIATE");
        } catch (SQLException e) {
            throw failure("获取 SQLite 写锁（数据库可能被其他进程占用）", e);
        }
        boolean committed = false;
        try {
            work.run();
            try (Statement statement = connection.createStatement()) {
                statement.execute("COMMIT");
            }
            committed = true;
        } catch (SQLException e) {
            throw failure(failureStage, e);
        } finally {
            if (!committed) {
                try (Statement statement = connection.createStatement()) {
                    statement.execute("ROLLBACK");
                } catch (SQLException rollbackError) {
                    log.debug("回滚 SQLite 迁移事务失败: {}", rollbackError.getMessage());
                }
            }
        }
    }

    private void migrateSqlite(Connection connection, boolean wasNewDatabase) {
        inSqliteImmediateTransaction(connection, "数据库结构迁移", () -> runMigrations(connection, wasNewDatabase));
    }

    private void runMigrations(Connection connection, boolean wasNewDatabase) throws SQLException {
        ensureDataVersionTable(connection);
        Integer stored = readVersion(connection);
        if (stored == null) {
            int initial = wasNewDatabase ? LATEST_SCHEMA_VERSION : 1;
            insertVersion(connection, initial);
            stored = initial;
            log.info("数据库结构版本初始化: {}（{}）", initial, wasNewDatabase ? "新库" : "存量库基线");
        }
        validateStoredVersion(stored);
        if (stored == LATEST_SCHEMA_VERSION) {
            log.debug("数据库结构已是版本 {}，无需迁移", stored);
            return;
        }
        for (int target = stored + 1; target <= LATEST_SCHEMA_VERSION; target++) {
            applyStep(connection, target);
            updateVersion(connection, target);
            log.info("数据库结构迁移完成: v{} -> v{}", target - 1, target);
        }
    }

    /**
     * 在建表/迁移前先拒绝超前或非法版本：不能对高于本程序支持的库补建/改写任何表。
     */
    private void validateStoredVersionBeforeInitialization(Connection connection) throws SQLException {
        if (!tableExists(connection, "data_version")) return;
        Integer stored = readVersion(connection);
        if (stored != null) validateStoredVersion(stored);
    }

    private void validateStoredVersion(int stored) {
        if (stored < 1) {
            throw new IllegalStateException("data_version.version=" + stored + " 非法（必须 >= 1），拒绝启动。");
        }
        if (stored > LATEST_SCHEMA_VERSION) {
            throw new IllegalStateException("数据库结构版本 " + stored + " 高于当前程序支持的最新版本 " + LATEST_SCHEMA_VERSION
                    + "（可能是旧版程序连接了已升级的数据库）；拒绝启动，避免旧代码破坏新结构。");
        }
    }

    private void applyStep(Connection connection, int version) {
        try {
            switch (version) {
                case 2 -> migrateV2(connection);
                case 3 -> migrateV3(connection);
                case 4 -> migrateV4(connection);
                case 5 -> migrateV5(connection);
                case 6 -> migrateV6(connection);
                default -> throw new IllegalStateException("未定义的数据库结构迁移版本: " + version);
            }
        } catch (Exception e) {
            String hint = isDdlPermissionError(e) ? manualMigrationHint(LATEST_SCHEMA_VERSION) : "";
            String message = "数据库结构迁移失败 [版本 " + version + " / " + stepName(version) + "]: "
                    + rootMessage(e) + hint;
            throw new IllegalStateException(message, e);
        }
    }

    private void migrateV2(Connection connection) throws SQLException {
        if (!tableExists(connection, "player_playtime")) {
            executeCreateScript(connection, createPlayerPlaytimeSql());
        }
        if (!tableExists(connection, "playtime_session")) {
            // SQLite / SQL Server 的脚本含建表 + 两条二级索引；SQLite 已在迁移事务内，SQL Server 按脚本单事务执行
            executeCreateScript(connection, createPlaytimeSessionSql());
        }
        verifyColumns(connection, "player_playtime",
                List.of("account", "mc_uuid", "playtime_ms", "updated_at"));
        verifyColumns(connection, "playtime_session",
                List.of("session_id", "account", "mc_uuid", "server_id", "started_at",
                        "last_heartbeat_at", "ended_at", "counted_ms", "created_at"));
    }

    /**
     * 迁移步骤内重建缺失表：SQLite 在外层 BEGIN IMMEDIATE 事务中直接逐条执行；其它方言按脚本单事务，避免中途失败留下半套索引。
     */
    private void executeCreateScript(Connection connection, String script) throws SQLException {
        if (dialect == DatabaseDialect.SQLITE) executeScript(connection, script);
        else executeScriptAtomically(connection, script);
    }

    private void migrateV3(Connection connection) throws SQLException {
        if (!tableExists(connection, "account_login_state")) {
            execute(connection, createAccountLoginStateSql());
        }
        verifyColumns(connection, "account_login_state",
                List.of("account", "last_login_ip", "last_login_time", "updated_at"));
        if (isLoginStateBackfillComplete(connection)) return;
        backfillLoginState(connection, System.currentTimeMillis());
        if (!isLoginStateBackfillComplete(connection)) {
            throw new IllegalStateException("account_login_state 回填校验失败：存在账号缺少登录态行，或 last_login_ip 与原 account.last_login_ip 不一致");
        }
    }

    private void migrateV4(Connection connection) throws SQLException {
        if (!tableExists(connection, "skin")) {
            throw new IllegalStateException("缺少 skin 表，无法升级到 v4");
        }
        if (!columnExists(connection, "skin", "properties")) {
            execute(connection, alterSkinAddPropertiesSql());
        }
        if (!columnExists(connection, "skin", "properties")) {
            throw new IllegalStateException("skin.properties 列添加后仍未检测到");
        }
        if (unfilledSkinPropertiesCount(connection) == 0) return;
        execute(connection, backfillSkinPropertiesSql());
        if (unfilledSkinPropertiesCount(connection) != 0) {
            throw new IllegalStateException("skin.properties 回填校验失败：仍有可回填行未写入");
        }
    }

    /**
     * v5：TOTP 双因素认证表（account_two_factor、two_factor_enrollment）。
     * 表不存在才按内置最新 DDL 建表；同名表已存在时逐项校验列集合、主键和外键，
     * 任何与最新结构不一致的半应用状态都拒绝并保持版本不升，不能把“表已存在”当作已完成。
     * account_two_factor 额外接受 v5 时代不含 enabled 的旧列集合（升级流程随后必会执行 v6），
     * 其余偏差照旧拒绝。
     */
    private void migrateV5(Connection connection) throws SQLException {
        ensureAccountTwoFactorTable(connection);
        ensureTwoFactorTable(connection, "two_factor_enrollment", TWO_FACTOR_ENROLLMENT_COLUMNS, createTwoFactorEnrollmentSql());
    }

    private void ensureAccountTwoFactorTable(Connection connection) throws SQLException {
        if (!tableExists(connection, "account_two_factor")) {
            executeCreateScript(connection, createAccountTwoFactorSql());
        }
        List<String> actualColumns = tableColumns(connection, "account_two_factor");
        if (!sameColumnSet(actualColumns, ACCOUNT_TWO_FACTOR_COLUMNS)
                && !sameColumnSet(actualColumns, ACCOUNT_TWO_FACTOR_V5_COLUMNS)) {
            verifyColumnsExactly(connection, "account_two_factor", ACCOUNT_TWO_FACTOR_COLUMNS);
        }
        verifyPrimaryKey(connection, "account_two_factor", List.of("account"));
        verifyForeignKey(connection, "account_two_factor", List.of("account"), "account", List.of("account"));
    }

    /**
     * v6：account_two_factor 增加 enabled 启停列（保留绑定凭据，关闭验证不再删除行）。
     * <ul>
     *     <li>表不存在：直接拒绝（经 bootstrap 启动时 initializeTables 已按最新结构补建缺失表；直接 migrate 则不会静默跳过）；</li>
     *     <li>旧 v5 列集合（无 enabled）：先校验主键/外键，再用单条 ALTER 追加 NOT NULL DEFAULT 1/TRUE 的 enabled，
     *         已有行由默认值回填为启用，不逐行 UPDATE 改写；</li>
     *     <li>已含 enabled 的最新列集合（如上次已加列但版本号未写入）：只做严格校验，不改写任何行，
     *         保留已有的 enabled=false；</li>
     *     <li>其它列集合/主键/外键异常：在 ALTER 之前拒绝，版本保持 5，修复后可重试。</li>
     * </ul>
     */
    private void migrateV6(Connection connection) throws SQLException {
        if (!tableExists(connection, "account_two_factor")) {
            throw new IllegalStateException("缺少 account_two_factor 表，无法升级到 v6");
        }
        boolean legacyV5Columns = sameColumnSet(tableColumns(connection, "account_two_factor"), ACCOUNT_TWO_FACTOR_V5_COLUMNS);
        if (!legacyV5Columns) {
            verifyColumnsExactly(connection, "account_two_factor", ACCOUNT_TWO_FACTOR_COLUMNS);
            verifyPrimaryKey(connection, "account_two_factor", List.of("account"));
            verifyForeignKey(connection, "account_two_factor", List.of("account"), "account", List.of("account"));
            return;
        }
        // 先校验主键/外键再 ALTER：结构或约束不合法时不对旧表做任何改动
        verifyPrimaryKey(connection, "account_two_factor", List.of("account"));
        verifyForeignKey(connection, "account_two_factor", List.of("account"), "account", List.of("account"));
        execute(connection, alterAccountTwoFactorAddEnabledSql());
        if (!columnExists(connection, "account_two_factor", "enabled")) {
            throw new IllegalStateException("account_two_factor.enabled 列添加后仍未检测到");
        }
        verifyColumnsExactly(connection, "account_two_factor", ACCOUNT_TWO_FACTOR_COLUMNS);
    }

    private void ensureTwoFactorTable(Connection connection, String table, List<String> expectedColumns, String createSql)
            throws SQLException {
        if (!tableExists(connection, table)) {
            executeCreateScript(connection, createSql);
        }
        verifyColumnsExactly(connection, table, expectedColumns);
        verifyPrimaryKey(connection, table, List.of("account"));
        verifyForeignKey(connection, table, List.of("account"), "account", List.of("account"));
    }

    private boolean isLoginStateBackfillComplete(Connection connection) throws SQLException {
        return missingAccountStateCount(connection) == 0 && loginIpMismatchCount(connection) == 0;
    }

    private int missingAccountStateCount(Connection connection) throws SQLException {
        return queryInt(connection, "SELECT COUNT(*) FROM account a WHERE NOT EXISTS "
                + "(SELECT 1 FROM account_login_state s WHERE s.account = a.account)");
    }

    private int loginIpMismatchCount(Connection connection) throws SQLException {
        return queryInt(connection, """
                SELECT COUNT(*)
                  FROM account a
                  JOIN account_login_state s ON s.account = a.account
                 WHERE (s.last_login_ip IS NULL AND NULLIF(a.last_login_ip, '') IS NOT NULL)
                    OR (s.last_login_ip IS NOT NULL AND NULLIF(a.last_login_ip, '') IS NULL)
                    OR (s.last_login_ip IS NOT NULL AND NULLIF(a.last_login_ip, '') IS NOT NULL
                        AND s.last_login_ip <> NULLIF(a.last_login_ip, ''))
                """);
    }

    private void backfillLoginState(Connection connection, long nowMillis) throws SQLException {
        String sql = switch (dialect) {
            case MYSQL -> """
                    INSERT IGNORE INTO account_login_state (account, last_login_ip, last_login_time, updated_at)
                    SELECT account, NULLIF(last_login_ip, ''), NULL, ?
                      FROM account
                    """;
            case SQLITE -> """
                    INSERT OR IGNORE INTO account_login_state (account, last_login_ip, last_login_time, updated_at)
                    SELECT account, NULLIF(last_login_ip, ''), NULL, ?
                      FROM account
                    """;
            case SQLSERVER -> """
                    INSERT INTO account_login_state (account, last_login_ip, last_login_time, updated_at)
                    SELECT a.account, NULLIF(a.last_login_ip, ''), NULL, ?
                      FROM account a
                     WHERE NOT EXISTS (SELECT 1 FROM account_login_state s WHERE s.account = a.account)
                    """;
        };
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, nowMillis);
            statement.executeUpdate();
        }
    }

    private int unfilledSkinPropertiesCount(Connection connection) throws SQLException {
        return queryInt(connection, """
                SELECT COUNT(*)
                  FROM skin s
                  JOIN account a ON a.mc_uuid = s.mc_uuid
                 WHERE s.properties IS NULL
                   AND a.properties IS NOT NULL
                """);
    }

    private String backfillSkinPropertiesSql() {
        return switch (dialect) {
            case MYSQL -> """
                    UPDATE skin s
                      JOIN account a ON a.mc_uuid = s.mc_uuid
                       SET s.properties = a.properties
                     WHERE s.properties IS NULL
                       AND a.properties IS NOT NULL
                    """;
            case SQLSERVER -> """
                    UPDATE s
                       SET s.properties = a.properties
                      FROM skin s
                      INNER JOIN account a ON a.mc_uuid = s.mc_uuid
                     WHERE s.properties IS NULL
                       AND a.properties IS NOT NULL
                    """;
            case SQLITE -> """
                    UPDATE skin
                       SET properties = (SELECT a.properties FROM account a WHERE a.mc_uuid = skin.mc_uuid)
                     WHERE properties IS NULL
                       AND EXISTS (SELECT 1 FROM account a
                                    WHERE a.mc_uuid = skin.mc_uuid AND a.properties IS NOT NULL)
                    """;
        };
    }

    private String alterSkinAddPropertiesSql() {
        return switch (dialect) {
            case MYSQL -> "ALTER TABLE `skin` ADD COLUMN `properties` varchar(2000) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci DEFAULT NULL COMMENT '当前皮肤 textures 的 value/signature（原 account.properties）' AFTER `avatar`";
            case SQLSERVER -> "ALTER TABLE skin ADD properties NVARCHAR(2000) NULL";
            case SQLITE -> "ALTER TABLE skin ADD COLUMN properties TEXT NULL";
        };
    }

    private void ensureDataVersionTable(Connection connection) throws SQLException {
        if (!tableExists(connection, "data_version")) {
            execute(connection, createDataVersionSql());
        }
        verifyColumns(connection, "data_version", List.of("id", "version"));
    }

    private Integer readVersion(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT version FROM data_version WHERE id = 1");
             ResultSet rs = statement.executeQuery()) {
            if (!rs.next()) return null;
            int version = rs.getInt(1);
            if (rs.wasNull()) throw new IllegalStateException("data_version.version 为空，拒绝启动。");
            return version;
        }
    }

    private void insertVersion(Connection connection, int version) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("INSERT INTO data_version (id, version) VALUES (1, ?)")) {
            statement.setInt(1, version);
            statement.executeUpdate();
        }
    }

    private void updateVersion(Connection connection, int version) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("UPDATE data_version SET version = ? WHERE id = 1")) {
            statement.setInt(1, version);
            int rows = statement.executeUpdate();
            if (rows != 1) {
                throw new IllegalStateException("data_version 版本更新失败：期望更新 1 行，实际 " + rows + " 行");
            }
        }
    }

    /**
     * 表是否存在（限定当前库/默认 schema）。
     */
    public boolean tableExists(Connection connection, String table) throws SQLException {
        return switch (dialect) {
            case MYSQL -> queryInt(connection,
                    "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?",
                    table) > 0;
            case SQLSERVER -> queryInt(connection,
                    "SELECT CASE WHEN OBJECT_ID(?, N'U') IS NULL THEN 0 ELSE 1 END", table) > 0;
            case SQLITE -> queryInt(connection,
                    "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = ?", table) > 0;
        };
    }

    private boolean columnExists(Connection connection, String table, String column) throws SQLException {
        return switch (dialect) {
            case MYSQL -> queryInt(connection,
                    "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = ?",
                    table, column) > 0;
            case SQLSERVER -> queryInt(connection,
                    "SELECT CASE WHEN COL_LENGTH(?, ?) IS NULL THEN 0 ELSE 1 END", table, column) > 0;
            case SQLITE -> queryInt(connection,
                    "SELECT COUNT(*) FROM pragma_table_info(?) WHERE name = ?", table, column) > 0;
        };
    }

    private void verifyColumns(Connection connection, String table, List<String> columns) throws SQLException {
        if (!tableExists(connection, table)) {
            throw new IllegalStateException("缺少数据表 " + table);
        }
        for (String column : columns) {
            if (!columnExists(connection, table, column)) {
                throw new IllegalStateException("数据表 " + table + " 缺少列 " + column);
            }
        }
    }

    private List<String> tableColumns(Connection connection, String table) throws SQLException {
        return switch (dialect) {
            case MYSQL -> queryStrings(connection,
                    "SELECT COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? ORDER BY ORDINAL_POSITION",
                    table);
            case SQLSERVER -> queryStrings(connection,
                    "SELECT c.name FROM sys.columns c WHERE c.object_id = OBJECT_ID(?, N'U') ORDER BY c.column_id", table);
            case SQLITE -> queryStrings(connection, "SELECT name FROM pragma_table_info(?) ORDER BY cid", table);
        };
    }

    /**
     * 列集合必须与最新结构完全一致：缺少列、存在多余列都拒绝，避免“同名表结构不对”被当成已迁移。
     */
    private void verifyColumnsExactly(Connection connection, String table, List<String> expectedColumns) throws SQLException {
        List<String> actualColumns = tableColumns(connection, table);
        List<String> missing = new ArrayList<>();
        for (String column : expectedColumns) if (!actualColumns.contains(column)) missing.add(column);
        List<String> unexpected = new ArrayList<>();
        for (String column : actualColumns) if (!expectedColumns.contains(column)) unexpected.add(column);
        if (missing.isEmpty() && unexpected.isEmpty()) return;
        StringBuilder detail = new StringBuilder();
        if (!missing.isEmpty()) detail.append("缺少列 ").append(missing);
        if (!unexpected.isEmpty()) {
            if (!detail.isEmpty()) detail.append("；");
            detail.append("存在多余列 ").append(unexpected);
        }
        throw new IllegalStateException("数据表 " + table + " 列集合与最新结构不一致：" + detail);
    }

    private static boolean sameColumnSet(List<String> actualColumns, List<String> expectedColumns) {
        return actualColumns.size() == expectedColumns.size() && actualColumns.containsAll(expectedColumns);
    }

    private void verifyPrimaryKey(Connection connection, String table, List<String> expectedColumns) throws SQLException {
        List<String> actualColumns = switch (dialect) {
            case MYSQL -> queryStrings(connection,
                    "SELECT COLUMN_NAME FROM information_schema.KEY_COLUMN_USAGE WHERE TABLE_SCHEMA = DATABASE() "
                            + "AND TABLE_NAME = ? AND CONSTRAINT_NAME = 'PRIMARY' ORDER BY ORDINAL_POSITION", table);
            case SQLSERVER -> queryStrings(connection,
                    "SELECT c.name FROM sys.indexes i "
                            + "JOIN sys.index_columns ic ON ic.object_id = i.object_id AND ic.index_id = i.index_id "
                            + "JOIN sys.columns c ON c.object_id = ic.object_id AND c.column_id = ic.column_id "
                            + "WHERE i.object_id = OBJECT_ID(?, N'U') AND i.is_primary_key = 1 AND ic.is_included_column = 0 "
                            + "ORDER BY ic.key_ordinal", table);
            case SQLITE -> queryStrings(connection, "SELECT name FROM pragma_table_info(?) WHERE pk > 0 ORDER BY pk", table);
        };
        if (!actualColumns.equals(expectedColumns)) {
            throw new IllegalStateException("数据表 " + table + " 主键与最新结构不一致：期望 " + expectedColumns
                    + "，实际 " + actualColumns);
        }
    }

    private void verifyForeignKey(Connection connection, String table, List<String> columns, String refTable,
                                  List<String> refColumns) throws SQLException {
        List<String> actual = foreignKeySignatures(connection, table);
        String expected = "(" + String.join(",", columns) + ")->" + refTable + "(" + String.join(",", refColumns)
                + ")|del=cascade|upd=cascade";
        if (!actual.contains(expected)) {
            throw new IllegalStateException("数据表 " + table + " 缺少指向 " + refTable + "(" + String.join(",", refColumns)
                    + ") 的 ON DELETE CASCADE ON UPDATE CASCADE 外键（列 " + String.join(",", columns) + "）；实际外键: " + actual);
        }
    }

    private List<String> foreignKeySignatures(Connection connection, String table) throws SQLException {
        Map<String, List<String>> columnsByKey = new LinkedHashMap<>();
        Map<String, List<String>> refColumnsByKey = new LinkedHashMap<>();
        Map<String, String> refTableByKey = new LinkedHashMap<>();
        Map<String, String> rulesByKey = new LinkedHashMap<>();
        if (dialect == DatabaseDialect.SQLITE) {
            // 表名来自本类内置常量；SQLite 的 PRAGMA 不接受绑定参数
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery("PRAGMA foreign_key_list(" + table + ")")) {
                while (rs.next()) {
                    collectForeignKeyRow(columnsByKey, refColumnsByKey, refTableByKey, rulesByKey,
                            "fk#" + rs.getInt("id"), rs.getString("from"), rs.getString("table"), rs.getString("to"),
                            rs.getString("on_update"), rs.getString("on_delete"));
                }
            }
        } else {
            String sql = dialect == DatabaseDialect.MYSQL ? """
                    SELECT k.CONSTRAINT_NAME, k.COLUMN_NAME, k.REFERENCED_TABLE_NAME, k.REFERENCED_COLUMN_NAME,
                           rc.UPDATE_RULE, rc.DELETE_RULE
                      FROM information_schema.KEY_COLUMN_USAGE k
                      JOIN information_schema.REFERENTIAL_CONSTRAINTS rc
                        ON rc.CONSTRAINT_SCHEMA = k.CONSTRAINT_SCHEMA
                       AND rc.CONSTRAINT_NAME = k.CONSTRAINT_NAME
                       AND rc.TABLE_NAME = k.TABLE_NAME
                     WHERE k.TABLE_SCHEMA = DATABASE()
                       AND k.TABLE_NAME = ?
                       AND k.REFERENCED_TABLE_NAME IS NOT NULL
                     ORDER BY k.CONSTRAINT_NAME, k.ORDINAL_POSITION
                    """ : """
                    SELECT fk.name, cp.name, tr.name, cr.name, fk.update_referential_action_desc, fk.delete_referential_action_desc
                      FROM sys.foreign_keys fk
                      JOIN sys.foreign_key_columns fkc ON fkc.constraint_object_id = fk.object_id
                      JOIN sys.columns cp ON cp.object_id = fkc.parent_object_id AND cp.column_id = fkc.parent_column_id
                      JOIN sys.tables tr ON tr.object_id = fk.referenced_object_id
                      JOIN sys.columns cr ON cr.object_id = fkc.referenced_object_id AND cr.column_id = fkc.referenced_column_id
                     WHERE fk.parent_object_id = OBJECT_ID(?, N'U')
                     ORDER BY fk.name, fkc.constraint_column_id
                    """;
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, table);
                try (ResultSet rs = statement.executeQuery()) {
                    while (rs.next()) {
                        collectForeignKeyRow(columnsByKey, refColumnsByKey, refTableByKey, rulesByKey,
                                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6));
                    }
                }
            }
        }
        List<String> signatures = new ArrayList<>();
        for (Map.Entry<String, List<String>> entry : columnsByKey.entrySet()) {
            String key = entry.getKey();
            signatures.add("(" + String.join(",", entry.getValue()) + ")->" + refTableByKey.get(key) + "("
                    + String.join(",", refColumnsByKey.get(key)) + ")|" + rulesByKey.get(key));
        }
        return signatures;
    }

    private void collectForeignKeyRow(Map<String, List<String>> columnsByKey, Map<String, List<String>> refColumnsByKey,
                                      Map<String, String> refTableByKey, Map<String, String> rulesByKey, String key,
                                      String column, String refTable, String refColumn, String updateRule, String deleteRule) {
        columnsByKey.computeIfAbsent(key, ignored -> new ArrayList<>()).add(lowerOrEmpty(column));
        refColumnsByKey.computeIfAbsent(key, ignored -> new ArrayList<>()).add(lowerOrEmpty(refColumn));
        refTableByKey.putIfAbsent(key, lowerOrEmpty(refTable));
        rulesByKey.putIfAbsent(key, "del=" + lowerOrEmpty(deleteRule) + "|upd=" + lowerOrEmpty(updateRule));
    }

    private List<String> queryStrings(Connection connection, String sql, Object... params) throws SQLException {
        List<String> values = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) statement.setObject(i + 1, params[i]);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) values.add(lowerOrEmpty(rs.getString(1)));
            }
        }
        return values;
    }

    private static String lowerOrEmpty(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }

    private void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private int queryInt(Connection connection, String sql, Object... params) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                statement.setObject(i + 1, params[i]);
            }
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private boolean acquireNamedLock(Connection connection) throws SQLException {
        if (dialect == DatabaseDialect.MYSQL) {
            try (PreparedStatement statement = connection.prepareStatement("SELECT GET_LOCK(?, ?)")) {
                statement.setString(1, MIGRATION_LOCK_NAME);
                statement.setInt(2, lockTimeoutSeconds);
                try (ResultSet rs = statement.executeQuery()) {
                    if (!rs.next()) return false;
                    Object value = rs.getObject(1);
                    return value instanceof Number number && number.intValue() == 1;
                }
            }
        }
        if (dialect == DatabaseDialect.SQLSERVER) {
            String sql = "DECLARE @res INT; EXEC @res = sp_getapplock @Resource = N'" + MIGRATION_LOCK_NAME
                    + "', @LockMode = 'Exclusive', @LockOwner = 'Session', @LockTimeout = "
                    + (lockTimeoutSeconds * 1000) + "; SELECT @res AS lock_result;";
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(sql)) {
                return rs.next() && rs.getInt(1) >= 0;
            }
        }
        return true;
    }

    private void releaseNamedLock(Connection connection) {
        try {
            if (dialect == DatabaseDialect.MYSQL) {
                try (PreparedStatement statement = connection.prepareStatement("SELECT RELEASE_LOCK(?)")) {
                    statement.setString(1, MIGRATION_LOCK_NAME);
                    statement.executeQuery().close();
                }
            } else if (dialect == DatabaseDialect.SQLSERVER) {
                try (Statement statement = connection.createStatement()) {
                    statement.execute("EXEC sp_releaseapplock @Resource = N'" + MIGRATION_LOCK_NAME
                            + "', @LockOwner = 'Session'");
                }
            }
        } catch (SQLException e) {
            log.warn("释放数据库迁移锁失败: {}", e.getMessage());
        }
    }

    /**
     * 逐条执行脚本，不改变连接的提交模式（供已在事务内的迁移步骤调用）
     */
    private void executeScript(Connection connection, String script) throws SQLException {
        List<String> statements = SqlScriptSplitter.split(script);
        if (statements.isEmpty()) return;
        try (Statement statement = connection.createStatement()) {
            for (String sql : statements) statement.execute(sql);
        }
    }

    /**
     * 建表脚本按单文件事务执行：多语句脚本中途失败可回滚，避免只建了表却缺索引（SQLite / SQL Server 的 DDL 可回滚）。
     */
    private void executeScriptAtomically(Connection connection, String script) throws SQLException {
        List<String> statements = SqlScriptSplitter.split(script);
        if (statements.isEmpty()) return;
        if (statements.size() == 1) {
            execute(connection, statements.getFirst());
            return;
        }
        boolean autoCommit = connection.getAutoCommit();
        if (!autoCommit) {
            try (Statement statement = connection.createStatement()) {
                for (String sql : statements) statement.execute(sql);
            }
            return;
        }
        connection.setAutoCommit(false);
        try {
            try (Statement statement = connection.createStatement()) {
                for (String sql : statements) statement.execute(sql);
            }
            connection.commit();
        } catch (SQLException e) {
            rollbackQuietly(connection, e);
            throw e;
        } catch (RuntimeException e) {
            rollbackQuietly(connection, e);
            throw e;
        } finally {
            try {
                connection.setAutoCommit(true);
            } catch (SQLException e) {
                log.debug("恢复自动提交失败: {}", e.getMessage());
            }
        }
    }

    private void rollbackQuietly(Connection connection, Throwable primary) {
        try {
            connection.rollback();
        } catch (SQLException rollbackError) {
            primary.addSuppressed(rollbackError);
        }
    }

    private IllegalStateException failure(String stage, SQLException e) {
        String hint = isDdlPermissionError(e) ? manualMigrationHint(LATEST_SCHEMA_VERSION) : "";
        return new IllegalStateException("数据库结构迁移失败 [" + stage + "]: " + rootMessage(e) + hint, e);
    }

    private String initializationFailureMessage(Exception e) {
        if (isDdlPermissionError(e)) {
            return "数据库表初始化失败：当前数据库账号缺少 CREATE / ALTER / INDEX 等 DDL 权限。" + manualMigrationHint(LATEST_SCHEMA_VERSION)
                    + " 原始错误: " + rootMessage(e);
        }
        return "数据库表初始化失败: " + rootMessage(e);
    }

    private String manualMigrationHint(int version) {
        return "请让 DBA 执行 SQL/migration/" + dialect.key() + "/manual-upgrade.sql 手工迁移（新空库请按 SQL/" + dialect.key()
                + "/*.sql 手工建表），并把 data_version.version 置为 " + version + " 后重启。";
    }

    private boolean isDdlPermissionError(Throwable throwable) {
        for (Throwable c = throwable; c != null; c = c.getCause()) {
            if (c instanceof SQLException sqlException) {
                int code = sqlException.getErrorCode();
                if (dialect == DatabaseDialect.MYSQL && (code == 1044 || code == 1142 || code == 1227 || code == 1290)) return true;
                if (dialect == DatabaseDialect.SQLSERVER && (code == 229 || code == 262 || code == 2760 || code == 15247)) return true;
                if (dialect == DatabaseDialect.SQLITE && (code == 3 || code == 8)) return true;
            }
            String message = c.getMessage();
            if (message != null) {
                String lower = message.toLowerCase(Locale.ROOT);
                if (lower.contains("command denied") || lower.contains("permission was denied")
                        || lower.contains("permission denied") || lower.contains("access denied")
                        || lower.contains("readonly") || lower.contains("read-only")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String stepName(int version) {
        return switch (version) {
            case 2 -> "游玩时间表";
            case 3 -> "账号登录态表";
            case 4 -> "皮肤属性列";
            case 5 -> "双因素认证表";
            case 6 -> "双因素启停列";
            default -> "未知步骤";
        };
    }

    private static String rootMessage(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null && current.getCause() != current) current = current.getCause();
        return current.getMessage() == null ? current.toString() : current.getMessage();
    }

    private String createDataVersionSql() {
        return switch (dialect) {
            case MYSQL -> """
                    CREATE TABLE `data_version`
                    (
                        `id`      TINYINT NOT NULL COMMENT '固定为 1，只允许一行',
                        `version` INT     NOT NULL COMMENT '当前已应用到的结构版本',
                        PRIMARY KEY (`id`)
                    ) ENGINE = InnoDB
                      DEFAULT CHARSET = utf8mb4
                      COLLATE = utf8mb4_0900_ai_ci
                    """;
            case SQLSERVER -> """
                    CREATE TABLE data_version
                    (
                        id      TINYINT NOT NULL,
                        version INT     NOT NULL,
                        CONSTRAINT pk_data_version PRIMARY KEY (id),
                        CONSTRAINT ck_data_version_single_row CHECK (id = 1)
                    )
                    """;
            case SQLITE -> """
                    CREATE TABLE data_version
                    (
                        id      INTEGER NOT NULL CHECK (id = 1),
                        version INTEGER NOT NULL,
                        CONSTRAINT pk_data_version PRIMARY KEY (id)
                    )
                    """;
        };
    }

    private String createPlayerPlaytimeSql() {
        return switch (dialect) {
            case MYSQL -> """
                    CREATE TABLE `player_playtime`
                    (
                        `account`     varchar(8)      NOT NULL COMMENT '账号',
                        `mc_uuid`     varchar(38)     NOT NULL COMMENT '游戏内 UUID（与 account.mc_uuid 同值）',
                        `playtime_ms` bigint unsigned NOT NULL DEFAULT 0 COMMENT '累计游玩时间（毫秒，含挂机）',
                        `updated_at`  bigint          NOT NULL COMMENT '最后更新时间（epoch 毫秒）',
                        PRIMARY KEY (`account`),
                        UNIQUE KEY `uk_player_playtime_uuid` (`mc_uuid`),
                        CONSTRAINT `fk_player_playtime_account` FOREIGN KEY (`account`) REFERENCES `account` (`account`)
                            ON DELETE CASCADE ON UPDATE CASCADE
                    ) ENGINE = InnoDB
                      DEFAULT CHARSET = utf8mb4
                      COLLATE = utf8mb4_0900_ai_ci
                    """;
            case SQLSERVER -> """
                    CREATE TABLE player_playtime
                    (
                        account     NVARCHAR(8) NOT NULL,
                        mc_uuid     NVARCHAR(38) NOT NULL,
                        playtime_ms BIGINT NOT NULL CONSTRAINT df_player_playtime_playtime_ms DEFAULT 0,
                        updated_at  BIGINT NOT NULL,
                        CONSTRAINT pk_player_playtime PRIMARY KEY (account),
                        CONSTRAINT uk_player_playtime_uuid UNIQUE (mc_uuid),
                        CONSTRAINT ck_player_playtime_nonnegative CHECK (playtime_ms >= 0),
                        CONSTRAINT fk_player_playtime_account FOREIGN KEY (account) REFERENCES account (account)
                            ON DELETE CASCADE ON UPDATE CASCADE
                    )
                    """;
            case SQLITE -> """
                    CREATE TABLE player_playtime
                    (
                        account     TEXT    NOT NULL,
                        mc_uuid     TEXT    NOT NULL,
                        playtime_ms INTEGER NOT NULL DEFAULT 0 CHECK (playtime_ms >= 0),
                        updated_at  INTEGER NOT NULL,
                        CONSTRAINT pk_player_playtime PRIMARY KEY (account),
                        CONSTRAINT uk_player_playtime_uuid UNIQUE (mc_uuid),
                        CONSTRAINT fk_player_playtime_account FOREIGN KEY (account) REFERENCES account (account)
                            ON DELETE CASCADE ON UPDATE CASCADE
                    )
                    """;
        };
    }

    private String createPlaytimeSessionSql() {
        return switch (dialect) {
            case MYSQL -> """
                    CREATE TABLE `playtime_session`
                    (
                        `session_id`        varchar(64)     NOT NULL COMMENT '代理生成的会话唯一 ID，重发幂等键',
                        `account`           varchar(8)      NOT NULL COMMENT '账号',
                        `mc_uuid`           varchar(38)     NOT NULL COMMENT '游戏内 UUID',
                        `server_id`         varchar(32)     DEFAULT NULL COMMENT '上报该会话的代理 serverId',
                        `started_at`        bigint          NOT NULL COMMENT '会话开始（epoch 毫秒）',
                        `last_heartbeat_at` bigint          DEFAULT NULL COMMENT '最后心跳（epoch 毫秒）',
                        `ended_at`          bigint          DEFAULT NULL COMMENT '会话结束（epoch 毫秒）；NULL=尚未结束/未收尾',
                        `counted_ms`        bigint unsigned NOT NULL DEFAULT 0 COMMENT '已计入 player_playtime 的会话时长（毫秒），只增不减',
                        `created_at`        bigint          NOT NULL COMMENT '创建时间（epoch 毫秒）',
                        PRIMARY KEY (`session_id`),
                        KEY `idx_playtime_session_account_time` (`account`, `started_at`),
                        KEY `idx_playtime_session_uuid_time` (`mc_uuid`, `started_at`),
                        CONSTRAINT `fk_playtime_session_account` FOREIGN KEY (`account`) REFERENCES `account` (`account`)
                            ON DELETE CASCADE ON UPDATE CASCADE
                    ) ENGINE = InnoDB
                      DEFAULT CHARSET = utf8mb4
                      COLLATE = utf8mb4_0900_ai_ci
                    """;
            case SQLSERVER -> """
                    CREATE TABLE playtime_session
                    (
                        session_id        NVARCHAR(64) NOT NULL,
                        account           NVARCHAR(8)  NOT NULL,
                        mc_uuid           NVARCHAR(38) NOT NULL,
                        server_id         NVARCHAR(32) NULL,
                        started_at        BIGINT       NOT NULL,
                        last_heartbeat_at BIGINT       NULL,
                        ended_at          BIGINT       NULL,
                        counted_ms        BIGINT       NOT NULL CONSTRAINT df_playtime_session_counted_ms DEFAULT 0,
                        created_at        BIGINT       NOT NULL,
                        CONSTRAINT pk_playtime_session PRIMARY KEY (session_id),
                        CONSTRAINT ck_playtime_session_counted_nonnegative CHECK (counted_ms >= 0),
                        CONSTRAINT fk_playtime_session_account FOREIGN KEY (account) REFERENCES account (account)
                            ON DELETE CASCADE ON UPDATE CASCADE
                    );
                    CREATE INDEX ix_playtime_session_account_time ON playtime_session (account, started_at);
                    CREATE INDEX ix_playtime_session_uuid_time ON playtime_session (mc_uuid, started_at)
                    """;
            case SQLITE -> """
                    CREATE TABLE playtime_session
                    (
                        session_id        TEXT    NOT NULL,
                        account           TEXT    NOT NULL,
                        mc_uuid           TEXT    NOT NULL,
                        server_id         TEXT    NULL,
                        started_at        INTEGER NOT NULL,
                        last_heartbeat_at INTEGER NULL,
                        ended_at          INTEGER NULL,
                        counted_ms        INTEGER NOT NULL DEFAULT 0 CHECK (counted_ms >= 0),
                        created_at        INTEGER NOT NULL,
                        CONSTRAINT pk_playtime_session PRIMARY KEY (session_id),
                        CONSTRAINT fk_playtime_session_account FOREIGN KEY (account) REFERENCES account (account)
                            ON DELETE CASCADE ON UPDATE CASCADE
                    );
                    CREATE INDEX ix_playtime_session_account_time ON playtime_session (account, started_at);
                    CREATE INDEX ix_playtime_session_uuid_time ON playtime_session (mc_uuid, started_at)
                    """;
        };
    }

    private String createAccountLoginStateSql() {
        return switch (dialect) {
            case MYSQL -> """
                    CREATE TABLE `account_login_state`
                    (
                        `account`         varchar(8)  NOT NULL COMMENT '账号',
                        `last_login_ip`   varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci DEFAULT NULL COMMENT '最后登录 IP',
                        `last_login_time` bigint      DEFAULT NULL COMMENT '最后成功登录时间（epoch 毫秒），未知为 NULL',
                        `updated_at`      bigint      NOT NULL COMMENT '更新时间（epoch 毫秒）',
                        PRIMARY KEY (`account`),
                        CONSTRAINT `fk_account_login_state_account` FOREIGN KEY (`account`) REFERENCES `account` (`account`)
                            ON DELETE CASCADE ON UPDATE CASCADE
                    ) ENGINE = InnoDB
                      DEFAULT CHARSET = utf8mb4
                      COLLATE = utf8mb4_0900_ai_ci
                    """;
            case SQLSERVER -> """
                    CREATE TABLE account_login_state
                    (
                        account         NVARCHAR(8)   NOT NULL,
                        last_login_ip   NVARCHAR(100) NULL,
                        last_login_time BIGINT        NULL,
                        updated_at      BIGINT        NOT NULL,
                        CONSTRAINT pk_account_login_state PRIMARY KEY (account),
                        CONSTRAINT fk_account_login_state_account FOREIGN KEY (account) REFERENCES account (account)
                            ON DELETE CASCADE ON UPDATE CASCADE
                    )
                    """;
            case SQLITE -> """
                    CREATE TABLE account_login_state
                    (
                        account         TEXT    NOT NULL,
                        last_login_ip   TEXT    NULL,
                        last_login_time INTEGER NULL,
                        updated_at      INTEGER NOT NULL,
                        CONSTRAINT pk_account_login_state PRIMARY KEY (account),
                        CONSTRAINT fk_account_login_state_account FOREIGN KEY (account) REFERENCES account (account)
                            ON DELETE CASCADE ON UPDATE CASCADE
                    )
                    """;
        };
    }

    private String createAccountTwoFactorSql() {
        return switch (dialect) {
            case MYSQL -> """
                    CREATE TABLE `account_two_factor`
                    (
                        `account`           varchar(8)     NOT NULL COMMENT '账号',
                        `credential_id`     varchar(36)    NOT NULL COMMENT 'TOTP 凭据 ID',
                        `secret_ciphertext` varbinary(256) NOT NULL COMMENT 'TOTP 密钥密文（不存明文）',
                        `key_version`       int            NOT NULL COMMENT '加密密钥版本（正整数）',
                        `last_used_step`    bigint                  DEFAULT NULL COMMENT '已成功使用的最大 TOTP 时间步，用于防重放；NULL=从未使用',
                        `created_at`        bigint         NOT NULL COMMENT '创建时间（epoch 毫秒）',
                        `updated_at`        bigint         NOT NULL COMMENT '更新时间（epoch 毫秒）',
                        `enabled`           tinyint(1)     NOT NULL DEFAULT 1 COMMENT '是否启用 TOTP 强制验证：1=启用（密码登录必须通过 TOTP），0=停用（保留绑定凭据，密码登录不强制）',
                        PRIMARY KEY (`account`),
                        CONSTRAINT `ck_account_two_factor_key_version` CHECK (`key_version` > 0),
                        CONSTRAINT `ck_account_two_factor_enabled` CHECK (`enabled` IN (0, 1)),
                        CONSTRAINT `fk_account_two_factor_account` FOREIGN KEY (`account`) REFERENCES `account` (`account`)
                            ON DELETE CASCADE ON UPDATE CASCADE
                    ) ENGINE = InnoDB
                      DEFAULT CHARSET = utf8mb4
                      COLLATE = utf8mb4_0900_ai_ci
                    """;
            case SQLSERVER -> """
                    CREATE TABLE account_two_factor
                    (
                        account           NVARCHAR(8)    NOT NULL,
                        credential_id     NVARCHAR(36)   NOT NULL,
                        secret_ciphertext VARBINARY(256) NOT NULL,
                        key_version       INT            NOT NULL,
                        last_used_step    BIGINT         NULL,
                        created_at        BIGINT         NOT NULL,
                        updated_at        BIGINT         NOT NULL,
                        enabled           BIT            NOT NULL CONSTRAINT df_account_two_factor_enabled DEFAULT 1 CONSTRAINT ck_account_two_factor_enabled CHECK (enabled IN (0, 1)),
                        CONSTRAINT pk_account_two_factor PRIMARY KEY (account),
                        CONSTRAINT ck_account_two_factor_key_version CHECK (key_version > 0),
                        CONSTRAINT fk_account_two_factor_account FOREIGN KEY (account) REFERENCES account (account)
                            ON DELETE CASCADE ON UPDATE CASCADE
                    )
                    """;
            case SQLITE -> """
                    CREATE TABLE account_two_factor
                    (
                        account           TEXT    NOT NULL,
                        credential_id     TEXT    NOT NULL,
                        secret_ciphertext BLOB    NOT NULL,
                        key_version       INTEGER NOT NULL,
                        last_used_step    INTEGER NULL,
                        created_at        INTEGER NOT NULL,
                        updated_at        INTEGER NOT NULL,
                        enabled           INTEGER NOT NULL DEFAULT 1 CHECK (enabled IN (0, 1)),
                        CONSTRAINT pk_account_two_factor PRIMARY KEY (account),
                        CONSTRAINT ck_account_two_factor_key_version CHECK (key_version > 0),
                        CONSTRAINT fk_account_two_factor_account FOREIGN KEY (account) REFERENCES account (account)
                            ON DELETE CASCADE ON UPDATE CASCADE
                    )
                    """;
        };
    }

    /**
     * v6：给旧 v5 结构的 account_two_factor 追加 enabled。单条 ALTER 内同时加列与启停 CHECK（MySQL/SQL Server），
     * 列追加在 updated_at 之后，使迁移后的列顺序/默认值/约束与最新建表 SQL 完全一致；已有行由默认值取 1/TRUE。
     */
    private String alterAccountTwoFactorAddEnabledSql() {
        return switch (dialect) {
            case MYSQL -> "ALTER TABLE `account_two_factor` ADD COLUMN `enabled` tinyint(1) NOT NULL DEFAULT 1 COMMENT '是否启用 TOTP 强制验证：1=启用（密码登录必须通过 TOTP），0=停用（保留绑定凭据，密码登录不强制）' AFTER `updated_at`, ADD CONSTRAINT `ck_account_two_factor_enabled` CHECK (`enabled` IN (0, 1))";
            case SQLSERVER -> "ALTER TABLE account_two_factor ADD enabled BIT NOT NULL CONSTRAINT df_account_two_factor_enabled DEFAULT 1 CONSTRAINT ck_account_two_factor_enabled CHECK (enabled IN (0, 1))";
            case SQLITE -> "ALTER TABLE account_two_factor ADD COLUMN enabled INTEGER NOT NULL DEFAULT 1 CHECK (enabled IN (0, 1))";
        };
    }

    private String createTwoFactorEnrollmentSql() {
        return switch (dialect) {
            case MYSQL -> """
                    CREATE TABLE `two_factor_enrollment`
                    (
                        `account`           varchar(8)     NOT NULL COMMENT '账号',
                        `credential_id`     varchar(36)    NOT NULL COMMENT '待确认的 TOTP 凭据 ID',
                        `secret_ciphertext` varbinary(256) NOT NULL COMMENT '待确认的 TOTP 密钥密文（不存明文）',
                        `key_version`       int            NOT NULL COMMENT '加密密钥版本（正整数）',
                        `expires_at`        bigint         NOT NULL COMMENT '确认截止时间（epoch 毫秒）',
                        `created_at`        bigint         NOT NULL COMMENT '创建时间（epoch 毫秒）',
                        PRIMARY KEY (`account`),
                        CONSTRAINT `ck_two_factor_enrollment_key_version` CHECK (`key_version` > 0),
                        CONSTRAINT `fk_two_factor_enrollment_account` FOREIGN KEY (`account`) REFERENCES `account` (`account`)
                            ON DELETE CASCADE ON UPDATE CASCADE
                    ) ENGINE = InnoDB
                      DEFAULT CHARSET = utf8mb4
                      COLLATE = utf8mb4_0900_ai_ci
                    """;
            case SQLSERVER -> """
                    CREATE TABLE two_factor_enrollment
                    (
                        account           NVARCHAR(8)    NOT NULL,
                        credential_id     NVARCHAR(36)   NOT NULL,
                        secret_ciphertext VARBINARY(256) NOT NULL,
                        key_version       INT            NOT NULL,
                        expires_at        BIGINT         NOT NULL,
                        created_at        BIGINT         NOT NULL,
                        CONSTRAINT pk_two_factor_enrollment PRIMARY KEY (account),
                        CONSTRAINT ck_two_factor_enrollment_key_version CHECK (key_version > 0),
                        CONSTRAINT fk_two_factor_enrollment_account FOREIGN KEY (account) REFERENCES account (account)
                            ON DELETE CASCADE ON UPDATE CASCADE
                    )
                    """;
            case SQLITE -> """
                    CREATE TABLE two_factor_enrollment
                    (
                        account           TEXT    NOT NULL,
                        credential_id     TEXT    NOT NULL,
                        secret_ciphertext BLOB    NOT NULL,
                        key_version       INTEGER NOT NULL,
                        expires_at        INTEGER NOT NULL,
                        created_at        INTEGER NOT NULL,
                        CONSTRAINT pk_two_factor_enrollment PRIMARY KEY (account),
                        CONSTRAINT ck_two_factor_enrollment_key_version CHECK (key_version > 0),
                        CONSTRAINT fk_two_factor_enrollment_account FOREIGN KEY (account) REFERENCES account (account)
                            ON DELETE CASCADE ON UPDATE CASCADE
                    )
                    """;
        };
    }
}

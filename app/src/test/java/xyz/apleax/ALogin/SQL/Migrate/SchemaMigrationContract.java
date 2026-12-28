package xyz.apleax.ALogin.SQL.Migrate;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import xyz.apleax.ALogin.SQL.Migrate.SchemaInspector.SchemaSnapshot;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link DatabaseSchemaManager} 三方言共享的集成测试契约；每个 @Test 在各自隔离的新库上运行。
 * 断言只通过 JDBC 读取真实库状态/结构，不依赖主代码日志或内部状态。
 */
abstract class SchemaMigrationContract {
    private static final List<String> BASELINE_TABLES =
            List.of("account", "login_throttle", "skin", "skin_library", "user_config");
    private static final List<String> EXPECTED_TABLES = List.of(
            "account", "account_login_state", "account_two_factor", "data_version", "login_throttle", "player_playtime",
            "playtime_session", "skin", "skin_library", "two_factor_enrollment", "user_config");
    private static final Map<String, List<String>> EXPECTED_COLUMNS = expectedColumns();
    private static final Map<String, String> PRIMARY_KEY_COLUMNS = primaryKeyColumns();
    private static final long V2_MARKER_PLAYTIME_MS = 123_456L;
    private static final long V2_MARKER_UPDATED_AT = 1_700_000_000_123L;
    private static final String V2_MARKER_SESSION_ID = "sess-v2-recovery";
    private static final String V2_MARKER_SERVER_ID = "srv-1";
    private static final long V2_MARKER_STARTED_AT = 1_700_000_000_000L;
    private static final long V2_MARKER_HEARTBEAT_AT = 1_700_000_005_000L;
    private static final long V2_MARKER_COUNTED_MS = 5_000L;

    private final List<DialectBackend> openedBackends = new ArrayList<>();

    protected abstract DialectBackend createBackend() throws SQLException;

    /**
     * SQLite 没有 GET_LOCK / sp_getapplock（用 BEGIN IMMEDIATE + busy_timeout），锁占用用例对其跳过。
     */
    protected boolean namedLockSupported() {
        return true;
    }

    /**
     * SQLite 文件库专用写锁（BEGIN IMMEDIATE / busy_timeout）用例的开关；MySQL / SQL Server 不跑这些用例。
     */
    protected boolean sqliteWriteLockSupported() {
        return false;
    }

    protected final DialectBackend newDatabase() throws SQLException {
        DialectBackend backend = createBackend();
        openedBackends.add(backend);
        backend.provision();
        return backend;
    }

    @AfterEach
    void dropTemporaryDatabases() {
        List<DialectBackend> toDrop = new ArrayList<>(openedBackends);
        openedBackends.clear();
        for (int i = toDrop.size() - 1; i >= 0; i--) {
            toDrop.get(i).dispose();
        }
    }

    // ------------------------------------------------------------------ 用例 1：新空库首次 bootstrap 与二次幂等

    @Test
    void newEmptyDatabaseBootstrapsToLatestVersionAndIsIdempotent() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseSchemaManager manager = manager(db);
        assertEquals(6, DatabaseSchemaManager.LATEST_SCHEMA_VERSION, "契约要求当前最新结构版本为 6");

        manager.bootstrap(db.dataSource());

        SchemaSnapshot fresh;
        Map<String, List<String>> firstSnapshot;
        Map<String, List<String>> firstColumnDetails;
        try (Connection c = db.openConnection()) {
            fresh = SchemaInspector.capture(c, db.dialect());
            assertLatestStructure(fresh);
            assertVersion(c, 6);
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM data_version"), "data_version 只允许 id=1 一行");
            for (String table : EXPECTED_TABLES) {
                if (!table.equals("data_version")) {
                    assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM " + table), "新空库首次建表后应为空表: " + table);
                }
            }
            // 关键列显式点名（完整列集合已由 assertLatestStructure 校验）
            List<String> playtime = fresh.columnsByTable().get("player_playtime");
            assertTrue(playtime.contains("playtime_ms"), "player_playtime 缺少 playtime_ms");
            assertTrue(playtime.contains("updated_at"), "player_playtime 缺少 updated_at");
            List<String> sessions = fresh.columnsByTable().get("playtime_session");
            assertTrue(sessions.containsAll(List.of("session_id", "counted_ms", "started_at", "ended_at", "last_heartbeat_at")),
                    "playtime_session 缺少关键列: " + sessions);
            List<String> loginState = fresh.columnsByTable().get("account_login_state");
            assertEquals(List.of("account", "last_login_ip", "last_login_time", "updated_at"), loginState,
                    "account_login_state 列集合/顺序");
            assertEquals(List.of("account", "created_at", "credential_id", "enabled", "key_version", "last_used_step",
                            "secret_ciphertext", "updated_at"), fresh.columnsByTable().get("account_two_factor"),
                    "account_two_factor 列集合");
            assertEquals(List.of("account", "created_at", "credential_id", "expires_at", "key_version",
                            "secret_ciphertext"), fresh.columnsByTable().get("two_factor_enrollment"),
                    "two_factor_enrollment 列集合");
            assertTrue(fresh.columnsByTable().get("skin").contains("properties"), "skin 缺少 properties 列");
            firstSnapshot = snapshotAllTables(c);
            firstColumnDetails = SchemaInspector.columnDetails(c, db.dialect());
        }

        Thread.sleep(15);
        manager.bootstrap(db.dataSource());

        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM data_version"));
            assertEquals(firstSnapshot, snapshotAllTables(c), "二次 bootstrap 不得改动任何数据");
            assertEquals(fresh.normalized(db.dialect()), SchemaInspector.capture(c, db.dialect()).normalized(db.dialect()),
                    "二次 bootstrap 不得改动结构");
            assertEquals(firstColumnDetails, SchemaInspector.columnDetails(c, db.dialect()),
                    "二次 bootstrap 不得改动列类型/默认值/可空/列顺序");
        }
    }

    // ------------------------------------------------------------------ 用例 2：1.8.0 基线老库全量迁移 + 数据回填 + 二次幂等

    @Test
    void legacy180DatabaseMigratesThroughAllVersionsBackfillsAndIsIdempotent() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.full();
        assertEquals(1452, profile.total(), "完整档账号数");
        assertEquals(955, profile.expectedSkinWithPropsRows(), "完整档有 skin 行且 account.properties 非 NULL 的账号数");
        assertEquals(50, profile.expectedSkinNullPropRows(), "完整档有 skin 行但 account.properties 为 NULL 的账号数");
        assertEquals(50, profile.expectedPropsWithoutSkinRows(), "完整档有 account.properties 但无 skin 行的账号数");

        Map<String, List<String>> legacyProjectionBefore;
        try (Connection c = db.openConnection()) {
            createBaselineSchema(c, dialect);
            SchemaSnapshot baseline = SchemaInspector.capture(c, dialect);
            assertEquals(new TreeSet<>(BASELINE_TABLES), new TreeSet<>(baseline.columnsByTable().keySet()),
                    "测试夹具应只含 1.8.0 基线的 5 张表");
            assertEquals(new TreeSet<>(List.of("id", "mc_uuid", "skin_uuid", "skin_img", "avatar")),
                    new TreeSet<>(baseline.columnsByTable().get("skin")),
                    "1.8.0 基线 skin 不应含 properties 列");
            assertFalse(baseline.columnsByTable().containsKey("data_version"));
            assertFalse(baseline.columnsByTable().containsKey("player_playtime"));
            assertFalse(baseline.columnsByTable().containsKey("playtime_session"));
            assertFalse(baseline.columnsByTable().containsKey("account_login_state"));
            assertFalse(baseline.columnsByTable().containsKey("account_two_factor"));
            assertFalse(baseline.columnsByTable().containsKey("two_factor_enrollment"));

            LegacyFixtures.seedLegacy(c, dialect, profile);

            assertEquals(profile.total(), queryInt(c, "SELECT COUNT(*) FROM account"));
            assertEquals(profile.expectedSkinRows(), queryInt(c, "SELECT COUNT(*) FROM skin"));
            assertEquals(profile.expectedAccountPropertiesRows(), queryInt(c, "SELECT COUNT(*) FROM account WHERE properties IS NOT NULL"));
            assertEquals(profile.expectedPropsWithoutSkinRows(), queryInt(c,
                    "SELECT COUNT(*) FROM account a WHERE a.properties IS NOT NULL AND NOT EXISTS (SELECT 1 FROM skin s WHERE s.mc_uuid = a.mc_uuid)"),
                    "夹具应包含有 properties 但无 skin 行的账号");
            assertEquals(profile.expectedSkinNullPropRows(), queryInt(c,
                    "SELECT COUNT(*) FROM skin s JOIN account a ON a.mc_uuid = s.mc_uuid WHERE a.properties IS NULL"),
                    "夹具应包含 account.properties 为 NULL 的 skin 行");
            long rawEmpty = countRawEmptyIp(profile);
            long rawNull = countRawNullIp(profile);
            assertTrue(rawEmpty > 0 && rawNull > 0);
            assertEquals(rawEmpty, queryInt(c, "SELECT COUNT(*) FROM account WHERE last_login_ip = ''"), "夹具应含空串 IP");
            assertEquals(rawNull, queryInt(c, "SELECT COUNT(*) FROM account WHERE last_login_ip IS NULL"), "夹具应含 NULL IP");
            assertEquals(profile.total() - rawEmpty - rawNull,
                    queryInt(c, "SELECT COUNT(*) FROM account WHERE last_login_ip IS NOT NULL AND last_login_ip <> ''"), "其余为正常 IPv4/IPv6");

            legacyProjectionBefore = snapshotLegacyUnchangedProjection(c);
        }

        long started = System.currentTimeMillis();
        DatabaseSchemaManager manager = manager(db);
        manager.bootstrap(db.dataSource());
        long finished = System.currentTimeMillis();

        Map<String, List<String>> firstSnapshot;
        try (Connection c = db.openConnection()) {
            SchemaSnapshot migrated = SchemaInspector.capture(c, dialect);
            assertLatestStructure(migrated);
            assertVersion(c, 6);
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM data_version"));

            verifyAccountsOriginalColumns(c, profile);
            verifyLoginStateBackfilled(c, profile, started, finished);
            verifySkinBackfilled(c, profile);

            long rawEmpty = countRawEmptyIp(profile);
            long rawNull = countRawNullIp(profile);
            assertEquals(rawEmpty + rawNull, queryInt(c, "SELECT COUNT(*) FROM account_login_state WHERE last_login_ip IS NULL"),
                    "原 NULL 与空串 '' 都必须落为 NULL");
            assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM account_login_state WHERE last_login_ip = ''"),
                    "account_login_state 不得残留空串 IP");
            assertEquals(rawEmpty, queryInt(c, "SELECT COUNT(*) FROM account WHERE last_login_ip = ''"),
                    "旧列 account.last_login_ip 的原空串必须保留");
            assertEquals(profile.expectedSkinWithPropsRows(), queryInt(c, "SELECT COUNT(*) FROM skin WHERE properties IS NOT NULL"),
                    "只有 account.properties 非 NULL 的 skin 行被回填");
            assertEquals(profile.expectedSkinNullPropRows(), queryInt(c, "SELECT COUNT(*) FROM skin WHERE properties IS NULL"),
                    "account.properties 为 NULL 的 skin 行保持 NULL");
            assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM skin s JOIN account a ON a.mc_uuid = s.mc_uuid "
                    + "WHERE s.properties IS NOT NULL AND a.properties IS NULL"), "不得把 NULL 写成非 NULL");

            assertEquals(legacyProjectionBefore, snapshotLegacyUnchangedProjection(c),
                    "旧表/旧列(account 全部列 + skin 原 5 列 + login_throttle/skin_library/user_config)必须原值保留");

            firstSnapshot = snapshotAllTables(c);
        }

        Thread.sleep(20);
        manager.bootstrap(db.dataSource());

        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM data_version"));
            assertEquals(firstSnapshot, snapshotAllTables(c),
                    "二次 bootstrap 必须幂等：版本仍为 6，account_login_state.updated_at 等所有数据不得被重写");
            verifyAccountsOriginalColumns(c, profile);
            verifyLoginStateBackfilled(c, profile, started, finished);
            verifySkinBackfilled(c, profile);
        }
    }

    // ------------------------------------------------------------------ 用例 7（附加）：data_version 约束

    @Test
    void dataVersionTableRejectsDuplicateIdAndInvalidId() throws Exception {
        DialectBackend db = newDatabase();
        new DatabaseSchemaManager(db.dialect().key()).bootstrap(db.dataSource());
        try (Connection c = db.openConnection()) {
            assertThrows(SQLException.class,
                    () -> executeUpdate(c, "INSERT INTO data_version (id, version) VALUES (1, 5)"),
                    "id=1 主键重复写入必须被拒绝");
            if (db.dialect() != DatabaseDialect.MYSQL) {
                // SQLite / SQL Server 的 data_version DDL 与内置建表语句都带 CHECK (id = 1)；MySQL 版只有主键约束
                assertThrows(SQLException.class,
                        () -> executeUpdate(c, "INSERT INTO data_version (id, version) VALUES (2, 5)"),
                        db.dialect() + " 的 CHECK (id = 1) 必须拒绝 id=2");
            }
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM data_version"), "被拒绝的插入不得留下数据");
            assertVersion(c, 6);
        }
    }

    // ------------------------------------------------------------------ 用例 3a：v2 表已手工建好但版本仍是 1

    @Test
    void recoversWhenV2TablesWereCreatedManuallyButVersionNotRecorded() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        try (Connection c = db.openConnection()) {
            createBaselineSchema(c, dialect);
            LegacyFixtures.seedLegacy(c, dialect, profile);
            createLatestTable(c, dialect, "data_version");
            insertDataVersion(c, 1);
            createLatestTable(c, dialect, "player_playtime");
            createLatestTable(c, dialect, "playtime_session");
            insertV2MarkerRows(c);
        }

        long started = System.currentTimeMillis();
        manager(db).bootstrap(db.dataSource());
        long finished = System.currentTimeMillis();

        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM data_version"));
            assertLatestStructure(SchemaInspector.capture(c, dialect));
            assertV2MarkerRowsPreserved(c, profile);
            verifyAccountsOriginalColumns(c, profile);
            verifyLoginStateBackfilled(c, profile, started, finished);
            verifySkinBackfilled(c, profile);
        }
    }

    // ------------------------------------------------------------------ 用例 3b：v3 空表已建 + data_version=2，回填未做

    @Test
    void recoversWhenV3TableExistsEmptyAndVersionIsTwo() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        try (Connection c = db.openConnection()) {
            createVersion2Database(c, dialect, profile);
            createLatestTable(c, dialect, "account_login_state");
            assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM account_login_state"));
        }

        long started = System.currentTimeMillis();
        manager(db).bootstrap(db.dataSource());
        long finished = System.currentTimeMillis();

        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            assertLatestStructure(SchemaInspector.capture(c, dialect));
            verifyAccountsOriginalColumns(c, profile);
            verifyLoginStateBackfilled(c, profile, started, finished);
            verifySkinBackfilled(c, profile);
        }
    }

    // ------------------------------------------------------------------ 用例 3c：v3 手工回填已完成但版本未写，只补版本不重写数据

    @Test
    void recoversWhenV3BackfillWasAlreadyCompletedButVersionIsTwo() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        try (Connection c = db.openConnection()) {
            createVersion2Database(c, dialect, profile);
            createLatestTable(c, dialect, "account_login_state");
            manualBackfillLoginState(c, profile);
            // 守护：只补版本、不重写已有登录态的恢复流程不应触发 UPDATE/DELETE 触发器
            DialectSql.createLoginStateWriteGuard(c, dialect);
        }

        manager(db).bootstrap(db.dataSource());

        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            assertLatestStructure(SchemaInspector.capture(c, dialect));
            verifyManualLoginStatePreserved(c, profile);
            verifyAccountsOriginalColumns(c, profile);
            verifySkinBackfilled(c, profile);
        }
    }

    // ------------------------------------------------------------------ 用例 3d：v4 已手工加列但未回填 + data_version=3

    @Test
    void recoversWhenV4ColumnAddedButNotBackfilledAndVersionIsThree() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        try (Connection c = db.openConnection()) {
            createVersion3Database(c, dialect, profile);
            DialectSql.addSkinPropertiesColumn(c, dialect);
            assertTrue(SchemaInspector.capture(c, dialect).columnsByTable().get("skin").contains("properties"));
            assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM skin WHERE properties IS NOT NULL"), "手工加列后尚未回填");
        }

        manager(db).bootstrap(db.dataSource());

        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            assertLatestStructure(SchemaInspector.capture(c, dialect));
            verifyAccountsOriginalColumns(c, profile);
            verifyManualLoginStatePreserved(c, profile);
            verifySkinBackfilled(c, profile);
        }
    }

    // ------------------------------------------------------------------ 用例 3e：v4 手工加列且回填完成 + data_version=3，只补版本

    @Test
    void recoversWhenV4BackfillWasAlreadyCompletedButVersionIsThree() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        try (Connection c = db.openConnection()) {
            createVersion3Database(c, dialect, profile);
            DialectSql.addSkinPropertiesColumn(c, dialect);
            manualBackfillSkinProperties(c, profile);
            // 守护：只补版本时不得再执行 skin 的 UPDATE/DELETE
            DialectSql.createSkinWriteGuard(c, dialect);
        }

        manager(db).bootstrap(db.dataSource());

        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            assertLatestStructure(SchemaInspector.capture(c, dialect));
            verifyAccountsOriginalColumns(c, profile);
            verifyManualLoginStatePreserved(c, profile);
            verifyManualSkinBackfillPreserved(c, profile);
        }
    }

    // ------------------------------------------------------------------ 用例 4a：v3 结构冲突 → 中止且版本不升、v4 不执行

    @Test
    void v3StructureConflictAbortsWithoutAdvancingVersionOrRunningV4() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        try (Connection c = db.openConnection()) {
            createVersion2Database(c, dialect, profile);
            DialectSql.createLoginStateWithoutUpdatedAt(c, dialect);
            assertFalse(SchemaInspector.capture(c, dialect).columnsByTable().get("account_login_state").contains("updated_at"));
        }

        DatabaseSchemaManager manager = manager(db);
        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> manager.bootstrap(db.dataSource()));

        assertTrue(failure.getMessage().contains("版本 3"), "异常应指明失败版本，实际: " + failure.getMessage());
        assertTrue(failure.getMessage().contains("账号登录态表"), "异常应指明失败步骤，实际: " + failure.getMessage());
        assertTrue(failure.getMessage().contains("updated_at"), "异常应含根因列名，实际: " + failure.getMessage());
        assertNotNull(failure.getCause(), "应保留底层原因");

        try (Connection c = db.openConnection()) {
            assertVersion(c, 2);
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM data_version"));
            assertFalse(SchemaInspector.capture(c, dialect).columnsByTable().get("skin").contains("properties"),
                    "v3 失败后 v4 不得执行：skin.properties 不应存在");
            assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM account_login_state"), "失败步骤不得留下部分回填数据");
            assertEquals(profile.total(), queryInt(c, "SELECT COUNT(*) FROM account"), "旧数据不得受影响");
            assertEquals(profile.expectedSkinRows(), queryInt(c, "SELECT COUNT(*) FROM skin"), "旧数据不得受影响");
        }
    }

    /**
     * 用例 4a 的延伸：DBA 补上缺失列后重启可继续迁移到最新版本 6。
     */
    @Test
    void afterV3StructureConflictIsRepairedBootstrapCanComplete() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        try (Connection c = db.openConnection()) {
            createVersion2Database(c, dialect, profile);
            DialectSql.createLoginStateWithoutUpdatedAt(c, dialect);
        }
        DatabaseSchemaManager manager = manager(db);
        assertThrows(IllegalStateException.class, () -> manager.bootstrap(db.dataSource()));

        try (Connection c = db.openConnection()) {
            assertVersion(c, 2);
            DialectSql.addUpdatedAtToLoginState(c, dialect);
        }

        long started = System.currentTimeMillis();
        manager.bootstrap(db.dataSource());
        long finished = System.currentTimeMillis();

        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            SchemaSnapshot snapshot = SchemaInspector.capture(c, dialect);
            assertLatestStructure(snapshot);
            assertTrue(snapshot.columnsByTable().get("skin").contains("properties"));
            verifyAccountsOriginalColumns(c, profile);
            verifyLoginStateBackfilled(c, profile, started, finished);
            verifySkinBackfilled(c, profile);
        }
    }

    // ------------------------------------------------------------------ 用例 4b：MySQL/SQL Server 迁移锁被其他会话占用

    @Test
    void migrationLockHeldByAnotherSessionAbortsWithoutAdvancingVersion() throws Exception {
        Assumptions.assumeTrue(namedLockSupported(), "SQLite 不使用命名迁移锁（BEGIN IMMEDIATE），锁占用场景仅对 MySQL / SQL Server 适用");
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        try (Connection c = db.openConnection()) {
            createBaselineSchema(c, dialect);
            LegacyFixtures.seedLegacy(c, dialect, profile);
            createLatestTable(c, dialect, "data_version");
            insertDataVersion(c, 1);
        }

        DatabaseSchemaManager shortTimeoutManager = new DatabaseSchemaManager(dialect, 1);
        try (Connection lockHolder = db.openConnection()) {
            assertTrue(db.acquireMigrationLock(lockHolder, DatabaseSchemaManager.MIGRATION_LOCK_NAME),
                    "测试准备阶段必须在另一个会话上占用迁移锁");
            long elapsedMillis = -1;
            try {
                long t0 = System.nanoTime();
                IllegalStateException failure = assertThrows(IllegalStateException.class,
                        () -> shortTimeoutManager.bootstrap(db.dataSource()));
                elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
                assertTrue(failure.getMessage().contains("无法获取数据库迁移锁"), "实际: " + failure.getMessage());
                assertTrue(failure.getMessage().contains(DatabaseSchemaManager.MIGRATION_LOCK_NAME), "实际: " + failure.getMessage());

                try (Connection c = db.openConnection()) {
                    assertVersion(c, 1);
                    assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM data_version"));
                    SchemaSnapshot lockedOut = SchemaInspector.capture(c, dialect);
                    assertEquals(new TreeSet<>(List.of("account", "data_version", "login_throttle", "skin", "skin_library", "user_config")),
                            new TreeSet<>(lockedOut.columnsByTable().keySet()),
                            "拿不到迁移锁时 initializeTables 也不得建表（v2/v3/v5 新表与 v4 新列都不应出现）");
                    assertFalse(lockedOut.columnsByTable().get("skin").contains("properties"),
                            "拿不到迁移锁时 v4 不得执行");
                    assertFalse(lockedOut.columnsByTable().containsKey("account_login_state"), "拿不到迁移锁时 v3 建表/回填不得执行");
                    assertFalse(lockedOut.columnsByTable().containsKey("account_two_factor"), "拿不到迁移锁时 v5 建表不得执行");
                    assertFalse(lockedOut.columnsByTable().containsKey("two_factor_enrollment"), "拿不到迁移锁时 v5 建表不得执行");
                    assertFalse(lockedOut.columnsByTable().containsKey("player_playtime"), "拿不到迁移锁时 v2 建表不得执行");
                    assertFalse(lockedOut.columnsByTable().containsKey("playtime_session"), "拿不到迁移锁时 v2 建表不得执行");
                    assertEquals(profile.total(), queryInt(c, "SELECT COUNT(*) FROM account"), "旧数据不得受影响");
                    assertEquals(profile.expectedSkinRows(), queryInt(c, "SELECT COUNT(*) FROM skin"), "旧数据不得受影响");
                }
                assertTrue(elapsedMillis >= 500,
                        "锁占用时应等待接近配置的 1 秒超时（实际 " + elapsedMillis + " ms）；过短说明没有真正等待/没走锁超时");
            } finally {
                db.releaseMigrationLock(lockHolder, DatabaseSchemaManager.MIGRATION_LOCK_NAME);
            }

            // 锁释放后同一库由正常管理器继续迁移成功，证明失败原因就是锁占用
            long started = System.currentTimeMillis();
            manager(db).bootstrap(db.dataSource());
            long finished = System.currentTimeMillis();
            try (Connection c = db.openConnection()) {
                assertVersion(c, 6);
                assertLatestStructure(SchemaInspector.capture(c, dialect));
                verifyAccountsOriginalColumns(c, profile);
                verifyLoginStateBackfilled(c, profile, started, finished);
                verifySkinBackfilled(c, profile);
            }
        }
    }

    // ------------------------------------------------------------------ 用例 5：stored > LATEST

    @Test
    void storedVersionAboveLatestIsRejectedWithoutDdlOrBackfill() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        try (Connection c = db.openConnection()) {
            createBaselineSchema(c, dialect);
            LegacyFixtures.seedLegacy(c, dialect, profile);
        }
        DatabaseSchemaManager manager = manager(db);
        manager.bootstrap(db.dataSource());

        SchemaInspector.SchemaSnapshot schemaBefore;
        Map<String, List<String>> snapshotBefore;
        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            schemaBefore = SchemaInspector.capture(c, dialect);
            // 人为制造"如果迁移逻辑继续执行就会补做"的待办：缺登录态行 + skin.properties 为 NULL
            int deleted = executeUpdate(c, "DELETE FROM account_login_state WHERE account IN (?, ?)", LegacyFixtures.accountName(0), LegacyFixtures.accountName(1));
            assertEquals(2, deleted);
            int nulled = executeUpdate(c, "UPDATE skin SET properties = NULL WHERE id = ?", 1L);
            assertEquals(1, nulled);
            insertTwoFactorMarkerRows(c, LegacyFixtures.accountName(0));
            executeUpdate(c, "UPDATE data_version SET version = ? WHERE id = 1", 7);
            assertEquals(7, currentVersion(c));
            snapshotBefore = snapshotAllTables(c);
        }

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> manager.bootstrap(db.dataSource()));

        assertTrue(failure.getMessage().contains("7"), "异常应包含库内版本 7，实际: " + failure.getMessage());
        assertTrue(failure.getMessage().contains("高于"), "异常应说明版本过高，实际: " + failure.getMessage());
        assertTrue(failure.getMessage().contains("6"), "异常应包含支持的最新版本 6，实际: " + failure.getMessage());

        try (Connection c = db.openConnection()) {
            assertEquals(7, currentVersion(c), "版本行不得被改写");
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM data_version"));
            assertEquals(profile.total() - 2, queryInt(c, "SELECT COUNT(*) FROM account_login_state"),
                    "版本过高时不得补做 v3 回填");
            assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM account_login_state WHERE account IN (?, ?)",
                    LegacyFixtures.accountName(0), LegacyFixtures.accountName(1)), "被删掉的登录态行不得被补回");
            try (PreparedStatement ps = c.prepareStatement("SELECT properties FROM skin WHERE id = 1");
                 ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertNull(rs.getString(1), "版本过高时不得补做 v4 回填（skin.properties 应保持 NULL）");
            }
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM account_two_factor"), "版本过高时不得清理 v5 已有数据");
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM two_factor_enrollment"), "版本过高时不得清理 v5 已有数据");
            assertEquals(schemaBefore.normalized(dialect), SchemaInspector.capture(c, dialect).normalized(dialect),
                    "版本过高时不得执行任何 DDL");
            assertEquals(snapshotBefore, snapshotAllTables(c), "版本过高时不得改动任何数据");
        }
    }

    /**
     * stored=7 且库结构不完整（缺 v2/v3/v5 五张新表、skin 无 properties）：bootstrap 必须在 initializeTables 之前就拒绝，
     * 不得补建任何已知缺失表/列、不得回填/改数据；版本保持 7，旧表数据原样。
     */
    @Test
    void storedVersionAboveLatestOnIncompleteSchemaIsRejectedWithoutRecreatingMissingTables() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        try (Connection c = db.openConnection()) {
            createBaselineSchema(c, dialect);
            LegacyFixtures.seedLegacy(c, dialect, profile);
            createLatestTable(c, dialect, "data_version");
            insertDataVersion(c, 7);
        }
        SchemaSnapshot schemaBefore;
        Map<String, List<String>> legacyBefore;
        try (Connection c = db.openConnection()) {
            schemaBefore = SchemaInspector.capture(c, dialect);
            assertEquals(new TreeSet<>(List.of("account", "data_version", "login_throttle", "skin", "skin_library", "user_config")),
                    new TreeSet<>(schemaBefore.columnsByTable().keySet()));
            assertFalse(schemaBefore.columnsByTable().get("skin").contains("properties"));
            legacyBefore = snapshotLegacyUnchangedProjection(c);
        }

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> manager(db).bootstrap(db.dataSource()));
        assertTrue(failure.getMessage().contains("数据库结构版本 7 高于当前程序支持的最新版本 6"), "实际: " + failure.getMessage());

        try (Connection c = db.openConnection()) {
            assertEquals(7, currentVersion(c), "拒绝启动后版本号不得被改写");
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM data_version"));
            SchemaSnapshot schemaAfter = SchemaInspector.capture(c, dialect);
            assertEquals(schemaBefore.normalized(dialect), schemaAfter.normalized(dialect),
                    "版本过高时不得执行任何 DDL（包括 initializeTables 补建缺失表）");
            assertEquals(schemaBefore.columnsByTable().keySet(), schemaAfter.columnsByTable().keySet());
            for (String missing : List.of("account_login_state", "account_two_factor", "player_playtime",
                    "playtime_session", "two_factor_enrollment")) {
                assertFalse(schemaAfter.columnsByTable().containsKey(missing), "版本过高时不得补建缺失表: " + missing);
            }
            assertFalse(schemaAfter.columnsByTable().get("skin").contains("properties"), "版本过高时不得加 skin.properties 列");
            assertEquals(legacyBefore, snapshotLegacyUnchangedProjection(c), "版本过高时不得改动任何旧表数据");
            verifyAccountsOriginalColumns(c, profile);
        }
    }

    // ------------------------------------------------------------------ 用例 7：version=0 / 负值拒绝启动

    @Test
    void dataVersionZeroOrNegativeIsRejectedWithoutBackfill() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        try (Connection c = db.openConnection()) {
            createBaselineSchema(c, dialect);
            LegacyFixtures.seedLegacy(c, dialect, profile);
            createLatestTable(c, dialect, "data_version");
            insertDataVersion(c, 0);
        }
        DatabaseSchemaManager manager = manager(db);

        IllegalStateException zero = assertThrows(IllegalStateException.class, () -> manager.bootstrap(db.dataSource()));
        assertTrue(zero.getMessage().contains("data_version.version=0"), "实际: " + zero.getMessage());
        assertTrue(zero.getMessage().contains("非法"), "实际: " + zero.getMessage());
        try (Connection c = db.openConnection()) {
            assertEquals(0, currentVersion(c));
            assertFalse(SchemaInspector.capture(c, dialect).columnsByTable().get("skin").contains("properties"), "version=0 不得执行 v4");
            assertTableMissingOrEmpty(c, dialect, "account_login_state", "version=0 不得回填登录态");
            assertTableMissingOrEmpty(c, dialect, "account_two_factor", "version=0 不得建 v5 表");
            assertTableMissingOrEmpty(c, dialect, "two_factor_enrollment", "version=0 不得建 v5 表");
            assertTableMissingOrEmpty(c, dialect, "player_playtime", "version=0 不得写入 v2 表");
            assertTableMissingOrEmpty(c, dialect, "playtime_session", "version=0 不得写入 v2 表");
            assertEquals(profile.total(), queryInt(c, "SELECT COUNT(*) FROM account"));
            executeUpdate(c, "UPDATE data_version SET version = ? WHERE id = 1", -3);
        }

        IllegalStateException negative = assertThrows(IllegalStateException.class, () -> manager.bootstrap(db.dataSource()));
        assertTrue(negative.getMessage().contains("data_version.version=-3"), "实际: " + negative.getMessage());
        assertTrue(negative.getMessage().contains("非法"), "实际: " + negative.getMessage());
        try (Connection c = db.openConnection()) {
            assertEquals(-3, currentVersion(c));
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM data_version"));
            assertFalse(SchemaInspector.capture(c, dialect).columnsByTable().get("skin").contains("properties"), "负版本不得执行 v4");
            assertTableMissingOrEmpty(c, dialect, "account_login_state", "负版本不得回填登录态");
            assertTableMissingOrEmpty(c, dialect, "account_two_factor", "负版本不得建 v5 表");
            assertTableMissingOrEmpty(c, dialect, "two_factor_enrollment", "负版本不得建 v5 表");
            assertTableMissingOrEmpty(c, dialect, "player_playtime", "负版本不得写入 v2 表");
            assertTableMissingOrEmpty(c, dialect, "playtime_session", "负版本不得写入 v2 表");
            verifyAccountsOriginalColumns(c, profile);
        }
    }

    // ------------------------------------------------------------------ 用例 6：新库直接建表 vs 老库迁移后结构一致

    @Test
    void freshAndLegacyMigratedSchemasHaveIdenticalTablesColumnsIndexesAndForeignKeys() throws Exception {
        DialectBackend freshDb = newDatabase();
        new DatabaseSchemaManager(freshDb.dialect().key()).bootstrap(freshDb.dataSource());

        DialectBackend legacyDb = newDatabase();
        try (Connection c = legacyDb.openConnection()) {
            createBaselineSchema(c, legacyDb.dialect());
            LegacyFixtures.seedLegacy(c, legacyDb.dialect(), LegacyFixtures.Profile.compact());
        }
        new DatabaseSchemaManager(legacyDb.dialect().key()).bootstrap(legacyDb.dataSource());

        SchemaInspector.SchemaSnapshot fresh;
        SchemaInspector.SchemaSnapshot migrated;
        try (Connection c = freshDb.openConnection()) {
            fresh = SchemaInspector.capture(c, freshDb.dialect());
        }
        try (Connection c = legacyDb.openConnection()) {
            migrated = SchemaInspector.capture(c, legacyDb.dialect());
        }

        assertEquals(new TreeSet<>(EXPECTED_TABLES), new TreeSet<>(fresh.columnsByTable().keySet()));
        assertEquals(new TreeSet<>(EXPECTED_TABLES), new TreeSet<>(migrated.columnsByTable().keySet()));
        SchemaInspector.NormalizedSchema freshNormalized = fresh.normalized(freshDb.dialect());
        SchemaInspector.NormalizedSchema migratedNormalized = migrated.normalized(legacyDb.dialect());
        assertEquals(freshNormalized.columnsByTable(), migratedNormalized.columnsByTable(),
                "新空库直接建出的表/列集合 与 1.8.0 老库迁移后的必须一致");
        assertEquals(freshNormalized.indexes(), migratedNormalized.indexes(),
                "新空库直接建出的索引 与 1.8.0 老库迁移后的必须一致");
        assertEquals(freshNormalized.foreignKeys(), migratedNormalized.foreignKeys(),
                "新空库直接建出的外键 与 1.8.0 老库迁移后的必须一致");
        assertSameColumnMetadata(freshDb, legacyDb, freshDb.dialect());
        assertLatestStructure(fresh);
        assertLatestStructure(migrated);

        // 关键约束逐项点名（失败消息直接可读）
        for (SchemaInspector.SchemaSnapshot snapshot : List.of(fresh, migrated)) {
            String which = snapshot == fresh ? "新库" : "老库迁移后";
            assertHasPrimaryKey(snapshot, "player_playtime", List.of("account"), which);
            assertHasUniqueIndex(snapshot, "player_playtime", List.of("mc_uuid"), which);
            assertHasPrimaryKey(snapshot, "playtime_session", List.of("session_id"), which);
            assertHasIndex(snapshot, "playtime_session", List.of("account", "started_at"), false, which);
            assertHasIndex(snapshot, "playtime_session", List.of("mc_uuid", "started_at"), false, which);
            assertHasForeignKey(snapshot, "player_playtime", List.of("account"), "account", List.of("account"), which);
            assertHasForeignKey(snapshot, "playtime_session", List.of("account"), "account", List.of("account"), which);
            assertHasPrimaryKey(snapshot, "account_login_state", List.of("account"), which);
            assertHasForeignKey(snapshot, "account_login_state", List.of("account"), "account", List.of("account"), which);
            assertHasPrimaryKey(snapshot, "account_two_factor", List.of("account"), which);
            assertHasForeignKey(snapshot, "account_two_factor", List.of("account"), "account", List.of("account"), which);
            assertHasPrimaryKey(snapshot, "two_factor_enrollment", List.of("account"), which);
            assertHasForeignKey(snapshot, "two_factor_enrollment", List.of("account"), "account", List.of("account"), which);
            assertHasForeignKey(snapshot, "skin", List.of("mc_uuid"), "account", List.of("mc_uuid"), which);
        }
    }

    /**
     * 额外覆盖：不经 bootstrap 的 initializeTables，直接调用 public migrate(connection, false) 时，
     * 被测类内置的 v2/v3/v4/v5 DDL 建出的结构与最新 SQL/<dialect>/*.sql 新库结构一致。
     */
    @Test
    void directMigrateOnLegacyBaselineMatchesFreshBootstrapSchema() throws Exception {
        DialectBackend freshDb = newDatabase();
        new DatabaseSchemaManager(freshDb.dialect().key()).bootstrap(freshDb.dataSource());

        DialectBackend legacyDb = newDatabase();
        DatabaseDialect dialect = legacyDb.dialect();
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        long started;
        long finished;
        SchemaInspector.SchemaSnapshot migrated;
        try (Connection c = legacyDb.openConnection()) {
            createBaselineSchema(c, dialect);
            LegacyFixtures.seedLegacy(c, dialect, profile);
            assertFalse(SchemaInspector.capture(c, dialect).columnsByTable().containsKey("data_version"));
            started = System.currentTimeMillis();
            new DatabaseSchemaManager(dialect.key()).migrate(c, false);
            finished = System.currentTimeMillis();
            assertVersion(c, 6);
            migrated = SchemaInspector.capture(c, dialect);
            verifyAccountsOriginalColumns(c, profile);
            verifyLoginStateBackfilled(c, profile, started, finished);
            verifySkinBackfilled(c, profile);
        }
        SchemaInspector.SchemaSnapshot fresh;
        try (Connection c = freshDb.openConnection()) {
            fresh = SchemaInspector.capture(c, freshDb.dialect());
        }
        SchemaInspector.NormalizedSchema freshNormalized = fresh.normalized(freshDb.dialect());
        SchemaInspector.NormalizedSchema migratedNormalized = migrated.normalized(dialect);
        assertEquals(freshNormalized.columnsByTable(), migratedNormalized.columnsByTable(),
                "直接 migrate(conn,false) 内置 DDL 建出的表/列必须与最新 DDL 新库一致");
        assertEquals(freshNormalized.indexes(), migratedNormalized.indexes(),
                "直接 migrate(conn,false) 内置 DDL 建出的索引必须与最新 DDL 新库一致");
        assertEquals(freshNormalized.foreignKeys(), migratedNormalized.foreignKeys(),
                "直接 migrate(conn,false) 内置 DDL 建出的外键必须与最新 DDL 新库一致");
        assertSameColumnMetadata(freshDb, legacyDb, dialect);
        assertLatestStructure(migrated);
    }

    // ------------------------------------------------------------------ 新增：空基线 / 初始化语义与原子性 / 权限提示 / 回填边界 / 锁 / 连接池

    /**
     * 1.8.0 基线结构但零行数据：v3/v4 回填必须零行成功、无 NPE/除零，二次 bootstrap 幂等。
     */
    @Test
    void legacyBaselineWithoutRowsMigratesToLatestVersion() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        try (Connection c = db.openConnection()) {
            createBaselineSchema(c, dialect);
            SchemaSnapshot baseline = SchemaInspector.capture(c, dialect);
            assertEquals(new TreeSet<>(BASELINE_TABLES), new TreeSet<>(baseline.columnsByTable().keySet()));
        }

        DatabaseSchemaManager manager = manager(db);
        manager.bootstrap(db.dataSource());

        SchemaSnapshot migrated;
        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            migrated = SchemaInspector.capture(c, dialect);
            assertLatestStructure(migrated);
            for (String table : EXPECTED_TABLES) {
                int expected = table.equals("data_version") ? 1 : 0;
                assertEquals(expected, queryInt(c, "SELECT COUNT(*) FROM " + table), "空基线迁移后行数: " + table);
            }
        }

        manager.bootstrap(db.dataSource());
        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            assertEquals(migrated.normalized(dialect), SchemaInspector.capture(c, dialect).normalized(dialect),
                    "空基线二次 bootstrap 结构不得变化");
            for (String table : EXPECTED_TABLES) {
                int expected = table.equals("data_version") ? 1 : 0;
                assertEquals(expected, queryInt(c, "SELECT COUNT(*) FROM " + table), "空基线二次 bootstrap 行数: " + table);
            }
        }
    }

    /**
     * public initializeTables 只对缺失表建表：已存在的 5 张 1.8.0 旧表（含 skin 无 properties）不得被重建/ALTER，
     * 数据原样保留；缺失的 6 张表（v2/v3/v5 与 data_version）按最新结构建为空表；重复调用为 no-op；随后 bootstrap 仍能完成到 v5。
     */
    @Test
    void initializeTablesCreatesOnlyMissingTablesAndLeavesExistingTablesUntouched() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        DatabaseSchemaManager manager = manager(db);
        Map<String, List<String>> legacyBefore;
        List<String> missingTables = EXPECTED_TABLES.stream().filter(table -> !BASELINE_TABLES.contains(table)).toList();
        assertEquals(List.of("account_login_state", "account_two_factor", "data_version", "player_playtime",
                "playtime_session", "two_factor_enrollment"), missingTables);
        try (Connection c = db.openConnection()) {
            createBaselineSchema(c, dialect);
            LegacyFixtures.seedLegacy(c, dialect, profile);
            SchemaSnapshot before = SchemaInspector.capture(c, dialect);
            SchemaInspector.NormalizedSchema beforeNormalized = before.normalized(dialect);
            Map<String, List<String>> beforeDetails = SchemaInspector.columnDetails(c, dialect);
            legacyBefore = snapshotLegacyUnchangedProjection(c);
            assertEquals(new TreeSet<>(BASELINE_TABLES), new TreeSet<>(before.columnsByTable().keySet()));
            assertFalse(before.columnsByTable().get("skin").contains("properties"));

            manager.initializeTables(c);

            SchemaSnapshot after = SchemaInspector.capture(c, dialect);
            SchemaInspector.NormalizedSchema afterNormalized = after.normalized(dialect);
            assertEquals(new TreeSet<>(EXPECTED_TABLES), new TreeSet<>(after.columnsByTable().keySet()),
                    "initializeTables 应只补齐缺失的 6 张表");
            for (String table : BASELINE_TABLES) {
                assertEquals(before.columnsByTable().get(table), after.columnsByTable().get(table),
                        "已存在表的列集合/顺序不得被 initializeTables 改动: " + table);
                assertEquals(indexesOf(beforeNormalized, table), indexesOf(afterNormalized, table),
                        "已存在表的索引不得被 initializeTables 重建/改动: " + table);
                assertEquals(foreignKeysOf(beforeNormalized, table), foreignKeysOf(afterNormalized, table),
                        "已存在表的外键不得被 initializeTables 改动: " + table);
            }
            assertFalse(after.columnsByTable().get("skin").contains("properties"),
                    "旧 skin 表存在时 initializeTables 不得加 properties 列（v4 才加）");
            for (String table : missingTables) {
                assertEquals(new TreeSet<>(EXPECTED_COLUMNS.get(table)), new TreeSet<>(after.columnsByTable().get(table)),
                        "新表列集合: " + table);
                assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM " + table), "initializeTables 只建空表，不得回填: " + table);
            }
            assertEquals(legacyBefore, snapshotLegacyUnchangedProjection(c), "旧 5 表数据及原列必须原样保留");

            Map<String, List<String>> afterDetails = SchemaInspector.columnDetails(c, dialect);
            manager.initializeTables(c);
            assertEquals(afterNormalized, SchemaInspector.capture(c, dialect).normalized(dialect),
                    "第二次 initializeTables 必须是 no-op（表/索引/外键不变）");
            assertEquals(afterDetails, SchemaInspector.columnDetails(c, dialect), "第二次 initializeTables 不得改动列定义");
            assertEquals(legacyBefore, snapshotLegacyUnchangedProjection(c), "第二次 initializeTables 不得改动数据");
        }

        long started = System.currentTimeMillis();
        manager.bootstrap(db.dataSource());
        long finished = System.currentTimeMillis();
        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            assertLatestStructure(SchemaInspector.capture(c, dialect));
            verifyAccountsOriginalColumns(c, profile);
            verifyLoginStateBackfilled(c, profile, started, finished);
            verifySkinBackfilled(c, profile);
            assertEquals(legacyBefore, snapshotLegacyUnchangedProjection(c), "迁移后旧表旧列数据仍不得改变");
        }
    }

    /**
     * 多语句建表脚本中途失败（SQLite 用真实索引重名；SQL Server 索引名按表作用域无法真实重名，改为连接代理让第 2 条
     * CREATE INDEX 抛错；MySQL 建表脚本均为单语句，用连接代理让 CREATE TABLE 失败）必须整体回滚该脚本、恢复 autoCommit、
     * 不误报权限提示，且故障解除后可重试补齐。
     */
    @Test
    void initializeTablesMidScriptFailureRollsBackWholeScriptAndCanBeRetried() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        DatabaseSchemaManager manager = manager(db);
        try (Connection raw = db.openConnection()) {
            assertTrue(raw.getAutoCommit());
            IllegalStateException failure;
            if (dialect == DatabaseDialect.SQLITE) {
                executeUpdate(raw, "CREATE TABLE collision_holder (id INTEGER)");
                executeUpdate(raw, "CREATE INDEX ix_login_throttle_locked_until ON collision_holder (id)");
                failure = assertThrows(IllegalStateException.class, () -> manager.initializeTables(raw));
            } else if (dialect == DatabaseDialect.SQLSERVER) {
                Connection faulty = FaultInjectingConnections.alwaysFailOn(raw,
                        sql -> sql.contains("CREATE INDEX ix_login_throttle_locked_until"), 2714,
                        "injected CREATE INDEX failure");
                failure = assertThrows(IllegalStateException.class, () -> manager.initializeTables(faulty));
            } else {
                Connection faulty = FaultInjectingConnections.alwaysFailOn(raw,
                        sql -> sql.toLowerCase(Locale.ROOT).startsWith("create table `login_throttle`"), 1050,
                        "injected CREATE TABLE failure");
                failure = assertThrows(IllegalStateException.class, () -> manager.initializeTables(faulty));
            }
            assertTrue(failure.getMessage().contains("数据库表初始化失败"), "实际: " + failure.getMessage());
            assertTrue(failure.getMessage().contains(dialect == DatabaseDialect.SQLITE ? "already exists" : "injected"),
                    "应保留底层原因，实际: " + failure.getMessage());
            assertFalse(failure.getMessage().contains("缺少 CREATE / ALTER / INDEX 等 DDL 权限"),
                    "普通建表失败不得误报成权限不足: " + failure.getMessage());
            assertNotNull(failure.getCause(), "应保留底层异常");
            assertTrue(raw.getAutoCommit(), "失败后必须恢复 autoCommit=true（不能把半开事务留给后续连接使用）");

            SchemaSnapshot afterFailure = SchemaInspector.capture(raw, dialect);
            assertTrue(afterFailure.columnsByTable().containsKey("account"), "失败前已提交的脚本应保留: account");
            assertTrue(afterFailure.columnsByTable().containsKey("account_login_state"), "失败前已提交的脚本应保留: account_login_state");
            assertTrue(afterFailure.columnsByTable().containsKey("account_two_factor"), "失败前已提交的脚本应保留: account_two_factor");
            assertTrue(afterFailure.columnsByTable().containsKey("data_version"), "失败前已提交的脚本应保留: data_version");
            assertFalse(afterFailure.columnsByTable().containsKey("login_throttle"),
                    "失败脚本不得留下半套结构（login_throttle 表必须随索引失败一起回滚）");
            assertFalse(afterFailure.columnsByTable().containsKey("two_factor_enrollment"),
                    "失败后尚未执行到的建表脚本不得留下表: two_factor_enrollment");

            if (dialect == DatabaseDialect.SQLITE) {
                executeUpdate(raw, "DROP TABLE collision_holder");
            }
            manager.initializeTables(raw);
            SchemaSnapshot retried = SchemaInspector.capture(raw, dialect);
            assertEquals(new TreeSet<>(EXPECTED_TABLES), new TreeSet<>(retried.columnsByTable().keySet()),
                    "故障解除后重试应补齐全部 11 张表");
            assertLatestStructure(retried);
        }
    }

    /**
     * 无 DDL 权限的初始化失败（JDBC 代理注入各数据方言语义对应的权限错误码/消息）：
     * 异常必须给出中文权限说明 + 手工建表/迁移脚本路径 + 置版本指引，并保留原始错误；失败后 autoCommit 恢复且可重试。
     */
    @Test
    void permissionDeniedDuringInitializationReportsManualMigrationHint() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        DatabaseSchemaManager manager = manager(db);
        try (Connection raw = db.openConnection()) {
            int code = dialectErrorCode(dialect);
            String root = dialectErrorMessage(dialect);
            Connection faulty = dialect == DatabaseDialect.SQLITE
                    ? FaultInjectingConnections.alwaysFailOn(raw,
                    sql -> sql.toUpperCase(Locale.ROOT).contains("CREATE INDEX"), code, root)
                    : FaultInjectingConnections.alwaysFailOn(raw,
                    sql -> sql.trim().toUpperCase(Locale.ROOT).startsWith("CREATE TABLE"), code, root);
            IllegalStateException failure = assertThrows(IllegalStateException.class, () -> manager.initializeTables(faulty));
            String text = failure.getMessage();
            assertTrue(text.contains("数据库表初始化失败"), "实际: " + text);
            assertTrue(text.contains("当前数据库账号缺少 CREATE / ALTER / INDEX 等 DDL 权限"), "实际: " + text);
            assertTrue(text.contains("SQL/migration/" + dialect.key() + "/manual-upgrade.sql"), "实际: " + text);
            assertTrue(text.contains("新空库请按 SQL/" + dialect.key() + "/*.sql 手工建表"), "实际: " + text);
            assertTrue(text.contains("data_version.version 置为 6"), "实际: " + text);
            assertFalse(text.contains("data_version.version 置为 5"), "提示必须使用最新版本号 6: " + text);
            assertTrue(text.contains("原始错误: " + root), "实际: " + text);
            assertNotNull(failure.getCause(), "应保留原始 SQLException");
            assertTrue(failure.getCause() instanceof SQLException, "cause 应为 SQLException");
            assertEquals(code, ((SQLException) failure.getCause()).getErrorCode(), "原始方言错误码应保留");
            assertTrue(raw.getAutoCommit(), "失败后 autoCommit 必须恢复 true");

            SchemaSnapshot afterFailure = SchemaInspector.capture(raw, dialect);
            assertFalse(afterFailure.columnsByTable().containsKey("login_throttle"), "失败脚本不得留下半套表");
            if (dialect == DatabaseDialect.SQLITE) {
                assertTrue(afterFailure.columnsByTable().containsKey("account"), "失败前已提交的单语句脚本应保留");
                assertTrue(afterFailure.columnsByTable().containsKey("account_login_state"));
                assertTrue(afterFailure.columnsByTable().containsKey("account_two_factor"),
                        "失败前已提交的单语句脚本应保留: account_two_factor");
                assertTrue(afterFailure.columnsByTable().containsKey("data_version"));
            } else {
                assertFalse(afterFailure.columnsByTable().containsKey("account"), "首个建表脚本失败不得留下 account 表");
            }
            manager.initializeTables(raw);
            SchemaSnapshot retried = SchemaInspector.capture(raw, dialect);
            assertEquals(new TreeSet<>(EXPECTED_TABLES), new TreeSet<>(retried.columnsByTable().keySet()),
                    "故障解除后重试应补齐全部 11 张表");
            assertLatestStructure(retried);
        }
    }

    /**
     * v4 的 ALTER 权限不足（代理注入）：异常必须带版本/步骤名 + 手工迁移脚本 + 置最新版本号 6 的提示；版本号不升；
     * 不得遗留半开事务/autoCommit；命名锁或 SQLite 写锁必须释放（原连接仍存活时另一会话可立即取得锁）；
     * 故障解除后同一连接重试 migrate 可完成 v4 回填并继续执行 v5。
     */
    @Test
    void permissionDeniedDuringV4MigrationReportsStepHintKeepsVersionAndReleasesLock() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        DatabaseSchemaManager manager = manager(db);
        try (Connection raw = db.openConnection()) {
            createVersion3Database(raw, dialect, profile);
            assertFalse(SchemaInspector.capture(raw, dialect).columnsByTable().get("skin").contains("properties"));
            int code = dialectErrorCode(dialect);
            String root = dialectErrorMessage(dialect);
            Connection faulty = FaultInjectingConnections.alwaysFailOn(raw,
                    sql -> sql.trim().toUpperCase(Locale.ROOT).startsWith("ALTER TABLE"), code, root);

            IllegalStateException failure = assertThrows(IllegalStateException.class, () -> manager.migrate(faulty, false));
            String text = failure.getMessage();
            assertTrue(text.contains("数据库结构迁移失败 [版本 4 / 皮肤属性列]"), "实际: " + text);
            assertTrue(text.contains("SQL/migration/" + dialect.key() + "/manual-upgrade.sql"), "实际: " + text);
            assertTrue(text.contains("data_version.version 置为 6"), "手工迁移提示必须指向最新版本 6，实际: " + text);
            assertFalse(text.contains("data_version.version 置为 5"), "手工迁移提示不得停留在旧版本 5: " + text);
            assertTrue(text.contains(root), "应含根因: " + text);
            assertNotNull(failure.getCause(), "应保留底层异常");
            assertTrue(raw.getAutoCommit(), "失败后 autoCommit 必须保持/恢复 true");

            assertVersion(raw, 3);
            SchemaSnapshot afterFailure = SchemaInspector.capture(raw, dialect);
            assertFalse(afterFailure.columnsByTable().get("skin").contains("properties"), "ALTER 失败后不得出现 properties 列");
            assertFalse(afterFailure.columnsByTable().containsKey("account_two_factor"), "v4 失败后 v5 不得执行");
            assertFalse(afterFailure.columnsByTable().containsKey("two_factor_enrollment"), "v4 失败后 v5 不得执行");
            verifyManualLoginStatePreserved(raw, profile);
            verifyAccountsOriginalColumns(raw, profile);
            assertEquals(profile.expectedSkinRows(), queryInt(raw, "SELECT COUNT(*) FROM skin"), "skin 行数不得变化");

            // 原连接 raw 仍打开：若锁未释放，另一会话立即取锁会失败（MySQL/SQL Server timeout 0；SQLite busy_timeout 200ms）
            try (Connection probe = db.openConnection()) {
                if (dialect == DatabaseDialect.SQLITE) {
                    DialectSql.execute(probe, "PRAGMA busy_timeout = 200");
                    DialectSql.execute(probe, "BEGIN IMMEDIATE");
                    DialectSql.execute(probe, "ROLLBACK");
                } else {
                    assertTrue(db.acquireMigrationLock(probe, DatabaseSchemaManager.MIGRATION_LOCK_NAME),
                            "迁移失败后必须释放命名迁移锁（原连接仍存活）");
                    db.releaseMigrationLock(probe, DatabaseSchemaManager.MIGRATION_LOCK_NAME);
                }
            }

            // 故障解除后，同一连接重试成功
            manager.migrate(raw, false);
            assertVersion(raw, 6);
            assertLatestStructure(SchemaInspector.capture(raw, dialect));
            verifyAccountsOriginalColumns(raw, profile);
            verifyManualLoginStatePreserved(raw, profile);
            verifySkinBackfilled(raw, profile);
        }
    }

    /**
     * 空库首启时锁被其他会话占用：bootstrap（1 秒超时）必须失败且不得创建任何表；释放锁后正常 bootstrap 可到 v5。
     */
    @Test
    void lockHeldOnFreshDatabaseAbortsWithoutCreatingAnyTableAndSucceedsAfterRelease() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        DatabaseSchemaManager shortTimeoutManager = new DatabaseSchemaManager(dialect, 1);
        try (Connection lockHolder = db.openConnection()) {
            if (dialect == DatabaseDialect.SQLITE) {
                DialectSql.execute(lockHolder, "BEGIN IMMEDIATE");
            } else {
                assertTrue(db.acquireMigrationLock(lockHolder, DatabaseSchemaManager.MIGRATION_LOCK_NAME));
            }
            try {
                long t0 = System.nanoTime();
                IllegalStateException failure = assertThrows(IllegalStateException.class,
                        () -> shortTimeoutManager.bootstrap(db.dataSource()));
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
                if (dialect == DatabaseDialect.SQLITE) {
                    assertTrue(failure.getMessage().contains("获取 SQLite 写锁"), "实际: " + failure.getMessage());
                    assertTrue(failure.getMessage().contains("数据库结构迁移失败"), "实际: " + failure.getMessage());
                } else {
                    assertTrue(failure.getMessage().contains("无法获取数据库迁移锁"), "实际: " + failure.getMessage());
                    assertTrue(failure.getMessage().contains(DatabaseSchemaManager.MIGRATION_LOCK_NAME), "实际: " + failure.getMessage());
                }
                assertTrue(elapsedMs >= 500, "应等待接近配置的 1 秒超时（实际 " + elapsedMs + " ms）");
                try (Connection probe = db.openConnection()) {
                    int tableCount = switch (dialect) {
                        case SQLITE -> queryInt(probe,
                                "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'");
                        case MYSQL -> queryInt(probe,
                                "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE()");
                        case SQLSERVER -> queryInt(probe, "SELECT COUNT(*) FROM sys.tables WHERE is_ms_shipped = 0");
                    };
                    assertEquals(0, tableCount, "拿不到锁时 bootstrap 不得创建任何表");
                }
            } finally {
                if (dialect == DatabaseDialect.SQLITE) DialectSql.execute(lockHolder, "ROLLBACK");
                else db.releaseMigrationLock(lockHolder, DatabaseSchemaManager.MIGRATION_LOCK_NAME);
            }
        }

        new DatabaseSchemaManager(dialect.key()).bootstrap(db.dataSource());
        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            assertLatestStructure(SchemaInspector.capture(c, dialect));
            for (String table : EXPECTED_TABLES) {
                int expected = table.equals("data_version") ? 1 : 0;
                assertEquals(expected, queryInt(c, "SELECT COUNT(*) FROM " + table), "释放锁后应正常建空表: " + table);
            }
        }
    }

    /**
     * 并发首启回归（原缺陷：initializeTables 在锁外，双实例首启时后完成者报“表已存在”启动失败）：
     * 第一实例已拿到迁移锁/SQLite 写锁、刚要通过第一条 CREATE TABLE 但暂停；此时第二实例（1 秒超时）bootstrap
     * 必须因拿不到锁而中止且不得创建任何表；放行第一实例后其 bootstrap 成功到 v5，再次普通 bootstrap 幂等。
     */
    @Test
    void concurrentFreshBootstrapSerializesOnLockWithoutDuplicatedDdl() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        CountDownLatch firstAtDdl = new CountDownLatch(1);
        CountDownLatch resumeFirst = new CountDownLatch(1);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (Connection rawFirst = db.openConnection()) {
            Connection paused = PausingConnections.pauseOnceOn(rawFirst,
                    sql -> sql.trim().toUpperCase(Locale.ROOT).startsWith("CREATE TABLE"), firstAtDdl, resumeFirst);
            Future<Throwable> firstResult = worker.submit(() -> {
                try {
                    new DatabaseSchemaManager(dialect.key()).bootstrap(PausingConnections.dataSourceOf(paused));
                    return null;
                } catch (Throwable t) {
                    return t;
                }
            });
            try {
                assertTrue(firstAtDdl.await(15, TimeUnit.SECONDS), "第一实例未到达首个 CREATE TABLE");
                DatabaseSchemaManager shortTimeout = new DatabaseSchemaManager(dialect, 1);
                long t0 = System.nanoTime();
                IllegalStateException failure = assertThrows(IllegalStateException.class,
                        () -> shortTimeout.bootstrap(db.dataSource()));
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
                if (dialect == DatabaseDialect.SQLITE) {
                    assertTrue(failure.getMessage().contains("获取 SQLite 写锁"), "实际: " + failure.getMessage());
                } else {
                    assertTrue(failure.getMessage().contains("无法获取数据库迁移锁"), "实际: " + failure.getMessage());
                }
                assertTrue(elapsedMs >= 500, "第二实例应等待锁超时（约 1 秒，实际 " + elapsedMs + " ms）");
                try (Connection probe = db.openConnection()) {
                    int tableCount = switch (dialect) {
                        case SQLITE -> queryInt(probe,
                                "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'");
                        case MYSQL -> queryInt(probe,
                                "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE()");
                        case SQLSERVER -> queryInt(probe, "SELECT COUNT(*) FROM sys.tables WHERE is_ms_shipped = 0");
                    };
                    assertEquals(0, tableCount, "第二实例拿不到锁时不得执行任何建表 DDL");
                }
            } finally {
                resumeFirst.countDown();
            }
            Throwable firstFailure = firstResult.get(30, TimeUnit.SECONDS);
            assertNull(firstFailure, () -> "持锁的第一实例 bootstrap 不应失败: " + firstFailure);
        } finally {
            resumeFirst.countDown();
            worker.shutdownNow();
            worker.awaitTermination(10, TimeUnit.SECONDS);
        }
        SchemaSnapshot before;
        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            before = SchemaInspector.capture(c, dialect);
            assertLatestStructure(before);
        }
        // 第三个实例（普通管理器）首启同一库：应走幂等路径，版本仍 5、结构不变
        new DatabaseSchemaManager(dialect.key()).bootstrap(db.dataSource());
        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            assertEquals(before.normalized(dialect), SchemaInspector.capture(c, dialect).normalized(dialect));
        }
    }

    /**
     * 部分回填恢复：分子手工补齐一半登录态（卡号带标记时间）；bootstrap 只补缺失行，不得重写已有行；
     * 已有行保持标记时间，补插行 last_login_time=NULL 且同批 updated_at 一致、落在本次时间窗内。
     */
    @Test
    void recoversFromPartiallyCompletedV3BackfillWithoutRewritingExistingRows() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        DatabaseSchemaManager manager = manager(db);
        try (Connection c = db.openConnection()) {
            createVersion2Database(c, dialect, profile);
            createLatestTable(c, dialect, "account_login_state");
            manualBackfillLoginStatePartial(c, profile);
            assertEquals(profile.total() / 2, queryInt(c, "SELECT COUNT(*) FROM account_login_state"));
            DialectSql.createLoginStateWriteGuard(c, dialect);
        }

        long started = System.currentTimeMillis();
        manager.bootstrap(db.dataSource());
        long finished = System.currentTimeMillis();

        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            assertLatestStructure(SchemaInspector.capture(c, dialect));
            verifyAccountsOriginalColumns(c, profile);
            verifyPartialV3Backfill(c, profile, started, finished);
            verifySkinBackfilled(c, profile);
        }
    }

    /**
     * 已有登录态行与 account.last_login_ip 冲突（非空不一致；或 account 为 NULL/空串而登录态残留旧 IP）：
     * v3 必须报“回填校验失败”且不覆盖冲突行、不升版本；失败不改动任何数据、不升到 v4，也不执行 v5 回填/数据迁移；
     * SQLite 整个初始化事务回滚，MySQL/SQL Server 的 initializeTables 在迁移前按最新完整结构补建了空的 v5 表，
     * 属于既有启动语义（建表与版本迁移分离），断言只允许“空表存在”，不得有 v5 业务数据。修正冲突行后可升级到 6。
     */
    @Test
    void v3BackfillConflictingWithExistingLoginStateAbortsAndCanBeRepaired() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        DatabaseSchemaManager manager = manager(db);
        Map<String, List<String>> conflictBefore;
        try (Connection c = db.openConnection()) {
            createVersion2Database(c, dialect, profile);
            createLatestTable(c, dialect, "account_login_state");
            manualBackfillLoginState(c, profile);
            // account[0].last_login_ip = "203.0.113.1"（非空），登录态错写为另一个非空 IP
            assertEquals(1, executeUpdate(c, "UPDATE account_login_state SET last_login_ip = ? WHERE account = ?",
                    "198.51.100.250", LegacyFixtures.accountName(0)));
            // account[2].last_login_ip 原值为 NULL，登录态却残留非空 IP
            assertNull(LegacyFixtures.rawLastLoginIp(2));
            assertEquals(1, executeUpdate(c, "UPDATE account_login_state SET last_login_ip = ? WHERE account = ?",
                    "203.0.113.9", LegacyFixtures.accountName(2)));
            conflictBefore = snapshotBeforeV5Tables(c);
        }

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> manager.bootstrap(db.dataSource()));
        assertTrue(failure.getMessage().contains("数据库结构迁移失败 [版本 3 / 账号登录态表]"), "实际: " + failure.getMessage());
        assertTrue(failure.getMessage().contains("account_login_state 回填校验失败"), "实际: " + failure.getMessage());
        assertNotNull(failure.getCause(), "应保留底层原因");

        try (Connection c = db.openConnection()) {
            assertVersion(c, 2);
            SchemaSnapshot afterFailure = SchemaInspector.capture(c, dialect);
            assertFalse(afterFailure.columnsByTable().get("skin").contains("properties"),
                    "v3 校验失败后不得升到 v4");
            if (dialect == DatabaseDialect.SQLITE) {
                assertFalse(afterFailure.columnsByTable().containsKey("account_two_factor"),
                        "SQLite 初始化/迁移同一事务失败回滚，不得留下 v5 空表");
                assertFalse(afterFailure.columnsByTable().containsKey("two_factor_enrollment"),
                        "SQLite 初始化/迁移同一事务失败回滚，不得留下 v5 空表");
            } else {
                assertTrue(afterFailure.columnsByTable().containsKey("account_two_factor"),
                        "外部方言 initializeTables 先按最新结构补表（空表），不得误认为已执行 v5 数据迁移");
                assertTrue(afterFailure.columnsByTable().containsKey("two_factor_enrollment"));
                assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM account_two_factor"),
                        "v3 校验失败后 v5 表必须为空");
                assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM two_factor_enrollment"),
                        "v3 校验失败后 v5 表必须为空");
            }
            assertEquals(conflictBefore, snapshotBeforeV5Tables(c), "回填校验失败不得改写/覆盖任何行（含冲突行与版本号）");
            verifyAccountsOriginalColumns(c, profile);
        }

        try (Connection c = db.openConnection()) {
            assertEquals(1, executeUpdate(c, "UPDATE account_login_state SET last_login_ip = ? WHERE account = ?",
                    LegacyFixtures.normalizedLastLoginIp(0), LegacyFixtures.accountName(0)));
            assertEquals(1, executeUpdate(c, "UPDATE account_login_state SET last_login_ip = ? WHERE account = ?",
                    (Object) LegacyFixtures.normalizedLastLoginIp(2), LegacyFixtures.accountName(2)));
        }
        manager.bootstrap(db.dataSource());
        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            assertLatestStructure(SchemaInspector.capture(c, dialect));
            verifyAccountsOriginalColumns(c, profile);
            verifyManualLoginStatePreserved(c, profile);
            verifySkinBackfilled(c, profile);
        }
    }

    /**
     * 版本号被人为回退到 1（但结构/数据已是 v6 且已完成回填）：重放 v2/v3/v4/v5/v6 只能校验并补版本号，
     * 不得重写 account_login_state / skin / account_two_factor（写守护触发器未被触发）、不得重建或清理已有数据的 v5 表，
     * 也不得改动列定义；已暂停（enabled=false）的绑定在 v6 重放后仍为 false，不得被改回 true。
     */
    @Test
    void rerunningStepsFromLoweredVersionOnMigratedSchemaIsIdempotentWithoutRewritingData() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        DatabaseSchemaManager manager = manager(db);
        try (Connection c = db.openConnection()) {
            createBaselineSchema(c, dialect);
            LegacyFixtures.seedLegacy(c, dialect, profile);
        }
        long started = System.currentTimeMillis();
        manager.bootstrap(db.dataSource());
        long finished = System.currentTimeMillis();

        SchemaSnapshot migratedSchema;
        Map<String, List<String>> detailsBefore;
        Map<String, List<String>> rowsBeforeLowered;
        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            migratedSchema = SchemaInspector.capture(c, dialect);
            assertLatestStructure(migratedSchema);
            detailsBefore = SchemaInspector.columnDetails(c, dialect);
            verifyLoginStateBackfilled(c, profile, started, finished);
            verifySkinBackfilled(c, profile);
            DialectSql.createLoginStateWriteGuard(c, dialect);
            DialectSql.createSkinWriteGuard(c, dialect);
            insertTwoFactorMarkerRows(c, LegacyFixtures.accountName(0));
            assertEquals(1, executeUpdate(c, "UPDATE account_two_factor SET enabled = ? WHERE account = ?",
                    Boolean.FALSE, LegacyFixtures.accountName(0)), "把标记绑定置为已暂停（enabled=false）");
            DialectSql.createAccountTwoFactorWriteGuard(c, dialect);
            assertEquals(1, executeUpdate(c, "UPDATE data_version SET version = 1 WHERE id = 1"));
            rowsBeforeLowered = snapshotAllTables(c);
            assertEquals(1, currentVersion(c));
        }

        manager.bootstrap(db.dataSource());

        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            Map<String, List<String>> rowsAfter = snapshotAllTables(c);
            for (String table : EXPECTED_TABLES) {
                if (table.equals("data_version")) continue;
                assertEquals(rowsBeforeLowered.get(table), rowsAfter.get(table), "重放已完成的迁移步骤不得改写任何数据: " + table);
            }
            SchemaSnapshot after = SchemaInspector.capture(c, dialect);
            assertEquals(migratedSchema.normalized(dialect), after.normalized(dialect), "重放步骤后结构不得变化");
            assertEquals(detailsBefore, SchemaInspector.columnDetails(c, dialect), "重放步骤后列级元数据不得变化");
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM account_two_factor WHERE account = ? AND enabled = 0",
                    LegacyFixtures.accountName(0)), "重放 v6 不得把已暂停的 enabled=false 改回 true");
            verifyLoginStateBackfilled(c, profile, started, finished);
            verifySkinBackfilled(c, profile);
            verifyAccountsOriginalColumns(c, profile);
        }
    }

    /**
     * 新表语义：playtime_ms / counted_ms 默认 0 且非 NULL、可空列默认 NULL、负计数被拒绝（SQLite/SQL Server 的 CHECK、
     * MySQL 的 BIGINT UNSIGNED 严格模式）。
     */
    @Test
    void playtimeTablesDefaultZeroAndRejectNegativeCounters() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        new DatabaseSchemaManager(dialect.key()).bootstrap(db.dataSource());
        try (Connection c = db.openConnection()) {
            insertMinimalAccount(c, 9001L, "chk0001", "00000000-0000-3000-8000-000000009001");
            insertMinimalAccount(c, 9002L, "chk0002", "00000000-0000-3000-8000-000000009002");

            assertEquals(1, executeUpdate(c,
                    "INSERT INTO player_playtime (account, mc_uuid, updated_at) VALUES (?, ?, ?)",
                    "chk0001", "00000000-0000-3000-8000-000000009001", 1_700_000_000_123L));
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT playtime_ms, updated_at FROM player_playtime WHERE account = ?")) {
                ps.setString(1, "chk0001");
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(0L, rs.getLong(1), "playtime_ms 缺省应为 0");
                    assertFalse(rs.wasNull(), "playtime_ms 缺省不得为 NULL");
                    assertEquals(1_700_000_000_123L, rs.getLong(2));
                    assertFalse(rs.next());
                }
            }
            assertThrows(SQLException.class, () -> executeUpdate(c,
                            "INSERT INTO player_playtime (account, mc_uuid, playtime_ms, updated_at) VALUES (?, ?, ?, ?)",
                            "chk0002", "00000000-0000-3000-8000-000000009002", -1L, 1_700_000_000_123L),
                    "负 playtime_ms 必须被拒绝");
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM player_playtime"), "被拒绝的负值不得留下行");

            assertEquals(1, executeUpdate(c,
                    "INSERT INTO playtime_session (session_id, account, mc_uuid, started_at, created_at) VALUES (?, ?, ?, ?, ?)",
                    "sess-defaults", "chk0001", "00000000-0000-3000-8000-000000009001", 1_700_000_000_000L, 1_700_000_000_001L));
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT counted_ms, server_id, last_heartbeat_at, ended_at FROM playtime_session WHERE session_id = ?")) {
                ps.setString(1, "sess-defaults");
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(0L, rs.getLong(1), "counted_ms 缺省应为 0");
                    assertFalse(rs.wasNull(), "counted_ms 缺省不得为 NULL");
                    assertNull(rs.getString(2), "server_id 缺省应为 NULL");
                    rs.getLong(3);
                    assertTrue(rs.wasNull(), "last_heartbeat_at 缺省应为 NULL");
                    rs.getLong(4);
                    assertTrue(rs.wasNull(), "ended_at 缺省应为 NULL");
                    assertFalse(rs.next());
                }
            }
            assertThrows(SQLException.class, () -> executeUpdate(c,
                            "INSERT INTO playtime_session (session_id, account, mc_uuid, started_at, counted_ms, created_at) VALUES (?, ?, ?, ?, ?, ?)",
                            "sess-negative", "chk0001", "00000000-0000-3000-8000-000000009001",
                            1_700_000_000_000L, -5L, 1_700_000_000_001L),
                    "负 counted_ms 必须被拒绝");
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM playtime_session"), "被拒绝的负值不得留下行");
        }
    }

    /**
     * SQLite 专用：另一连接持有 BEGIN IMMEDIATE 写锁时，bootstrap（1 秒 busy_timeout）在获取写锁阶段即失败：
     * 不得回填/建列/改版本，且耗时接近配置的 1 秒而非默认 3 秒；释放锁后正常 bootstrap 只补缺失部分、不重写已有回填行。
     */
    @Test
    void sqliteMigrationFailsFastWhenAnotherConnectionHoldsWriteLock() throws Exception {
        Assumptions.assumeTrue(sqliteWriteLockSupported(), "仅 SQLite 文件库：BEGIN IMMEDIATE 写锁竞争用例");
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        assertEquals(DatabaseDialect.SQLITE, dialect);
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        DatabaseSchemaManager manager = manager(db);
        try (Connection c = db.openConnection()) {
            createBaselineSchema(c, dialect);
            LegacyFixtures.seedLegacy(c, dialect, profile);
        }
        long firstStarted = System.currentTimeMillis();
        manager.bootstrap(db.dataSource());
        long firstFinished = System.currentTimeMillis();
        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            verifyLoginStateBackfilled(c, profile, firstStarted, firstFinished);
            verifySkinBackfilled(c, profile);
            assertEquals(2, executeUpdate(c, "DELETE FROM account_login_state WHERE account IN (?, ?)",
                    LegacyFixtures.accountName(0), LegacyFixtures.accountName(1)));
            assertEquals(1, executeUpdate(c, "UPDATE skin SET properties = NULL WHERE id = 1"));
            assertEquals(1, executeUpdate(c, "UPDATE data_version SET version = 1 WHERE id = 1"));
        }
        Map<String, List<String>> lockedBefore;
        SchemaSnapshot schemaBefore;
        try (Connection c = db.openConnection()) {
            lockedBefore = snapshotAllTables(c);
            schemaBefore = SchemaInspector.capture(c, dialect);
            assertEquals(profile.total() - 2, queryInt(c, "SELECT COUNT(*) FROM account_login_state"));
        }

        try (Connection lockHolder = db.openConnection()) {
            DialectSql.execute(lockHolder, "BEGIN IMMEDIATE");
            try {
                DatabaseSchemaManager shortTimeout = new DatabaseSchemaManager(DatabaseDialect.SQLITE, 1);
                long t0 = System.nanoTime();
                IllegalStateException failure = assertThrows(IllegalStateException.class,
                        () -> shortTimeout.bootstrap(db.dataSource()));
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
                assertTrue(failure.getMessage().contains("数据库结构迁移失败 [获取 SQLite 写锁"), "实际: " + failure.getMessage());
                assertNotNull(failure.getCause(), "应保留 SQLITE_BUSY 原因");
                assertTrue(elapsedMs >= 700, "busy_timeout=1000ms 应等待接近 1 秒（实际 " + elapsedMs + " ms）");
                assertTrue(elapsedMs <= 2800, "应使用 manager 配置的 1 秒超时而非驱动默认 3 秒（实际 " + elapsedMs + " ms）");
            } finally {
                DialectSql.execute(lockHolder, "ROLLBACK");
            }
            try (Connection c = db.openConnection()) {
                assertVersion(c, 1);
                assertEquals(lockedBefore, snapshotAllTables(c), "拿不到 SQLite 写锁时不得改动任何数据/版本/回填");
                assertEquals(schemaBefore.normalized(dialect), SchemaInspector.capture(c, dialect).normalized(dialect),
                        "拿不到 SQLite 写锁时不得改动结构");
            }
        }

        long secondStarted = System.currentTimeMillis();
        manager.bootstrap(db.dataSource());
        long secondFinished = System.currentTimeMillis();
        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            assertLatestStructure(SchemaInspector.capture(c, dialect));
            verifyAccountsOriginalColumns(c, profile);
            verifySkinBackfilled(c, profile);
            assertEquals(profile.total(), queryInt(c, "SELECT COUNT(*) FROM account_login_state"));
            int count = 0;
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT account, last_login_ip, last_login_time, updated_at FROM account_login_state ORDER BY account");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    int i = parseAccountIndex(rs.getString(1));
                    assertEquals(LegacyFixtures.normalizedLastLoginIp(i), rs.getString(2), "补回后的 IP 必须与旧列归一一致");
                    long lastLoginTime = rs.getLong(3);
                    assertTrue(rs.wasNull(), "补插行 last_login_time 应为 NULL");
                    long updatedAt = rs.getLong(4);
                    assertFalse(rs.wasNull());
                    if (i == 0 || i == 1) {
                        assertTrue(updatedAt >= secondStarted && updatedAt <= secondFinished,
                                "被删的 2 行应在第二次 bootstrap 补回（updated_at=" + updatedAt + "）");
                    } else {
                        assertTrue(updatedAt >= firstStarted && updatedAt <= firstFinished,
                                "已存在的登录态行不得在重试时被重写（updated_at=" + updatedAt + "）");
                    }
                    count++;
                }
            }
            assertEquals(profile.total(), count);
        }
    }

    /**
     * SQLite 专用（对应 DataBaseConfig 对 SQLite 的 Hikari maxPoolSize=1 + PRAGMA foreign_keys=ON）：
     * 经单连接池完成 1.8.0 基线 → v4 回填并建 v5 表；随后 v3 冲突失败（事务回滚、连接归还池），修复后池内复用同一连接重试成功，
     * 仅补插缺失行并回填皮肤，不改写既有登录态行。
     */
    @Test
    void sqliteHikariSingleConnectionPoolBootstrapsAndRecoversAfterFailedMigration() throws Exception {
        Assumptions.assumeTrue(sqliteWriteLockSupported(), "仅 SQLite 文件库：Hikari 单连接池用例");
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        assertEquals(DatabaseDialect.SQLITE, dialect);
        String jdbcUrl = db.jdbcUrl();
        assertNotNull(jdbcUrl, "SqliteBackend 应提供 jdbcUrl");
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        try (Connection c = db.openConnection()) {
            createBaselineSchema(c, dialect);
            LegacyFixtures.seedLegacy(c, dialect, profile);
        }
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(jdbcUrl);
        config.setDriverClassName("org.sqlite.JDBC");
        config.setMaximumPoolSize(1);
        config.setConnectionTimeout(10_000L);
        config.setConnectionInitSql("PRAGMA foreign_keys = ON");
        config.setPoolName("alogin-schema-it-sqlite");
        DatabaseSchemaManager manager = manager(db);
        try (HikariDataSource pool = new HikariDataSource(config)) {
            long firstStarted = System.currentTimeMillis();
            manager.bootstrap(pool);
            long firstFinished = System.currentTimeMillis();
            try (Connection c = pool.getConnection()) {
                assertVersion(c, 6);
                assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM data_version"));
                assertLatestStructure(SchemaInspector.capture(c, dialect));
                verifyLoginStateBackfilled(c, profile, firstStarted, firstFinished);
                verifySkinBackfilled(c, profile);
                assertEquals(1, queryInt(c, "PRAGMA foreign_keys"), "连接池 initSql 应开启 SQLite 外键");
                // 制造稳定可复现的 v3 冲突：1 行 IP 不一致 + 另 1 行缺失；版本退回 2 并置 1 行 skin.properties 为 NULL（v4 待办）
                assertEquals(1, executeUpdate(c, "UPDATE account_login_state SET last_login_ip = ? WHERE account = ?",
                        "198.51.100.250", LegacyFixtures.accountName(0)));
                assertEquals(1, executeUpdate(c, "DELETE FROM account_login_state WHERE account = ?",
                        LegacyFixtures.accountName(1)));
                assertEquals(1, executeUpdate(c, "UPDATE skin SET properties = NULL WHERE id = 1"));
                assertEquals(1, executeUpdate(c, "UPDATE data_version SET version = 2 WHERE id = 1"));
            }
            IllegalStateException failure = assertThrows(IllegalStateException.class, () -> manager.bootstrap(pool));
            assertTrue(failure.getMessage().contains("版本 3") && failure.getMessage().contains("账号登录态表"),
                    "实际: " + failure.getMessage());
            assertTrue(failure.getMessage().contains("account_login_state 回填校验失败"), "实际: " + failure.getMessage());
            try (Connection c = pool.getConnection()) {
                assertVersion(c, 2);
                SchemaSnapshot afterFailure = SchemaInspector.capture(c, dialect);
                assertTrue(afterFailure.columnsByTable().get("skin").contains("properties"), "v4 未执行，列保持原样");
                try (PreparedStatement ps = c.prepareStatement("SELECT properties FROM skin WHERE id = 1");
                     ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertNull(rs.getString(1), "失败时 v4 不得回填 skin.properties");
                }
                assertEquals(profile.total() - 1, queryInt(c, "SELECT COUNT(*) FROM account_login_state"),
                        "SQLite 事务回滚：失败批次补插的缺失行不得残留");
                try (PreparedStatement ps = c.prepareStatement("SELECT last_login_ip FROM account_login_state WHERE account = ?")) {
                    ps.setString(1, LegacyFixtures.accountName(0));
                    try (ResultSet rs = ps.executeQuery()) {
                        assertTrue(rs.next());
                        assertEquals("198.51.100.250", rs.getString(1), "冲突值不得被覆盖");
                    }
                }
            }
            // 独立直连修复冲突行；池内仍是同一连接，再次 bootstrap 必须可用
            try (Connection direct = db.openConnection()) {
                assertEquals(1, executeUpdate(direct, "UPDATE account_login_state SET last_login_ip = ? WHERE account = ?",
                        LegacyFixtures.normalizedLastLoginIp(0), LegacyFixtures.accountName(0)));
            }
            long retryStarted = System.currentTimeMillis();
            manager.bootstrap(pool);
            long retryFinished = System.currentTimeMillis();
            try (Connection c = pool.getConnection()) {
                assertVersion(c, 6);
                assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM data_version"));
                assertLatestStructure(SchemaInspector.capture(c, dialect));
                verifySkinBackfilled(c, profile);
                verifyAccountsOriginalColumns(c, profile);
                assertEquals(profile.total(), queryInt(c, "SELECT COUNT(*) FROM account_login_state"));
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT account, last_login_ip, last_login_time, updated_at FROM account_login_state ORDER BY account");
                     ResultSet rs = ps.executeQuery()) {
                    int count = 0;
                    while (rs.next()) {
                        int i = parseAccountIndex(rs.getString(1));
                        assertEquals(LegacyFixtures.normalizedLastLoginIp(i), rs.getString(2));
                        long lastLoginTime = rs.getLong(3);
                        assertTrue(rs.wasNull(), "补插行 last_login_time 应为 NULL");
                        long updatedAt = rs.getLong(4);
                        assertFalse(rs.wasNull());
                        if (i == 1) {
                            assertTrue(updatedAt >= retryStarted && updatedAt <= retryFinished,
                                    "被删的 1 行应在重试时补插（updated_at=" + updatedAt + "）");
                        } else {
                            assertTrue(updatedAt >= firstStarted && updatedAt <= firstFinished,
                                    "已有登录态行不得在重试时被重写（updated_at=" + updatedAt + "）");
                        }
                        count++;
                    }
                    assertEquals(profile.total(), count);
                }
            }
        }
    }

    // ------------------------------------------------------------------ v5：TOTP 双因素认证表

    /**
     * v5 新表语义：二进制密文（含 0x00/0xFF 与 256 字节上限）原样往返；last_used_step 可空且可存超过 32 位的 BIGINT；
     * key_version 必须为正数（CHECK）；主键拒绝重复账号；外键拒绝无主账号并 ON UPDATE/DELETE CASCADE。
     */
    @Test
    void twoFactorTablesRoundTripBinaryAndEnforceConstraints() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        new DatabaseSchemaManager(dialect.key()).bootstrap(db.dataSource());
        try (Connection c = db.openConnection()) {
            if (dialect == DatabaseDialect.SQLITE) {
                DialectSql.execute(c, "PRAGMA foreign_keys = ON");
                assertEquals(1, queryInt(c, "PRAGMA foreign_keys"), "本用例需要开启 SQLite 外键约束以验证级联/拒绝");
            }
            insertMinimalAccount(c, 9101L, "twofa001", "00000000-0000-3000-8000-000000009101");
            insertMinimalAccount(c, 9102L, "twofa002", "00000000-0000-3000-8000-000000009102");

            byte[] ciphertext = new byte[256];
            for (int i = 0; i < ciphertext.length; i++) ciphertext[i] = (byte) (i * 7 + 3);
            String credentialId = "aaaaaaaa-bbbb-3ccc-8ddd-eeeeeeeeeeee";
            long createdAt = 1_765_000_000_111L;
            long updatedAt = 1_765_000_000_222L;
            assertEquals(1, insertAccountTwoFactor(c, "twofa001", credentialId, ciphertext, 1, null, createdAt, updatedAt),
                    "应写入合法的 account_two_factor 行");
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT credential_id, secret_ciphertext, key_version, last_used_step, created_at, updated_at FROM account_two_factor WHERE account = ?")) {
                ps.setString(1, "twofa001");
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(credentialId, rs.getString(1));
                    assertArrayEquals(ciphertext, rs.getBytes(2), "256 字节 secret_ciphertext 必须原样往返（setBytes/getBytes）");
                    assertEquals(1, rs.getInt(3));
                    rs.getLong(4);
                    assertTrue(rs.wasNull(), "last_used_step 写入 NULL 后应保持 NULL");
                    assertEquals(createdAt, rs.getLong(5));
                    assertEquals(updatedAt, rs.getLong(6));
                    assertFalse(rs.next());
                }
            }
            long lastUsedStep = 3_000_000_001L;
            assertEquals(1, executeUpdate(c, "UPDATE account_two_factor SET last_used_step = ?, updated_at = ? WHERE account = ?",
                    lastUsedStep, updatedAt + 1, "twofa001"));
            assertEquals(lastUsedStep, queryLong(c, "SELECT last_used_step FROM account_two_factor WHERE account = ?", "twofa001"),
                    "last_used_step 必须能保存超过 32 位的 TOTP 时间步");

            byte[] enrollmentCiphertext = {0x00, 0x01, 0x7f, (byte) 0x80, (byte) 0xff, 0x5a};
            String enrollmentCredentialId = "bbbbbbbb-cccc-4ddd-8eee-ffffffffffff";
            long expiresAt = 4_000_000_000_123L;
            long enrollmentCreatedAt = 4_000_000_000_000L;
            assertEquals(1, insertTwoFactorEnrollment(c, "twofa001", enrollmentCredentialId, enrollmentCiphertext, 2,
                    expiresAt, enrollmentCreatedAt), "应写入合法的 two_factor_enrollment 行");
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT credential_id, secret_ciphertext, key_version, expires_at, created_at FROM two_factor_enrollment WHERE account = ?")) {
                ps.setString(1, "twofa001");
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(enrollmentCredentialId, rs.getString(1));
                    assertArrayEquals(enrollmentCiphertext, rs.getBytes(2), "含 0x00/0xFF 的 secret_ciphertext 必须原样往返");
                    assertEquals(2, rs.getInt(3));
                    assertEquals(expiresAt, rs.getLong(4), "expires_at 必须能保存超过 32 位的 epoch 毫秒");
                    assertEquals(enrollmentCreatedAt, rs.getLong(5));
                    assertFalse(rs.next());
                }
            }

            // key_version 必须为正数（MySQL 8.0.16+ / SQL Server / SQLite 均执行 CHECK）
            assertThrows(SQLException.class, () -> insertAccountTwoFactor(c, "twofa002", credentialId, ciphertext, 0, null,
                    createdAt, updatedAt), "account_two_factor.key_version=0 必须被拒绝");
            assertThrows(SQLException.class, () -> insertTwoFactorEnrollment(c, "twofa002", enrollmentCredentialId,
                    enrollmentCiphertext, -1, expiresAt, enrollmentCreatedAt), "two_factor_enrollment.key_version=-1 必须被拒绝");
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM account_two_factor"), "被拒绝的 key_version 不得留下行");
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM two_factor_enrollment"), "被拒绝的 key_version 不得留下行");

            // 主键：同一账号不能写第二行
            assertThrows(SQLException.class, () -> insertAccountTwoFactor(c, "twofa001", credentialId, ciphertext, 1, null,
                    createdAt, updatedAt), "account_two_factor 主键必须拒绝重复账号");
            assertThrows(SQLException.class, () -> insertTwoFactorEnrollment(c, "twofa001", enrollmentCredentialId,
                    enrollmentCiphertext, 2, expiresAt, enrollmentCreatedAt), "two_factor_enrollment 主键必须拒绝重复账号");

            // 外键：账号不存在时拒绝写入
            assertThrows(SQLException.class, () -> insertAccountTwoFactor(c, "ghost001", credentialId, ciphertext, 1, null,
                    createdAt, updatedAt), "account_two_factor 外键必须拒绝不存在的账号");
            assertThrows(SQLException.class, () -> insertTwoFactorEnrollment(c, "ghost001", enrollmentCredentialId,
                    enrollmentCiphertext, 2, expiresAt, enrollmentCreatedAt), "two_factor_enrollment 外键必须拒绝不存在的账号");
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM account_two_factor"));
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM two_factor_enrollment"));

            // ON UPDATE CASCADE / ON DELETE CASCADE
            assertEquals(1, executeUpdate(c, "UPDATE account SET account = ? WHERE account = ?", "twofa01x", "twofa001"));
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM account_two_factor WHERE account = ?", "twofa01x"),
                    "account(account) 更新应级联到 account_two_factor");
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM two_factor_enrollment WHERE account = ?", "twofa01x"),
                    "account(account) 更新应级联到 two_factor_enrollment");
            assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM account_two_factor WHERE account = ?", "twofa001"));
            assertEquals(1, executeUpdate(c, "DELETE FROM account WHERE account = ?", "twofa01x"));
            assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM account_two_factor"), "删除账号应级联删除 account_two_factor");
            assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM two_factor_enrollment"), "删除账号应级联删除 two_factor_enrollment");
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM account WHERE account = ?", "twofa002"), "未关联的其它账号不受级联影响");
        }
    }

    /**
     * v4 库（v2/v3 已建并回填、skin.properties 已加列并回填，版本号=4，尚无 v5 两表）自动升 v5：
     * 只建两张 v5 表，不改写 v4 已有回填数据；带数据的 v5 表在二次 bootstrap 时不得被重建/清空。
     */
    @Test
    void v5RecoversWhenBothTablesAlreadyExistWithDataAndVersionIsFour() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        try (Connection c = db.openConnection()) {
            createVersion4Database(c, dialect, profile);
            createLatestTable(c, dialect, "account_two_factor");
            createLatestTable(c, dialect, "two_factor_enrollment");
            insertTwoFactorMarkerRows(c, LegacyFixtures.accountName(0));
            assertEquals(4, currentVersion(c));
        }

        DatabaseSchemaManager manager = manager(db);
        manager.bootstrap(db.dataSource());
        SchemaSnapshot schemaBefore;
        Map<String, List<String>> rowsBefore;
        Map<String, List<String>> detailsBefore;
        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            SchemaSnapshot migrated = SchemaInspector.capture(c, dialect);
            assertLatestStructure(migrated);
            assertTwoFactorMarkerRows(c, LegacyFixtures.accountName(0));
            verifyAccountsOriginalColumns(c, profile);
            verifyManualLoginStatePreserved(c, profile);
            verifyManualSkinBackfillPreserved(c, profile);
            schemaBefore = migrated;
            rowsBefore = snapshotAllTables(c);
            detailsBefore = SchemaInspector.columnDetails(c, dialect);
        }

        Thread.sleep(15);
        manager.bootstrap(db.dataSource());
        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            assertEquals(rowsBefore, snapshotAllTables(c), "二次 bootstrap 不得改写任何数据（含 v5 标记行）");
            assertEquals(schemaBefore.normalized(dialect), SchemaInspector.capture(c, dialect).normalized(dialect),
                    "二次 bootstrap 不得重建或改动 v5 表结构");
            assertEquals(detailsBefore, SchemaInspector.columnDetails(c, dialect), "二次 bootstrap 不得改动列级元数据");
            assertTwoFactorMarkerRows(c, LegacyFixtures.accountName(0));
            verifyManualLoginStatePreserved(c, profile);
            verifyManualSkinBackfillPreserved(c, profile);
        }
    }

    /**
     * v4 库 + DDL 只应用了一半（仅 account_two_factor 已建并已有数据，two_factor_enrollment 缺失）：
     * bootstrap 必须补齐缺失表、保留已有表数据并升到 v5，不得重建/清空已存在的 v5 表。
     */
    @Test
    void v5RecoversWhenOnlyAccountTwoFactorExistsAndVersionIsFour() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        try (Connection c = db.openConnection()) {
            createVersion4Database(c, dialect, profile);
            createLatestTable(c, dialect, "account_two_factor");
            insertAccountTwoFactorMarkerRow(c, LegacyFixtures.accountName(0));
            assertFalse(SchemaInspector.capture(c, dialect).columnsByTable().containsKey("two_factor_enrollment"));
        }

        manager(db).bootstrap(db.dataSource());

        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            assertLatestStructure(SchemaInspector.capture(c, dialect));
            assertAccountTwoFactorMarkerRow(c, LegacyFixtures.accountName(0));
            assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM two_factor_enrollment"), "缺失的 two_factor_enrollment 应新建为空表");
            verifyAccountsOriginalColumns(c, profile);
            verifyManualLoginStatePreserved(c, profile);
            verifyManualSkinBackfillPreserved(c, profile);
        }
    }

    /**
     * v5 半应用且结构冲突：同名 account_two_factor 缺少 updated_at、two_factor_enrollment 已存在且版本号=4。
     * 必须拒绝并指明版本/步骤/表/缺列，版本保持 4、v4 与 v5 现有结构与数据都不动；DBA 删掉错误同名表后重启可完成迁移。
     */
    @Test
    void v5RejectsExistingAccountTwoFactorMissingColumnAndCanBeRepaired() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        SchemaInspector.NormalizedSchema schemaBefore;
        Map<String, List<String>> legacyBefore;
        List<String> twoFactorRowsBefore;
        try (Connection c = db.openConnection()) {
            createVersion4Database(c, dialect, profile);
            createLatestTable(c, dialect, "account_two_factor");
            createLatestTable(c, dialect, "two_factor_enrollment");
            insertAccountTwoFactorMarkerRow(c, LegacyFixtures.accountName(0));
            DialectSql.execute(c, "ALTER TABLE account_two_factor DROP COLUMN updated_at");
            SchemaSnapshot broken = SchemaInspector.capture(c, dialect);
            assertFalse(broken.columnsByTable().get("account_two_factor").contains("updated_at"));
            assertEquals(4, currentVersion(c));
            schemaBefore = broken.normalized(dialect);
            legacyBefore = snapshotBeforeV5Tables(c);
            twoFactorRowsBefore = snapshotQuery(c, "SELECT * FROM account_two_factor ORDER BY account");
        }

        DatabaseSchemaManager manager = manager(db);
        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> manager.bootstrap(db.dataSource()));
        String text = failure.getMessage();
        assertTrue(text.contains("数据库结构迁移失败 [版本 5 / 双因素认证表]"), "实际: " + text);
        assertTrue(text.contains("account_two_factor") && text.contains("缺少列") && text.contains("updated_at"), "实际: " + text);
        assertNotNull(failure.getCause(), "应保留底层原因");

        try (Connection c = db.openConnection()) {
            assertVersion(c, 4);
            SchemaSnapshot afterFailure = SchemaInspector.capture(c, dialect);
            assertEquals(schemaBefore, afterFailure.normalized(dialect), "校验失败不得补列/重建表或改动其它结构");
            assertEquals(twoFactorRowsBefore, snapshotQuery(c, "SELECT * FROM account_two_factor ORDER BY account"),
                    "冲突表里的已有行不得被改写或清理");
            assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM two_factor_enrollment"));
            assertEquals(legacyBefore, snapshotBeforeV5Tables(c), "v4 旧表/回填数据不得被改动");
            verifyAccountsOriginalColumns(c, profile);
            verifyManualLoginStatePreserved(c, profile);
            verifyManualSkinBackfillPreserved(c, profile);
            // 修复：DBA 删掉结构不正确的同名表，由下一次 bootstrap 按最新 DDL 重建
            DialectSql.execute(c, "DROP TABLE account_two_factor");
        }

        manager.bootstrap(db.dataSource());
        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            assertLatestStructure(SchemaInspector.capture(c, dialect));
            assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM account_two_factor"), "重建后的表应为空");
            verifyManualLoginStatePreserved(c, profile);
            verifyManualSkinBackfillPreserved(c, profile);
        }
    }

    /**
     * v5 半应用且结构冲突：同名 account_two_factor 列、主键、CHECK 都齐全但缺少指向 account 的外键，版本号=4。
     * 必须拒绝并指明版本/步骤/表/外键，版本保持 4、结构与行数据原样；修复缺外键的表后重启可完成迁移。
     */
    @Test
    void v5RejectsExistingAccountTwoFactorMissingForeignKeyAndCanBeRepaired() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        SchemaInspector.NormalizedSchema schemaBefore;
        Map<String, List<String>> legacyBefore;
        List<String> accountTwoFactorRowsBefore;
        try (Connection c = db.openConnection()) {
            createVersion4Database(c, dialect, profile);
            DialectSql.createAccountTwoFactorWithoutForeignKey(c, dialect);
            createLatestTable(c, dialect, "two_factor_enrollment");
            insertAccountTwoFactorMarkerRow(c, LegacyFixtures.accountName(0));
            assertEquals(4, currentVersion(c));
            schemaBefore = SchemaInspector.capture(c, dialect).normalized(dialect);
            legacyBefore = snapshotBeforeV5Tables(c);
            accountTwoFactorRowsBefore = snapshotQuery(c, "SELECT * FROM account_two_factor ORDER BY account");
        }

        DatabaseSchemaManager manager = manager(db);
        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> manager.bootstrap(db.dataSource()));
        String text = failure.getMessage();
        assertTrue(text.contains("数据库结构迁移失败 [版本 5 / 双因素认证表]"), "实际: " + text);
        assertTrue(text.contains("account_two_factor") && text.contains("外键"), "异常应指明缺少外键的表与原因，实际: " + text);

        try (Connection c = db.openConnection()) {
            assertVersion(c, 4);
            assertEquals(schemaBefore, SchemaInspector.capture(c, dialect).normalized(dialect),
                    "校验失败不得补建外键/重建表或改动其它结构");
            assertEquals(accountTwoFactorRowsBefore, snapshotQuery(c, "SELECT * FROM account_two_factor ORDER BY account"),
                    "冲突表里的已有行不得被改写或清理");
            assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM two_factor_enrollment"));
            assertEquals(legacyBefore, snapshotBeforeV5Tables(c), "v4 旧表/回填数据不得被改动");
            verifyAccountsOriginalColumns(c, profile);
            verifyManualLoginStatePreserved(c, profile);
            verifyManualSkinBackfillPreserved(c, profile);
            DialectSql.execute(c, "DROP TABLE account_two_factor");
        }

        manager.bootstrap(db.dataSource());
        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            assertLatestStructure(SchemaInspector.capture(c, dialect));
            assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM account_two_factor"), "重建后的表应为空");
            assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM two_factor_enrollment"));
            verifyManualLoginStatePreserved(c, profile);
            verifyManualSkinBackfillPreserved(c, profile);
        }
    }

    /**
     * v5 半应用且结构冲突：account_two_factor 已建且数据有效，two_factor_enrollment 列与外键正确但缺少主键，版本号=4。
     * 必须拒绝并指明版本/步骤/表/主键，版本保持 4、两张表现有结构与数据都不动；重建缺主键的表后重跑完成迁移且保留第一张表的数据。
     */
    @Test
    void v5RejectsExistingEnrollmentMissingPrimaryKeyAndKeepsFirstTableIntact() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        SchemaInspector.NormalizedSchema schemaBefore;
        Map<String, List<String>> legacyBefore;
        List<String> accountTwoFactorRowsBefore;
        List<String> enrollmentRowsBefore;
        try (Connection c = db.openConnection()) {
            createVersion4Database(c, dialect, profile);
            createLatestTable(c, dialect, "account_two_factor");
            insertAccountTwoFactorMarkerRow(c, LegacyFixtures.accountName(0));
            DialectSql.createTwoFactorEnrollmentWithoutPrimaryKey(c, dialect);
            insertTwoFactorEnrollmentMarkerRow(c, LegacyFixtures.accountName(0));
            assertEquals(4, currentVersion(c));
            schemaBefore = SchemaInspector.capture(c, dialect).normalized(dialect);
            legacyBefore = snapshotBeforeV5Tables(c);
            accountTwoFactorRowsBefore = snapshotQuery(c, "SELECT * FROM account_two_factor ORDER BY account");
            enrollmentRowsBefore = snapshotQuery(c, "SELECT * FROM two_factor_enrollment ORDER BY account");
        }

        DatabaseSchemaManager manager = manager(db);
        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> manager.bootstrap(db.dataSource()));
        String text = failure.getMessage();
        assertTrue(text.contains("数据库结构迁移失败 [版本 5 / 双因素认证表]"), "实际: " + text);
        assertTrue(text.contains("two_factor_enrollment") && text.contains("主键"), "异常应指明缺少主键的表与原因，实际: " + text);

        try (Connection c = db.openConnection()) {
            assertVersion(c, 4);
            assertEquals(schemaBefore, SchemaInspector.capture(c, dialect).normalized(dialect),
                    "校验失败不得补建主键/重建表或改动其它结构");
            assertEquals(accountTwoFactorRowsBefore, snapshotQuery(c, "SELECT * FROM account_two_factor ORDER BY account"),
                    "已存在且有效的 account_two_factor 不得被重建或清空");
            assertEquals(enrollmentRowsBefore, snapshotQuery(c, "SELECT * FROM two_factor_enrollment ORDER BY account"),
                    "冲突表里的已有行不得被改写或清理");
            assertEquals(legacyBefore, snapshotBeforeV5Tables(c), "v4 旧表/回填数据不得被改动");
            assertAccountTwoFactorMarkerRow(c, LegacyFixtures.accountName(0));
            assertTwoFactorEnrollmentMarkerRow(c, LegacyFixtures.accountName(0));
            DialectSql.execute(c, "DROP TABLE two_factor_enrollment");
        }

        manager.bootstrap(db.dataSource());
        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            assertLatestStructure(SchemaInspector.capture(c, dialect));
            assertAccountTwoFactorMarkerRow(c, LegacyFixtures.accountName(0));
            assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM two_factor_enrollment"), "重建后的待确认表应为空");
            verifyManualLoginStatePreserved(c, profile);
            verifyManualSkinBackfillPreserved(c, profile);
        }
    }

    /**
     * v5 半应用且结构冲突：two_factor_enrollment 多出一个最新结构没有的列（其余列/约束正确），版本号=4。
     * 必须按“列集合不一致”拒绝并指明多余列，版本保持 4、结构/行数据原样；删掉错误同名表后重跑完成迁移。
     */
    @Test
    void v5RejectsExistingEnrollmentWithUnexpectedColumnAndCanBeRepaired() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        SchemaInspector.NormalizedSchema schemaBefore;
        Map<String, List<String>> legacyBefore;
        List<String> accountTwoFactorRowsBefore;
        List<String> enrollmentRowsBefore;
        try (Connection c = db.openConnection()) {
            createVersion4Database(c, dialect, profile);
            createLatestTable(c, dialect, "account_two_factor");
            createLatestTable(c, dialect, "two_factor_enrollment");
            DialectSql.addUnexpectedColumnToEnrollment(c, dialect);
            insertTwoFactorMarkerRows(c, LegacyFixtures.accountName(0));
            assertEquals(4, currentVersion(c));
            schemaBefore = SchemaInspector.capture(c, dialect).normalized(dialect);
            legacyBefore = snapshotBeforeV5Tables(c);
            accountTwoFactorRowsBefore = snapshotQuery(c, "SELECT * FROM account_two_factor ORDER BY account");
            enrollmentRowsBefore = snapshotQuery(c, "SELECT * FROM two_factor_enrollment ORDER BY account");
        }

        DatabaseSchemaManager manager = manager(db);
        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> manager.bootstrap(db.dataSource()));
        String text = failure.getMessage();
        assertTrue(text.contains("数据库结构迁移失败 [版本 5 / 双因素认证表]"), "实际: " + text);
        assertTrue(text.contains("two_factor_enrollment") && text.contains("多余列") && text.contains("unexpected_note"),
                "异常应指明多余列的表与列名，实际: " + text);

        try (Connection c = db.openConnection()) {
            assertVersion(c, 4);
            assertEquals(schemaBefore, SchemaInspector.capture(c, dialect).normalized(dialect),
                    "校验失败不得删列/重建表或改动其它结构");
            assertEquals(accountTwoFactorRowsBefore, snapshotQuery(c, "SELECT * FROM account_two_factor ORDER BY account"),
                    "已存在且有效的 account_two_factor 不得被重建或清空");
            assertEquals(enrollmentRowsBefore, snapshotQuery(c, "SELECT * FROM two_factor_enrollment ORDER BY account"),
                    "冲突表里的已有行不得被改写或清理");
            assertEquals(legacyBefore, snapshotBeforeV5Tables(c), "v4 旧表/回填数据不得被改动");
            DialectSql.execute(c, "DROP TABLE two_factor_enrollment");
        }

        manager.bootstrap(db.dataSource());
        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            assertLatestStructure(SchemaInspector.capture(c, dialect));
            assertAccountTwoFactorMarkerRow(c, LegacyFixtures.accountName(0));
            assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM two_factor_enrollment"), "重建后的待确认表应为空");
            verifyManualLoginStatePreserved(c, profile);
            verifyManualSkinBackfillPreserved(c, profile);
        }
    }

    // ------------------------------------------------------------------ v6：account_two_factor.enabled 启停列

    /**
     * 真实 v5 老库（schema-v5 的 7 列 account_two_factor、无 enabled；版本号=5）自动升级到 v6：
     * 保留已有两行绑定的全部旧列（含 0x00/0xFF 的二进制密文、时间步、时间戳）与待确认行，仅追加 enabled 且既有行默认启用；
     * 迁移后的结构/列级元数据/CHECK 与最新 DDL 新建库完全一致；二次 bootstrap 幂等。
     */
    @Test
    void v6MigratesRealV5DatabasePreservingBoundRowsAndDefaultsEnabledTrue() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        Map<String, List<String>> legacyBefore;
        List<String> enrollmentBefore;
        List<String> twoFactorRowsBefore;
        try (Connection c = db.openConnection()) {
            createVersion5Database(c, dialect, profile);
            assertVersion(c, 5);
            SchemaSnapshot v5Schema = SchemaInspector.capture(c, dialect);
            assertFalse(v5Schema.columnsByTable().get("account_two_factor").contains("enabled"),
                    "夹具必须是真实 v5 结构：account_two_factor 不应含 enabled");
            assertFalse(v5Schema.columnsByTable().get("two_factor_enrollment").contains("enabled"),
                    "two_factor_enrollment 不应有 enabled");
            insertAccountTwoFactorMarkerRow(c, LegacyFixtures.accountName(0));
            byte[] secondCiphertext = {0x00, 0x01, 0x7f, (byte) 0x80, (byte) 0xff, 0x5a};
            assertEquals(1, insertAccountTwoFactor(c, LegacyFixtures.accountName(1), "bbbbbbbb-cccc-4ddd-8eee-ffffffffffff",
                    secondCiphertext, 3, null, 1_765_000_000_101L, 1_765_000_000_202L), "写入第二条 v5 绑定");
            insertTwoFactorEnrollmentMarkerRow(c, LegacyFixtures.accountName(0));
            assertEquals(2, queryInt(c, "SELECT COUNT(*) FROM account_two_factor"), "v5 夹具应有两条绑定");
            legacyBefore = snapshotLegacyUnchangedProjection(c);
            enrollmentBefore = snapshotQuery(c, "SELECT * FROM two_factor_enrollment ORDER BY account");
            twoFactorRowsBefore = snapshotQuery(c,
                    "SELECT account, credential_id, secret_ciphertext, key_version, last_used_step, created_at, updated_at FROM account_two_factor ORDER BY account");
        }

        DatabaseSchemaManager manager = manager(db);
        manager.bootstrap(db.dataSource());

        SchemaSnapshot migrated;
        Map<String, List<String>> snapshotAfter;
        Map<String, List<String>> detailsAfter;
        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            migrated = SchemaInspector.capture(c, dialect);
            assertLatestStructure(migrated);
            assertTrue(migrated.columnsByTable().get("account_two_factor").contains("enabled"));
            assertEquals(twoFactorRowsBefore, snapshotQuery(c,
                            "SELECT account, credential_id, secret_ciphertext, key_version, last_used_step, created_at, updated_at FROM account_two_factor ORDER BY account"),
                    "v6 不得改写既有绑定的任何旧列（含密文/时间步/时间戳）");
            assertEquals(2, queryInt(c, "SELECT COUNT(*) FROM account_two_factor WHERE enabled = 1"),
                    "既有 v5 绑定行迁移后必须全部 enabled=true/1");
            assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM account_two_factor WHERE enabled IS NULL OR enabled NOT IN (0, 1)"));
            assertAccountTwoFactorMarkerRow(c, LegacyFixtures.accountName(0));
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT credential_id, secret_ciphertext, key_version, last_used_step, created_at, updated_at, enabled FROM account_two_factor WHERE account = ?")) {
                ps.setString(1, LegacyFixtures.accountName(1));
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals("bbbbbbbb-cccc-4ddd-8eee-ffffffffffff", rs.getString(1));
                    assertArrayEquals(new byte[]{0x00, 0x01, 0x7f, (byte) 0x80, (byte) 0xff, 0x5a}, rs.getBytes(2),
                            "含 0x00/0xFF 的既有密文必须逐字节保留");
                    assertEquals(3, rs.getInt(3));
                    rs.getLong(4);
                    assertTrue(rs.wasNull(), "last_used_step 为 NULL 的既有行迁移后仍为 NULL");
                    assertEquals(1_765_000_000_101L, rs.getLong(5));
                    assertEquals(1_765_000_000_202L, rs.getLong(6));
                    assertTrue(rs.getBoolean(7));
                    assertFalse(rs.wasNull());
                    assertFalse(rs.next());
                }
            }
            assertTwoFactorEnrollmentMarkerRow(c, LegacyFixtures.accountName(0));
            assertEquals(enrollmentBefore, snapshotQuery(c, "SELECT * FROM two_factor_enrollment ORDER BY account"),
                    "two_factor_enrollment 结构与数据不得被 v6 改动");
            assertEquals(legacyBefore, snapshotLegacyUnchangedProjection(c), "旧表/旧列数据不得改动");
            verifyManualLoginStatePreserved(c, profile);
            verifyManualSkinBackfillPreserved(c, profile);
            snapshotAfter = snapshotAllTables(c);
            detailsAfter = SchemaInspector.columnDetails(c, dialect);
        }

        // 与最新 DDL 新建库（含 ALTER 追加的列顺序/默认值/约束）完全一致
        DialectBackend freshDb = newDatabase();
        new DatabaseSchemaManager(dialect.key()).bootstrap(freshDb.dataSource());
        SchemaSnapshot fresh;
        try (Connection c = freshDb.openConnection()) {
            fresh = SchemaInspector.capture(c, dialect);
            assertVersion(c, 6);
        }
        assertEquals(fresh.normalized(dialect), migrated.normalized(dialect),
                "ALTER 追加 enabled 后的结构与最新 DDL 新库必须一致（列/索引/外键）");
        assertSameColumnMetadata(freshDb, db, dialect);

        Thread.sleep(15);
        manager.bootstrap(db.dataSource());
        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            assertEquals(snapshotAfter, snapshotAllTables(c), "二次 bootstrap 不得改写任何数据（含 enabled 值）");
            assertEquals(detailsAfter, SchemaInspector.columnDetails(c, dialect), "二次 bootstrap 不得改动列级元数据");
            assertEquals(migrated.normalized(dialect), SchemaInspector.capture(c, dialect).normalized(dialect));
        }
    }

    /**
     * v6 半完成/重放：v5 库上 enabled 列已存在（模拟上次 ALTER 成功但版本号未写成 6），且已有绑定为 enabled=false：
     * bootstrap 必须只做目录校验并补版本号到 6，不得再次 ALTER、不得把 false 改回 true（写守护触发器未被触发）；
     * 结构、列级元数据与全部业务行保持不变；再次 bootstrap 仍幂等。
     */
    @Test
    void v6HalfAppliedEnabledColumnAlreadyExistsKeepsPausedBindingWithoutRewritingRows() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        SchemaSnapshot schemaBefore;
        Map<String, List<String>> detailsBefore;
        Map<String, List<String>> rowsBefore;
        try (Connection c = db.openConnection()) {
            createVersion5Database(c, dialect, profile);
            insertAccountTwoFactorMarkerRow(c, LegacyFixtures.accountName(0));
            DialectSql.addEnabledColumnToAccountTwoFactor(c, dialect); // 半完成：列已加、版本仍是 5
            assertEquals(1, executeUpdate(c, "UPDATE account_two_factor SET enabled = ? WHERE account = ?",
                    Boolean.FALSE, LegacyFixtures.accountName(0)), "模拟已暂停的绑定（enabled=false）");
            assertVersion(c, 5);
            schemaBefore = SchemaInspector.capture(c, dialect);
            assertTrue(schemaBefore.columnsByTable().get("account_two_factor").contains("enabled"));
            detailsBefore = SchemaInspector.columnDetails(c, dialect);
            rowsBefore = snapshotAllTables(c);
            DialectSql.createAccountTwoFactorWriteGuard(c, dialect);
        }

        DatabaseSchemaManager manager = manager(db);
        manager.bootstrap(db.dataSource());

        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM account_two_factor WHERE account = ? AND enabled = 0",
                    LegacyFixtures.accountName(0)), "半完成重跑不得把已有 enabled=false 改回 true");
            Map<String, List<String>> rowsAfter = snapshotAllTables(c);
            for (String table : EXPECTED_TABLES) {
                if (table.equals("data_version")) continue;
                assertEquals(rowsBefore.get(table), rowsAfter.get(table), "半完成重跑不得改写任何业务数据: " + table);
            }
            assertEquals(schemaBefore.normalized(dialect), SchemaInspector.capture(c, dialect).normalized(dialect),
                    "半完成重跑不得再次 ALTER 或重建表");
            assertEquals(detailsBefore, SchemaInspector.columnDetails(c, dialect), "列级元数据不得变化");
        }

        manager.bootstrap(db.dataSource());
        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM account_two_factor WHERE account = ? AND enabled = 0",
                    LegacyFixtures.accountName(0)), "二次 bootstrap 仍不得改写 enabled=false");
        }
    }

    /**
     * v6 结构异常：v5 库的旧 account_two_factor 缺 updated_at（列集合既不是旧 7 列也不是最新 8 列）。
     * v6 必须在 ALTER 之前拒绝（版本保持 5、不会先补上 enabled、结构与全部行不变），错误指明版本/步骤/表/缺列；
     * DBA 修复 updated_at 后重跑可完成 v6，原绑定行保留且 enabled=true。
     */
    @Test
    void v6RejectsBrokenAccountTwoFactorBeforeAlteringAndCanBeRepaired() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        SchemaInspector.NormalizedSchema schemaBefore;
        Map<String, List<String>> legacyBefore;
        List<String> rowsBefore;
        try (Connection c = db.openConnection()) {
            createVersion5Database(c, dialect, profile);
            insertAccountTwoFactorMarkerRow(c, LegacyFixtures.accountName(0));
            DialectSql.execute(c, "ALTER TABLE account_two_factor DROP COLUMN updated_at");
            SchemaSnapshot broken = SchemaInspector.capture(c, dialect);
            assertFalse(broken.columnsByTable().get("account_two_factor").contains("updated_at"));
            assertFalse(broken.columnsByTable().get("account_two_factor").contains("enabled"));
            assertVersion(c, 5);
            schemaBefore = broken.normalized(dialect);
            legacyBefore = snapshotBeforeV5Tables(c);
            rowsBefore = snapshotQuery(c, "SELECT * FROM account_two_factor ORDER BY account");
        }

        DatabaseSchemaManager manager = manager(db);
        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> manager.bootstrap(db.dataSource()));
        String text = failure.getMessage();
        assertTrue(text.contains("数据库结构迁移失败 [版本 6 / 双因素启停列]"), "实际: " + text);
        assertTrue(text.contains("account_two_factor") && text.contains("缺少列") && text.contains("updated_at"), "实际: " + text);
        assertNotNull(failure.getCause(), "应保留底层原因");

        try (Connection c = db.openConnection()) {
            assertVersion(c, 5);
            SchemaSnapshot afterFailure = SchemaInspector.capture(c, dialect);
            assertEquals(schemaBefore, afterFailure.normalized(dialect), "校验失败不得先补 enabled 列或改动任何结构");
            assertFalse(afterFailure.columnsByTable().get("account_two_factor").contains("enabled"),
                    "缺失其它列时不得单独追加 enabled");
            assertEquals(rowsBefore, snapshotQuery(c, "SELECT * FROM account_two_factor ORDER BY account"),
                    "冲突表的已有行不得被改写或清理");
            assertEquals(legacyBefore, snapshotBeforeV5Tables(c), "v4 旧表/回填数据不得被改动");
            // 修复：DBA 补回 updated_at（带默认值以落到已有行），随后 bootstrap 继续 v6
            DialectSql.addUpdatedAtToAccountTwoFactor(c, dialect);
        }

        manager.bootstrap(db.dataSource());
        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            assertLatestStructure(SchemaInspector.capture(c, dialect));
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM account_two_factor WHERE account = ? AND enabled = 1",
                    LegacyFixtures.accountName(0)), "修复后 v6 应补 enabled 并把既有行置为启用");
            try (PreparedStatement ps = c.prepareStatement("SELECT credential_id, secret_ciphertext, enabled FROM account_two_factor WHERE account = ?")) {
                ps.setString(1, LegacyFixtures.accountName(0));
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(TWO_FACTOR_MARKER_CREDENTIAL, rs.getString(1));
                    assertArrayEquals(twoFactorMarkerCiphertext(), rs.getBytes(2), "修复后原密文必须保留");
                    assertTrue(rs.getBoolean(3));
                    assertFalse(rs.wasNull());
                    assertFalse(rs.next());
                }
            }
            verifyManualLoginStatePreserved(c, profile);
            verifyManualSkinBackfillPreserved(c, profile);
        }
    }

    /**
     * v6 约束异常：v5 库的旧 7 列 account_two_factor 缺少指向 account 的外键。
     * v6 先校验主键/外键再 ALTER：必须报版本 6 / 双因素启停列 / 外键，版本保持 5，不得先补 enabled 列，行数据原样；
     * DBA 重建正确同名表后重跑可升到 6。
     */
    @Test
    void v6RejectsLegacyAccountTwoFactorMissingForeignKeyBeforeAlteringAndCanBeRepaired() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        SchemaInspector.NormalizedSchema schemaBefore;
        List<String> rowsBefore;
        try (Connection c = db.openConnection()) {
            createVersion4Database(c, dialect, profile);
            assertEquals(1, executeUpdate(c, "UPDATE data_version SET version = 5 WHERE id = 1"));
            DialectSql.createAccountTwoFactorWithoutForeignKey(c, dialect);
            createLatestTable(c, dialect, "two_factor_enrollment");
            insertAccountTwoFactorMarkerRow(c, LegacyFixtures.accountName(0));
            assertVersion(c, 5);
            schemaBefore = SchemaInspector.capture(c, dialect).normalized(dialect);
            rowsBefore = snapshotQuery(c, "SELECT * FROM account_two_factor ORDER BY account");
        }

        DatabaseSchemaManager manager = manager(db);
        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> manager.bootstrap(db.dataSource()));
        String text = failure.getMessage();
        assertTrue(text.contains("数据库结构迁移失败 [版本 6 / 双因素启停列]"), "实际: " + text);
        assertTrue(text.contains("account_two_factor") && text.contains("外键"), "实际: " + text);

        try (Connection c = db.openConnection()) {
            assertVersion(c, 5);
            SchemaInspector.SchemaSnapshot afterFailure = SchemaInspector.capture(c, dialect);
            assertEquals(schemaBefore, afterFailure.normalized(dialect),
                    "校验失败不得先补 enabled 列或补建外键");
            assertFalse(afterFailure.columnsByTable().get("account_two_factor").contains("enabled"),
                    "外键校验失败时不得追加 enabled 列");
            assertEquals(rowsBefore, snapshotQuery(c, "SELECT * FROM account_two_factor ORDER BY account"),
                    "冲突表的已有行不得被改写或清理");
            DialectSql.execute(c, "DROP TABLE account_two_factor");
        }

        manager.bootstrap(db.dataSource());
        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            assertLatestStructure(SchemaInspector.capture(c, dialect));
            assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM account_two_factor"), "重建后的表应为空");
            verifyManualLoginStatePreserved(c, profile);
            verifyManualSkinBackfillPreserved(c, profile);
        }
    }

    /**
     * 版本=5 但 account_two_factor 缺失：直接 migrate(connection,false) 必须明确失败（不静默跳过、不自动建空表），
     * 版本保持 5、仍无 account_two_factor 表、two_factor_enrollment 数据不变。
     * 经 bootstrap 时沿用既有 initializeTables 语义先按最新 DDL 补建缺失表，随后 v6 校验通过到版本 6。
     */
    @Test
    void v6DirectMigrateRejectsMissingAccountTwoFactorWithoutSilentlySkipping() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        LegacyFixtures.Profile profile = LegacyFixtures.Profile.compact();
        List<String> enrollmentBefore;
        try (Connection c = db.openConnection()) {
            createVersion5Database(c, dialect, profile);
            insertTwoFactorEnrollmentMarkerRow(c, LegacyFixtures.accountName(0));
            DialectSql.execute(c, "DROP TABLE account_two_factor");
            assertVersion(c, 5);
            enrollmentBefore = snapshotQuery(c, "SELECT * FROM two_factor_enrollment ORDER BY account");
            DatabaseSchemaManager direct = manager(db);
            IllegalStateException failure = assertThrows(IllegalStateException.class, () -> direct.migrate(c, false));
            assertTrue(failure.getMessage().contains("数据库结构迁移失败 [版本 6 / 双因素启停列]"), "实际: " + failure.getMessage());
            assertTrue(failure.getMessage().contains("缺少 account_two_factor 表，无法升级到 v6"), "实际: " + failure.getMessage());
            assertVersion(c, 5);
            assertFalse(SchemaInspector.capture(c, dialect).columnsByTable().containsKey("account_two_factor"),
                    "直接 migrate 不得静默补建 account_two_factor");
            assertEquals(enrollmentBefore, snapshotQuery(c, "SELECT * FROM two_factor_enrollment ORDER BY account"));
        }

        manager(db).bootstrap(db.dataSource());
        try (Connection c = db.openConnection()) {
            assertVersion(c, 6);
            assertLatestStructure(SchemaInspector.capture(c, dialect));
            assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM account_two_factor"), "bootstrap 补建的缺失表应为空最新结构");
            assertTwoFactorEnrollmentMarkerRow(c, LegacyFixtures.accountName(0));
        }
    }

    /**
     * v6 列语义（三方言）：enabled NOT NULL DEFAULT 1/TRUE —— 插入不写 enabled 时为 true/1；
     * 显式 false 可原样写入并读回；UPDATE 在 false/true 间切换后落库为 0/1；写 NULL 被 NOT NULL 拒绝；
     * MySQL/SQLite 的 CHECK 拒绝 0/1 以外的值（SQL Server BIT 类型本身只存 0/1，不做参数化越界断言）。
     */
    @Test
    void accountTwoFactorEnabledDefaultsTruePersistsFalseAndRejectsNull() throws Exception {
        DialectBackend db = newDatabase();
        DatabaseDialect dialect = db.dialect();
        new DatabaseSchemaManager(dialect.key()).bootstrap(db.dataSource());
        try (Connection c = db.openConnection()) {
            insertMinimalAccount(c, 9301L, "enfa0001", "00000000-0000-3000-8000-000000009301");
            insertMinimalAccount(c, 9302L, "enfa0002", "00000000-0000-3000-8000-000000009302");
            byte[] ciphertext = {0x00, 0x01, 0x7f, (byte) 0x80, (byte) 0xff, 0x5a};
            assertEquals(1, insertAccountTwoFactor(c, "enfa0001", "cred-en-1", ciphertext, 1, null, 100L, 200L),
                    "不写 enabled 的插入应成功并按默认值启用");
            try (PreparedStatement ps = c.prepareStatement("SELECT enabled FROM account_two_factor WHERE account = ?")) {
                ps.setString(1, "enfa0001");
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertTrue(rs.getBoolean(1), "缺省 enabled 应为 true/1");
                    assertFalse(rs.wasNull(), "enabled 缺省不得为 NULL");
                }
            }
            assertEquals(1, insertAccountTwoFactor(c, "enfa0002", "cred-en-2", ciphertext, 1, null, 100L, 200L, Boolean.FALSE),
                    "显式 enabled=false 应可写入（暂停但保留凭据）");
            assertEquals(0, queryInt(c, "SELECT enabled FROM account_two_factor WHERE account = ?", "enfa0002"),
                    "enabled=false 落库为 0");
            try (PreparedStatement ps = c.prepareStatement("SELECT enabled FROM account_two_factor WHERE account = ?")) {
                ps.setString(1, "enfa0002");
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertFalse(rs.getBoolean(1), "enabled=false 必须原样读回 false");
                    assertFalse(rs.wasNull(), "enabled=false 不是 NULL");
                }
            }
            assertEquals(1, executeUpdate(c, "UPDATE account_two_factor SET enabled = ? WHERE account = ?", Boolean.TRUE, "enfa0002"));
            assertEquals(1, queryInt(c, "SELECT enabled FROM account_two_factor WHERE account = ?", "enfa0002"), "false -> true 落库为 1");
            assertEquals(1, executeUpdate(c, "UPDATE account_two_factor SET enabled = ? WHERE account = ?", Boolean.FALSE, "enfa0002"));
            assertEquals(0, queryInt(c, "SELECT enabled FROM account_two_factor WHERE account = ?", "enfa0002"), "true -> false 落库为 0");
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM account_two_factor WHERE enabled = 1 AND account = ?", "enfa0001"));
            assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM account_two_factor WHERE enabled = 0 AND account = ?", "enfa0002"));

            assertThrows(SQLException.class,
                    () -> executeUpdate(c, "UPDATE account_two_factor SET enabled = NULL WHERE account = ?", "enfa0002"),
                    "enabled NOT NULL 必须拒绝 NULL");
            assertEquals(0, queryInt(c, "SELECT enabled FROM account_two_factor WHERE account = ?", "enfa0002"),
                    "被拒绝的 NULL 更新不得改动原值");
            if (dialect != DatabaseDialect.SQLSERVER) {
                assertThrows(SQLException.class,
                        () -> executeUpdate(c, "UPDATE account_two_factor SET enabled = ? WHERE account = ?", 2, "enfa0002"),
                        "CHECK (enabled IN (0,1)) 必须拒绝 0/1 以外的值");
                assertEquals(0, queryInt(c, "SELECT enabled FROM account_two_factor WHERE account = ?", "enfa0002"),
                        "被拒绝的越界值不得改动原值");
            }
            assertEquals(2, queryInt(c, "SELECT COUNT(*) FROM account_two_factor WHERE credential_id IN (?, ?) AND secret_ciphertext IS NOT NULL",
                    "cred-en-1", "cred-en-2"), "启停只改 enabled，不删除绑定凭据");
        }
    }

    // ------------------------------------------------------------------ 结构断言工具

    /**
     * 列级元数据（顺序/类型长度/可空/默认值/字符集/默认约束名）与 CHECK 约束也必须一致，
     * 防止“只比名称集合”漏掉 DDL 与迁移内置 SQL 的类型/默认值漂移。
     */
    private static void assertSameColumnMetadata(DialectBackend first, DialectBackend second, DatabaseDialect dialect)
            throws SQLException {
        Map<String, List<String>> firstDetails;
        Map<String, List<String>> secondDetails;
        List<String> firstChecks;
        List<String> secondChecks;
        try (Connection c = first.openConnection()) {
            firstDetails = SchemaInspector.columnDetails(c, dialect);
            firstChecks = SchemaInspector.checkConstraints(c, dialect);
        }
        try (Connection c = second.openConnection()) {
            secondDetails = SchemaInspector.columnDetails(c, dialect);
            secondChecks = SchemaInspector.checkConstraints(c, dialect);
        }
        assertEquals(firstDetails, secondDetails, "列级元数据(顺序/类型/可空/默认值/字符集)必须一致");
        assertEquals(firstChecks, secondChecks, "CHECK 约束定义必须一致");
    }

    private static Map<String, List<String>> expectedColumns() {
        Map<String, List<String>> columns = new LinkedHashMap<>();
        columns.put("account", List.of("id", "account", "email", "nick_name", "password", "salt", "algorithm",
                "pepper_version", "avatar", "mc_uuid", "premium_uuid", "premium_name", "bedrock_xuid", "bedrock_name",
                "properties", "qq_account", "registration_time", "bind_qq_account_time", "last_login_ip",
                "last_change_nick_name_time", "previous_name"));
        columns.put("account_login_state", List.of("account", "last_login_ip", "last_login_time", "updated_at"));
        columns.put("account_two_factor", List.of("account", "credential_id", "secret_ciphertext", "key_version",
                "last_used_step", "created_at", "updated_at", "enabled"));
        columns.put("data_version", List.of("id", "version"));
        columns.put("login_throttle", List.of("account", "window_start", "fail_count", "challenge_required",
                "challenge_sent_at", "send_count", "send_window_start", "verified_until", "with_code_fail_count",
                "locked_until", "last_fail_ip", "updated_at"));
        columns.put("player_playtime", List.of("account", "mc_uuid", "playtime_ms", "updated_at"));
        columns.put("playtime_session", List.of("session_id", "account", "mc_uuid", "server_id", "started_at",
                "last_heartbeat_at", "ended_at", "counted_ms", "created_at"));
        columns.put("skin", List.of("id", "mc_uuid", "skin_uuid", "skin_img", "avatar", "properties"));
        columns.put("skin_library", List.of("id", "account", "skin_uuid", "file_hash", "variant", "skin_img",
                "avatar", "properties", "created_at"));
        columns.put("two_factor_enrollment", List.of("account", "credential_id", "secret_ciphertext", "key_version",
                "expires_at", "created_at"));
        columns.put("user_config", List.of("id", "account", "auto_login_java", "auto_login_bedrock", "update_time"));
        return Collections.unmodifiableMap(columns);
    }

    private static Map<String, String> primaryKeyColumns() {
        Map<String, String> keys = new LinkedHashMap<>();
        keys.put("account", "id");
        keys.put("account_login_state", "account");
        keys.put("account_two_factor", "account");
        keys.put("data_version", "id");
        keys.put("login_throttle", "account");
        keys.put("player_playtime", "account");
        keys.put("playtime_session", "session_id");
        keys.put("skin", "id");
        keys.put("skin_library", "id");
        keys.put("two_factor_enrollment", "account");
        keys.put("user_config", "id");
        return Collections.unmodifiableMap(keys);
    }

    private static void assertLatestStructure(SchemaInspector.SchemaSnapshot snapshot) {
        assertEquals(new TreeSet<>(EXPECTED_TABLES), new TreeSet<>(snapshot.columnsByTable().keySet()), "表集合");
        for (Map.Entry<String, List<String>> entry : EXPECTED_COLUMNS.entrySet()) {
            String table = entry.getKey();
            assertTrue(snapshot.columnsByTable().containsKey(table), "缺少表 " + table);
            assertEquals(new TreeSet<>(entry.getValue()), new TreeSet<>(snapshot.columnsByTable().get(table)),
                    "表 " + table + " 的列集合不一致，实际: " + snapshot.columnsByTable().get(table));
        }
        assertKeyConstraints(snapshot);
    }

    private static void assertKeyConstraints(SchemaInspector.SchemaSnapshot snapshot) {
        assertHasPrimaryKey(snapshot, "account", List.of("id"), "结构");
        assertHasPrimaryKey(snapshot, "account_login_state", List.of("account"), "结构");
        assertHasPrimaryKey(snapshot, "account_two_factor", List.of("account"), "结构");
        assertHasPrimaryKey(snapshot, "data_version", List.of("id"), "结构");
        assertHasPrimaryKey(snapshot, "login_throttle", List.of("account"), "结构");
        assertHasPrimaryKey(snapshot, "player_playtime", List.of("account"), "结构");
        assertHasPrimaryKey(snapshot, "playtime_session", List.of("session_id"), "结构");
        assertHasPrimaryKey(snapshot, "skin", List.of("id"), "结构");
        assertHasPrimaryKey(snapshot, "skin_library", List.of("id"), "结构");
        assertHasPrimaryKey(snapshot, "two_factor_enrollment", List.of("account"), "结构");
        assertHasPrimaryKey(snapshot, "user_config", List.of("id"), "结构");

        assertHasUniqueIndex(snapshot, "player_playtime", List.of("mc_uuid"), "结构");
        assertHasUniqueIndex(snapshot, "skin", List.of("mc_uuid"), "结构");
        assertHasUniqueIndex(snapshot, "user_config", List.of("account"), "结构");
        assertHasUniqueIndex(snapshot, "skin_library", List.of("account", "file_hash"), "结构");
        assertHasUniqueIndex(snapshot, "skin_library", List.of("account", "skin_uuid"), "结构");

        assertHasIndex(snapshot, "playtime_session", List.of("account", "started_at"), false, "结构");
        assertHasIndex(snapshot, "playtime_session", List.of("mc_uuid", "started_at"), false, "结构");
        assertHasIndex(snapshot, "login_throttle", List.of("locked_until"), false, "结构");
        assertHasIndex(snapshot, "skin", List.of("skin_uuid"), false, "结构");

        assertHasForeignKey(snapshot, "player_playtime", List.of("account"), "account", List.of("account"), "结构");
        assertHasForeignKey(snapshot, "playtime_session", List.of("account"), "account", List.of("account"), "结构");
        assertHasForeignKey(snapshot, "account_login_state", List.of("account"), "account", List.of("account"), "结构");
        assertHasForeignKey(snapshot, "account_two_factor", List.of("account"), "account", List.of("account"), "结构");
        assertHasForeignKey(snapshot, "two_factor_enrollment", List.of("account"), "account", List.of("account"), "结构");
        assertHasForeignKey(snapshot, "skin", List.of("mc_uuid"), "account", List.of("mc_uuid"), "结构");
        assertHasForeignKey(snapshot, "skin_library", List.of("account"), "account", List.of("account"), "结构");
        assertHasForeignKey(snapshot, "user_config", List.of("account"), "account", List.of("account"), "结构");
    }

    private static void assertHasPrimaryKey(SchemaInspector.SchemaSnapshot snapshot, String table, List<String> columns, String label) {
        boolean found = snapshot.indexes().stream().anyMatch(index -> index.table().equals(table) && index.primary()
                && index.unique() && index.columns().equals(columns));
        assertTrue(found, () -> label + " 缺少主键 " + table + columns + "；实际索引: " + describeIndexes(snapshot, table));
    }

    private static void assertHasUniqueIndex(SchemaInspector.SchemaSnapshot snapshot, String table, List<String> columns, String label) {
        boolean found = snapshot.indexes().stream().anyMatch(index -> index.table().equals(table) && !index.primary()
                && index.unique() && index.columns().equals(columns));
        assertTrue(found, () -> label + " 缺少唯一键 " + table + columns + "；实际索引: " + describeIndexes(snapshot, table));
    }

    private static void assertHasIndex(SchemaInspector.SchemaSnapshot snapshot, String table, List<String> columns,
                                       boolean unique, String label) {
        boolean found = snapshot.indexes().stream().anyMatch(index -> index.table().equals(table) && !index.primary()
                && index.unique() == unique && index.columns().equals(columns));
        assertTrue(found, () -> label + " 缺少索引 " + table + columns + " (unique=" + unique + ")；实际索引: " + describeIndexes(snapshot, table));
    }

    private static void assertHasForeignKey(SchemaInspector.SchemaSnapshot snapshot, String table, List<String> columns,
                                            String refTable, List<String> refColumns, String label) {
        boolean found = snapshot.foreignKeys().stream().anyMatch(fk -> fk.table().equals(table) && fk.columns().equals(columns)
                && fk.refTable().equals(refTable) && fk.refColumns().equals(refColumns)
                && "CASCADE".equalsIgnoreCase(fk.onDelete()) && "CASCADE".equalsIgnoreCase(fk.onUpdate()));
        assertTrue(found, () -> label + " 缺少外键 " + table + columns + " -> " + refTable + refColumns
                + " (ON DELETE/UPDATE CASCADE)；实际外键: " + snapshot.foreignKeys());
    }

    private static List<String> describeIndexes(SchemaInspector.SchemaSnapshot snapshot, String table) {
        return snapshot.indexes().stream().filter(index -> index.table().equals(table)).map(index ->
                index.name() + "(primary=" + index.primary() + ",unique=" + index.unique() + ",cols=" + index.columns() + ")").toList();
    }

    // ------------------------------------------------------------------ 数据校验工具

    private static void verifyAccountsOriginalColumns(Connection c, LegacyFixtures.Profile profile) throws SQLException {
        int count = 0;
        String sql = "SELECT id, account, mc_uuid, last_login_ip, properties FROM account ORDER BY id";
        try (PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                long id = rs.getLong(1);
                int i = (int) id - 1;
                assertEquals(i + 1L, id);
                assertEquals(LegacyFixtures.accountName(i), rs.getString(2), "account 行序/账号名");
                assertEquals(LegacyFixtures.mcUuid(i), rs.getString(3), "account.mc_uuid 不得改变");
                String rawIp = LegacyFixtures.rawLastLoginIp(i);
                String actualIp = rs.getString(4);
                if (rawIp == null) {
                    assertNull(actualIp, "account.last_login_ip 原值为 NULL 时必须保持 NULL, index=" + i);
                } else {
                    assertEquals(rawIp, actualIp, "account.last_login_ip 旧列必须保留原值（含空串 IP）, index=" + i);
                }
                String expectedProperties = profile.hasAccountProperties(i) ? LegacyFixtures.accountProperties(i) : null;
                assertEquals(expectedProperties, rs.getString(5), "account.properties 旧列必须保留原值, index=" + i);
                count++;
            }
        }
        assertEquals(profile.total(), count, "account 行数");
    }

    private static void verifyLoginStateBackfilled(Connection c, LegacyFixtures.Profile profile, long notBefore, long notAfter)
            throws SQLException {
        int count = 0;
        Long commonUpdatedAt = null;
        String sql = "SELECT account, last_login_ip, last_login_time, updated_at FROM account_login_state ORDER BY account";
        try (PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String account = rs.getString(1);
                int i = parseAccountIndex(account);
                assertTrue(i >= 0 && i < profile.total(), "出现夹具之外的账号: " + account);
                assertEquals(LegacyFixtures.normalizedLastLoginIp(i), rs.getString(2), "account_login_state.last_login_ip, account=" + account);
                long lastLoginTime = rs.getLong(3);
                assertTrue(rs.wasNull(), "last_login_time 迁移后必须为 NULL, account=" + account);
                long updatedAt = rs.getLong(4);
                assertFalse(rs.wasNull(), "updated_at 回填后不能为 NULL, account=" + account);
                assertTrue(updatedAt >= notBefore && updatedAt <= notAfter,
                        "updated_at 应为回填时刻(ms): " + updatedAt + " 不在 [" + notBefore + "," + notAfter + "], account=" + account);
                if (commonUpdatedAt == null) commonUpdatedAt = updatedAt;
                else assertEquals(commonUpdatedAt.longValue(), updatedAt, "同一批回填的 updated_at 应一致, account=" + account);
                count++;
            }
        }
        assertEquals(profile.total(), count, "account_login_state 应为每个账号恰好一行");
        assertNotNull(commonUpdatedAt);
    }

    private static void verifySkinBackfilled(Connection c, LegacyFixtures.Profile profile) throws SQLException {
        int count = 0;
        String sql = "SELECT s.id, s.mc_uuid, s.skin_uuid, s.properties, a.properties FROM skin s "
                + "LEFT JOIN account a ON a.mc_uuid = s.mc_uuid ORDER BY s.id";
        try (PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                long id = rs.getLong(1);
                int i = (int) id - 1;
                assertTrue(i >= 0 && i < profile.total() && profile.hasSkinRow(i), "出现夹具之外的 skin 行: id=" + id);
                assertEquals(LegacyFixtures.mcUuid(i), rs.getString(2), "skin.mc_uuid 不得改变");
                assertEquals(LegacyFixtures.skinUuid(i), rs.getString(3), "skin.skin_uuid 不得改变");
                String expected = profile.hasAccountProperties(i) ? LegacyFixtures.accountProperties(i) : null;
                assertEquals(expected, rs.getString(5), "account.properties fixture 自检, index=" + i);
                assertEquals(expected, rs.getString(4), "skin.properties 回填结果, account=" + LegacyFixtures.accountName(i));
                count++;
            }
        }
        assertEquals(profile.expectedSkinRows(), count, "skin 行数（不得新建、删除或重复）");
        assertEquals(profile.expectedSkinWithPropsRows(), queryInt(c, "SELECT COUNT(*) FROM skin WHERE properties IS NOT NULL"),
                "回填后 skin.properties 非 NULL 行数");
        assertEquals(profile.expectedSkinNullPropRows(), queryInt(c, "SELECT COUNT(*) FROM skin WHERE properties IS NULL"),
                "account.properties 为 NULL 的 skin 行必须保持 NULL");
        try (PreparedStatement ps = c.prepareStatement("SELECT properties FROM skin WHERE id = ?")) {
            ps.setLong(1, LegacyFixtures.EMPTY_ACCOUNT_PROPERTIES_INDEX + 1L);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), "空串属性边界行应存在");
                String actual = rs.getString(1);
                assertNotNull(actual, "account.properties 为空串(非 NULL)时 skin.properties 必须复制为空串而不是 NULL");
                assertEquals("", actual, "account.properties 空串必须原样复制为 skin.properties 空串");
            }
        }
    }

    /**
     * 手工在版本号未写前完成 v3 回填：合法 IP 归一 + 非 NULL 标记时间，用来检测 manager 是否重写已有数据。
     */
    private static void manualBackfillLoginState(Connection c, LegacyFixtures.Profile profile) throws SQLException {
        boolean autoCommit = c.getAutoCommit();
        c.setAutoCommit(false);
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO account_login_state (account, last_login_ip, last_login_time, updated_at) VALUES (?, ?, ?, ?)")) {
            int pending = 0;
            for (int i = 0; i < profile.total(); i++) {
                ps.setString(1, LegacyFixtures.accountName(i));
                String ip = LegacyFixtures.normalizedLastLoginIp(i);
                if (ip == null) ps.setNull(2, Types.VARCHAR);
                else ps.setString(2, ip);
                ps.setLong(3, LegacyFixtures.MANUAL_LOGIN_TIME_BASE + i);
                ps.setLong(4, LegacyFixtures.MANUAL_UPDATED_AT_BASE + i);
                ps.addBatch();
                if (++pending == 300) {
                    ps.executeBatch();
                    pending = 0;
                }
            }
            if (pending > 0) ps.executeBatch();
            c.commit();
        } catch (SQLException | RuntimeException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(autoCommit);
        }
    }

    private static void verifyManualLoginStatePreserved(Connection c, LegacyFixtures.Profile profile) throws SQLException {
        int count = 0;
        String sql = "SELECT account, last_login_ip, last_login_time, updated_at FROM account_login_state ORDER BY account";
        try (PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String account = rs.getString(1);
                int i = parseAccountIndex(account);
                assertTrue(i >= 0 && i < profile.total());
                assertEquals(account, LegacyFixtures.accountName(i));
                assertEquals(LegacyFixtures.normalizedLastLoginIp(i), rs.getString(2), "手工回填的 last_login_ip 不得被改写: " + account);
                long lastLoginTime = rs.getLong(3);
                assertFalse(rs.wasNull(), "手工回填的 last_login_time 不得被清空: " + account);
                assertEquals(LegacyFixtures.MANUAL_LOGIN_TIME_BASE + i, lastLoginTime, "手工回填的 last_login_time 不得被重写: " + account);
                long updatedAt = rs.getLong(4);
                assertFalse(rs.wasNull());
                assertEquals(LegacyFixtures.MANUAL_UPDATED_AT_BASE + i, updatedAt, "手工回填的 updated_at 不得被重写: " + account);
                count++;
            }
        }
        assertEquals(profile.total(), count, "account_login_state 行数不得变化");
    }

    /**
     * 手工完成 v4 回填：第 0 行写入与 account.properties 不同的自定义值（模拟已有皮肤覆盖），其余按规则回填。
     */
    private static void manualBackfillSkinProperties(Connection c, LegacyFixtures.Profile profile) throws SQLException {
        boolean autoCommit = c.getAutoCommit();
        c.setAutoCommit(false);
        try (PreparedStatement ps = c.prepareStatement("UPDATE skin SET properties = ? WHERE id = ?")) {
            int pending = 0;
            for (int i = 0; i < profile.total(); i++) {
                if (!profile.hasSkinRow(i)) continue;
                String value;
                if (!profile.hasAccountProperties(i)) value = null;
                else value = i == 0 ? LegacyFixtures.MANUAL_SKIN_SENTINEL : LegacyFixtures.accountProperties(i);
                if (value == null) ps.setNull(1, Types.VARCHAR);
                else ps.setString(1, value);
                ps.setLong(2, i + 1L);
                ps.addBatch();
                if (++pending == 300) {
                    ps.executeBatch();
                    pending = 0;
                }
            }
            if (pending > 0) ps.executeBatch();
            c.commit();
        } catch (SQLException | RuntimeException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(autoCommit);
        }
    }

    private static void verifyManualSkinBackfillPreserved(Connection c, LegacyFixtures.Profile profile) throws SQLException {
        int count = 0;
        String sql = "SELECT s.id, s.properties, a.properties FROM skin s LEFT JOIN account a ON a.mc_uuid = s.mc_uuid ORDER BY s.id";
        try (PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                long id = rs.getLong(1);
                int i = (int) id - 1;
                assertTrue(i >= 0 && i < profile.total() && profile.hasSkinRow(i), "出现夹具之外的 skin 行: id=" + id);
                String accountProperties = profile.hasAccountProperties(i) ? LegacyFixtures.accountProperties(i) : null;
                String expectedSkinProperties = accountProperties == null ? null
                        : (i == 0 ? LegacyFixtures.MANUAL_SKIN_SENTINEL : accountProperties);
                assertEquals(accountProperties, rs.getString(3), "account.properties fixture 自检, index=" + i);
                assertEquals(expectedSkinProperties, rs.getString(2), "手工回填/已有自定义的 skin.properties 不得被覆盖, index=" + i);
                count++;
            }
        }
        assertEquals(profile.expectedSkinRows(), count, "skin 行数不得变化");
    }

    private static long countRawEmptyIp(LegacyFixtures.Profile profile) {
        long count = 0;
        for (int i = 0; i < profile.total(); i++) if ("".equals(LegacyFixtures.rawLastLoginIp(i))) count++;
        return count;
    }

    private static long countRawNullIp(LegacyFixtures.Profile profile) {
        long count = 0;
        for (int i = 0; i < profile.total(); i++) if (LegacyFixtures.rawLastLoginIp(i) == null) count++;
        return count;
    }

    private static int parseAccountIndex(String account) {
        assertNotNull(account, "账号不能为 NULL");
        assertTrue(account.matches("u\\d{5}"), "非夹具账号格式: " + account);
        return Integer.parseInt(account.substring(1));
    }

    private static List<String> indexesOf(SchemaInspector.NormalizedSchema schema, String table) {
        return schema.indexes().stream().filter(signature -> signature.startsWith(table + "|")).toList();
    }

    /**
     * 版本非法的 bootstrap 失败路径：SQLite 把建表也一起回滚（表不存在）；MySQL / SQL Server 的 initializeTables 先提交
     * （表存在但必须为空）。两种情况下都不得有任何回填数据。
     */
    private static void assertTableMissingOrEmpty(Connection c, DatabaseDialect dialect, String table, String message)
            throws SQLException {
        if (SchemaInspector.capture(c, dialect).columnsByTable().containsKey(table)) {
            assertEquals(0, queryInt(c, "SELECT COUNT(*) FROM " + table), message);
        }
    }

    private static List<String> foreignKeysOf(SchemaInspector.NormalizedSchema schema, String table) {
        return schema.foreignKeys().stream().filter(signature -> signature.startsWith(table + "|")).toList();
    }

    private static int dialectErrorCode(DatabaseDialect dialect) {
        return switch (dialect) {
            case MYSQL -> 1142;
            case SQLSERVER -> 262;
            case SQLITE -> 8;
        };
    }

    /**
     * 各数据方言语义对应的 DDL 权限不足错误消息（经 JDBC 连接代理注入，仅用于测试错误提示分支）。
     */
    private static String dialectErrorMessage(DatabaseDialect dialect) {
        return switch (dialect) {
            case MYSQL -> "DDL command denied to user 'alogin_app'@'localhost' for table 'skin'";
            case SQLSERVER -> "DDL permission denied in database 'alogin_schema_it'.";
            case SQLITE -> "attempt to write a readonly database";
        };
    }

    private static void insertMinimalAccount(Connection c, long id, String account, String mcUuid) throws SQLException {
        int rows = executeUpdate(c, "INSERT INTO account (id, account, email, nick_name, password, salt, algorithm, mc_uuid, registration_time) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                id, account, account + "@it.example", "nick" + account, "synthetic-password-hash", "salt", "ARGON2ID",
                mcUuid, 1_700_000_000_000L);
        assertEquals(1, rows, "插入最小测试账号");
    }

    /**
     * 手工完成一半（偶数索引）的 v3 回填：合法归一 IP + 非 NULL 标记时间；奇数索引留给 bootstrap 补插。
     */
    private static void manualBackfillLoginStatePartial(Connection c, LegacyFixtures.Profile profile) throws SQLException {
        boolean autoCommit = c.getAutoCommit();
        c.setAutoCommit(false);
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO account_login_state (account, last_login_ip, last_login_time, updated_at) VALUES (?, ?, ?, ?)")) {
            int pending = 0;
            for (int i = 0; i < profile.total(); i++) {
                if (i % 2 != 0) continue;
                ps.setString(1, LegacyFixtures.accountName(i));
                String ip = LegacyFixtures.normalizedLastLoginIp(i);
                if (ip == null) ps.setNull(2, Types.VARCHAR);
                else ps.setString(2, ip);
                ps.setLong(3, LegacyFixtures.MANUAL_LOGIN_TIME_BASE + i);
                ps.setLong(4, LegacyFixtures.MANUAL_UPDATED_AT_BASE + i);
                ps.addBatch();
                if (++pending == 300) {
                    ps.executeBatch();
                    pending = 0;
                }
            }
            if (pending > 0) ps.executeBatch();
            c.commit();
        } catch (SQLException | RuntimeException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(autoCommit);
        }
    }

    /**
     * 校验“一半手工回填 + 一半由 bootstrap 补插”：已有偶数行保持原标记时间/归一 IP；奇数行 last_login_time=NULL、
     * updated_at 同批一致且落在本次 bootstrap 时间窗内。
     */
    private static void verifyPartialV3Backfill(Connection c, LegacyFixtures.Profile profile, long notBefore, long notAfter)
            throws SQLException {
        int count = 0;
        Long insertedUpdatedAt = null;
        String sql = "SELECT account, last_login_ip, last_login_time, updated_at FROM account_login_state ORDER BY account";
        try (PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String account = rs.getString(1);
                int i = parseAccountIndex(account);
                assertTrue(i >= 0 && i < profile.total(), "出现夹具之外的账号: " + account);
                assertEquals(LegacyFixtures.normalizedLastLoginIp(i), rs.getString(2), "last_login_ip, account=" + account);
                long lastLoginTime = rs.getLong(3);
                boolean lastLoginTimeNull = rs.wasNull();
                long updatedAt = rs.getLong(4);
                assertFalse(rs.wasNull(), "updated_at 不得为 NULL, account=" + account);
                if (i % 2 == 0) {
                    assertFalse(lastLoginTimeNull, "已有行 last_login_time 不得被清空: " + account);
                    assertEquals(LegacyFixtures.MANUAL_LOGIN_TIME_BASE + i, lastLoginTime, "已有行 last_login_time 不得被重写: " + account);
                    assertEquals(LegacyFixtures.MANUAL_UPDATED_AT_BASE + i, updatedAt, "已有行 updated_at 不得被重写: " + account);
                } else {
                    assertTrue(lastLoginTimeNull, "补插行 last_login_time 必须为 NULL: " + account);
                    assertTrue(updatedAt >= notBefore && updatedAt <= notAfter,
                            "补插行 updated_at 应落在本次回填时间窗内: " + updatedAt + ", account=" + account);
                    if (insertedUpdatedAt == null) insertedUpdatedAt = updatedAt;
                    else assertEquals(insertedUpdatedAt.longValue(), updatedAt, "同一批补插行 updated_at 应一致, account=" + account);
                }
                count++;
            }
        }
        assertEquals(profile.total(), count, "account_login_state 应为每个账号恰好一行");
        assertNotNull(insertedUpdatedAt, "应存在由 bootstrap 补插的行");
    }

    // ------------------------------------------------------------------ 夹具/手工 DDL 执行工具

    private static void createBaselineSchema(Connection c, DatabaseDialect dialect) throws SQLException {
        for (String table : BASELINE_TABLES) {
            executeScript(c, readResource("schema/" + dialect.key() + "/" + table + ".sql"));
        }
    }

    private static void createLatestTable(Connection c, DatabaseDialect dialect, String table) throws SQLException {
        executeScript(c, readResource("SQL/" + dialect.key() + "/" + table + ".sql"));
    }

    private static void executeScript(Connection c, String script) throws SQLException {
        for (String sql : SqlScriptSplitter.split(script)) {
            try (Statement statement = c.createStatement()) {
                statement.execute(sql);
            }
        }
    }

    private static String readResource(String path) {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        if (loader == null) loader = SchemaMigrationContract.class.getClassLoader();
        try (InputStream in = loader.getResourceAsStream(path)) {
            if (in == null) throw new IllegalStateException("classpath 缺少资源: " + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读取 classpath 资源失败: " + path, e);
        }
    }

    /**
     * data_version=2 且 v2 两张表已存在的"部分应用"库（尚未建 account_login_state）。
     */
    private static void createVersion2Database(Connection c, DatabaseDialect dialect, LegacyFixtures.Profile profile) throws SQLException {
        createBaselineSchema(c, dialect);
        LegacyFixtures.seedLegacy(c, dialect, profile);
        createLatestTable(c, dialect, "data_version");
        insertDataVersion(c, 2);
        createLatestTable(c, dialect, "player_playtime");
        createLatestTable(c, dialect, "playtime_session");
    }

    /**
     * data_version=3：v2 表已建、account_login_state 已手工建好并完整回填（带标记时间），skin 尚未加 properties。
     */
    private static void createVersion3Database(Connection c, DatabaseDialect dialect, LegacyFixtures.Profile profile) throws SQLException {
        createBaselineSchema(c, dialect);
        LegacyFixtures.seedLegacy(c, dialect, profile);
        createLatestTable(c, dialect, "data_version");
        insertDataVersion(c, 3);
        createLatestTable(c, dialect, "player_playtime");
        createLatestTable(c, dialect, "playtime_session");
        createLatestTable(c, dialect, "account_login_state");
        manualBackfillLoginState(c, profile);
    }

    /**
     * data_version=4：v2/v3 已建并回填（带标记时间/自定义皮肤值）、skin.properties 已加列并完整回填，尚未建 v5 两表。
     */
    private static void createVersion4Database(Connection c, DatabaseDialect dialect, LegacyFixtures.Profile profile) throws SQLException {
        createBaselineSchema(c, dialect);
        LegacyFixtures.seedLegacy(c, dialect, profile);
        createLatestTable(c, dialect, "data_version");
        insertDataVersion(c, 4);
        createLatestTable(c, dialect, "player_playtime");
        createLatestTable(c, dialect, "playtime_session");
        createLatestTable(c, dialect, "account_login_state");
        manualBackfillLoginState(c, profile);
        DialectSql.addSkinPropertiesColumn(c, dialect);
        manualBackfillSkinProperties(c, profile);
    }

    /**
     * data_version=5：v2/v3/v4 已建并回填（带标记时间/自定义皮肤值）；account_two_factor 使用真实 v5 时代的 7 列定义
     * （schema-v5/&lt;dialect&gt;/account_two_factor.sql，无 enabled），two_factor_enrollment 与最新结构一致（无 enabled）。
     */
    private static void createVersion5Database(Connection c, DatabaseDialect dialect, LegacyFixtures.Profile profile) throws SQLException {
        createVersion4Database(c, dialect, profile);
        assertEquals(1, executeUpdate(c, "UPDATE data_version SET version = 5 WHERE id = 1"));
        executeScript(c, readResource("schema-v5/" + dialect.key() + "/account_two_factor.sql"));
        createLatestTable(c, dialect, "two_factor_enrollment");
    }

    private static void insertDataVersion(Connection c, int version) throws SQLException {
        assertEquals(1, executeUpdate(c, "INSERT INTO data_version (id, version) VALUES (1, ?)", version));
    }

    private static void insertV2MarkerRows(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO player_playtime (account, mc_uuid, playtime_ms, updated_at) VALUES (?, ?, ?, ?)")) {
            ps.setString(1, LegacyFixtures.accountName(0));
            ps.setString(2, LegacyFixtures.mcUuid(0));
            ps.setLong(3, V2_MARKER_PLAYTIME_MS);
            ps.setLong(4, V2_MARKER_UPDATED_AT);
            assertEquals(1, ps.executeUpdate());
        }
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO playtime_session (session_id, account, mc_uuid, server_id, started_at, last_heartbeat_at, ended_at, counted_ms, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, V2_MARKER_SESSION_ID);
            ps.setString(2, LegacyFixtures.accountName(0));
            ps.setString(3, LegacyFixtures.mcUuid(0));
            ps.setString(4, V2_MARKER_SERVER_ID);
            ps.setLong(5, V2_MARKER_STARTED_AT);
            ps.setLong(6, V2_MARKER_HEARTBEAT_AT);
            ps.setNull(7, Types.BIGINT);
            ps.setLong(8, V2_MARKER_COUNTED_MS);
            ps.setLong(9, V2_MARKER_STARTED_AT);
            assertEquals(1, ps.executeUpdate());
        }
    }

    private static void assertV2MarkerRowsPreserved(Connection c, LegacyFixtures.Profile profile) throws SQLException {
        assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM player_playtime"), "v2 恢复不得重建/清空已存在的 player_playtime");
        try (PreparedStatement ps = c.prepareStatement("SELECT account, mc_uuid, playtime_ms, updated_at FROM player_playtime");
             ResultSet rs = ps.executeQuery()) {
            assertTrue(rs.next());
            assertEquals(LegacyFixtures.accountName(0), rs.getString(1));
            assertEquals(LegacyFixtures.mcUuid(0), rs.getString(2));
            assertEquals(V2_MARKER_PLAYTIME_MS, rs.getLong(3));
            assertEquals(V2_MARKER_UPDATED_AT, rs.getLong(4));
            assertFalse(rs.next());
        }
        assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM playtime_session"), "v2 恢复不得重建/清空已存在的 playtime_session");
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT session_id, account, mc_uuid, server_id, started_at, last_heartbeat_at, ended_at, counted_ms, created_at FROM playtime_session");
             ResultSet rs = ps.executeQuery()) {
            assertTrue(rs.next());
            assertEquals(V2_MARKER_SESSION_ID, rs.getString(1));
            assertEquals(LegacyFixtures.accountName(0), rs.getString(2));
            assertEquals(LegacyFixtures.mcUuid(0), rs.getString(3));
            assertEquals(V2_MARKER_SERVER_ID, rs.getString(4));
            assertEquals(V2_MARKER_STARTED_AT, rs.getLong(5));
            assertEquals(V2_MARKER_HEARTBEAT_AT, rs.getLong(6));
            rs.getLong(7);
            assertTrue(rs.wasNull(), "ended_at 原值为 NULL 必须保留");
            assertEquals(V2_MARKER_COUNTED_MS, rs.getLong(8));
            assertEquals(V2_MARKER_STARTED_AT, rs.getLong(9));
            assertFalse(rs.next());
        }
        assertEquals(profile.total(), queryInt(c, "SELECT COUNT(*) FROM account_login_state"), "除 v2 两表外其余迁移仍应完成");
    }

    // ------------------------------------------------------------------ v5 标记行与读写工具

    private static final String TWO_FACTOR_MARKER_CREDENTIAL = "11111111-2222-3333-4444-555555555555";
    private static final String ENROLLMENT_MARKER_CREDENTIAL = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";

    private static byte[] twoFactorMarkerCiphertext() {
        byte[] bytes = new byte[48];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) (0xA0 + i);
        return bytes;
    }

    private static byte[] enrollmentMarkerCiphertext() {
        return new byte[]{0x00, 0x01, 0x7f, (byte) 0x80, (byte) 0xff, 0x5a};
    }

    private static void insertAccountTwoFactorMarkerRow(Connection c, String account) throws SQLException {
        assertEquals(1, insertAccountTwoFactor(c, account, TWO_FACTOR_MARKER_CREDENTIAL, twoFactorMarkerCiphertext(),
                2, 3_000_000_001L, 1_765_000_000_001L, 1_765_000_000_002L), "插入 account_two_factor 标记行");
    }

    private static void insertTwoFactorEnrollmentMarkerRow(Connection c, String account) throws SQLException {
        assertEquals(1, insertTwoFactorEnrollment(c, account, ENROLLMENT_MARKER_CREDENTIAL, enrollmentMarkerCiphertext(),
                3, 1_765_000_600_000L, 1_765_000_000_003L), "插入 two_factor_enrollment 标记行");
    }

    private static void insertTwoFactorMarkerRows(Connection c, String account) throws SQLException {
        insertAccountTwoFactorMarkerRow(c, account);
        insertTwoFactorEnrollmentMarkerRow(c, account);
    }

    private static void assertAccountTwoFactorMarkerRow(Connection c, String account) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT credential_id, secret_ciphertext, key_version, last_used_step, created_at, updated_at, enabled FROM account_two_factor WHERE account = ?")) {
            ps.setString(1, account);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), "account_two_factor 标记行应存在: " + account);
                assertEquals(TWO_FACTOR_MARKER_CREDENTIAL, rs.getString(1));
                assertArrayEquals(twoFactorMarkerCiphertext(), rs.getBytes(2));
                assertEquals(2, rs.getInt(3));
                assertEquals(3_000_000_001L, rs.getLong(4));
                assertEquals(1_765_000_000_001L, rs.getLong(5));
                assertEquals(1_765_000_000_002L, rs.getLong(6));
                assertTrue(rs.getBoolean(7), "未显式写 enabled 的标记行（含 v5→v6 迁移后的旧行）应为启用 true/1: " + account);
                assertFalse(rs.wasNull(), "enabled 不得为 NULL: " + account);
                assertFalse(rs.next(), "account_two_factor 每个账号只应有一行: " + account);
            }
        }
    }

    private static void assertTwoFactorEnrollmentMarkerRow(Connection c, String account) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT credential_id, secret_ciphertext, key_version, expires_at, created_at FROM two_factor_enrollment WHERE account = ?")) {
            ps.setString(1, account);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), "two_factor_enrollment 标记行应存在: " + account);
                assertEquals(ENROLLMENT_MARKER_CREDENTIAL, rs.getString(1));
                assertArrayEquals(enrollmentMarkerCiphertext(), rs.getBytes(2));
                assertEquals(3, rs.getInt(3));
                assertEquals(1_765_000_600_000L, rs.getLong(4));
                assertEquals(1_765_000_000_003L, rs.getLong(5));
                assertFalse(rs.next(), "two_factor_enrollment 每个账号只应有一行: " + account);
            }
        }
    }

    private static void assertTwoFactorMarkerRows(Connection c, String account) throws SQLException {
        assertAccountTwoFactorMarkerRow(c, account);
        assertTwoFactorEnrollmentMarkerRow(c, account);
    }

    private static int insertAccountTwoFactor(Connection c, String account, String credentialId, byte[] ciphertext,
                                             int keyVersion, Long lastUsedStep, long createdAt, long updatedAt) throws SQLException {
        return insertAccountTwoFactor(c, account, credentialId, ciphertext, keyVersion, lastUsedStep, createdAt, updatedAt, null);
    }

    /**
     * @param enabled {@code null} 表示 INSERT 不写 enabled 列（走库默认值，要求目标表已含 enabled）；非 null 时显式写入
     */
    private static int insertAccountTwoFactor(Connection c, String account, String credentialId, byte[] ciphertext,
                                             int keyVersion, Long lastUsedStep, long createdAt, long updatedAt,
                                             Boolean enabled) throws SQLException {
        if (enabled != null) {
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO account_two_factor (account, credential_id, secret_ciphertext, key_version, last_used_step, created_at, updated_at, enabled) VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
                ps.setString(1, account);
                ps.setString(2, credentialId);
                ps.setBytes(3, ciphertext);
                ps.setInt(4, keyVersion);
                if (lastUsedStep == null) ps.setNull(5, Types.BIGINT);
                else ps.setLong(5, lastUsedStep);
                ps.setLong(6, createdAt);
                ps.setLong(7, updatedAt);
                ps.setBoolean(8, enabled);
                return ps.executeUpdate();
            }
        }
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO account_two_factor (account, credential_id, secret_ciphertext, key_version, last_used_step, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, account);
            ps.setString(2, credentialId);
            ps.setBytes(3, ciphertext);
            ps.setInt(4, keyVersion);
            if (lastUsedStep == null) ps.setNull(5, Types.BIGINT);
            else ps.setLong(5, lastUsedStep);
            ps.setLong(6, createdAt);
            ps.setLong(7, updatedAt);
            return ps.executeUpdate();
        }
    }

    private static int insertTwoFactorEnrollment(Connection c, String account, String credentialId, byte[] ciphertext,
                                                int keyVersion, long expiresAt, long createdAt) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO two_factor_enrollment (account, credential_id, secret_ciphertext, key_version, expires_at, created_at) VALUES (?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, account);
            ps.setString(2, credentialId);
            ps.setBytes(3, ciphertext);
            ps.setInt(4, keyVersion);
            ps.setLong(5, expiresAt);
            ps.setLong(6, createdAt);
            return ps.executeUpdate();
        }
    }

    // ------------------------------------------------------------------ 通用 JDBC 小工具

    private static DatabaseSchemaManager manager(DialectBackend db) {
        return new DatabaseSchemaManager(db.dialect().key());
    }

    private static int currentVersion(Connection c) throws SQLException {
        return queryInt(c, "SELECT version FROM data_version WHERE id = 1");
    }

    private static void assertVersion(Connection c, int expected) throws SQLException {
        assertEquals(expected, currentVersion(c), "data_version.version");
        assertEquals(1, queryInt(c, "SELECT COUNT(*) FROM data_version WHERE id = 1"), "data_version 必须恰好有 id=1 一行");
    }

    private static int queryInt(Connection c, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, params);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), "查询无结果: " + sql);
                return rs.getInt(1);
            }
        }
    }

    private static long queryLong(Connection c, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, params);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), "查询无结果: " + sql);
                return rs.getLong(1);
            }
        }
    }

    private static int executeUpdate(Connection c, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, params);
            return ps.executeUpdate();
        }
    }

    private static void bind(PreparedStatement ps, Object... params) throws SQLException {
        for (int i = 0; i < params.length; i++) {
            Object value = params[i];
            int index = i + 1;
            if (value == null) ps.setNull(index, Types.VARCHAR);
            else if (value instanceof String text) ps.setString(index, text);
            else if (value instanceof Boolean flag) ps.setBoolean(index, flag);
            else if (value instanceof Integer number) ps.setInt(index, number);
            else if (value instanceof Long number) ps.setLong(index, number);
            else ps.setObject(index, value);
        }
    }

    private static Map<String, List<String>> snapshotAllTables(Connection c) throws SQLException {
        Map<String, List<String>> snapshot = new LinkedHashMap<>();
        for (String table : EXPECTED_TABLES) {
            snapshot.put(table, snapshotQuery(c, "SELECT * FROM " + table + " ORDER BY " + PRIMARY_KEY_COLUMNS.get(table)));
        }
        return snapshot;
    }

    private static Map<String, List<String>> snapshotLegacyUnchangedProjection(Connection c) throws SQLException {
        Map<String, List<String>> snapshot = new LinkedHashMap<>();
        snapshot.put("account", snapshotQuery(c, "SELECT * FROM account ORDER BY id"));
        snapshot.put("login_throttle", snapshotQuery(c, "SELECT * FROM login_throttle ORDER BY account"));
        snapshot.put("skin(base columns)", snapshotQuery(c, "SELECT id, mc_uuid, skin_uuid, skin_img, avatar FROM skin ORDER BY id"));
        snapshot.put("skin_library", snapshotQuery(c, "SELECT * FROM skin_library ORDER BY id"));
        snapshot.put("user_config", snapshotQuery(c, "SELECT * FROM user_config ORDER BY id"));
        return snapshot;
    }

    /**
     * v2/v3/v4 阶段（v5 两表尚未创建时）全量快照：旧表投影 + 完整 skin + 登录态 + v2 表 + data_version。
     * 不查询 v5 两表，因此也适用于 v3 冲突等尚未升到最新版本的用例。
     */
    private static Map<String, List<String>> snapshotBeforeV5Tables(Connection c) throws SQLException {
        Map<String, List<String>> snapshot = new LinkedHashMap<>(snapshotLegacyUnchangedProjection(c));
        snapshot.put("skin(full)", snapshotQuery(c, "SELECT * FROM skin ORDER BY id"));
        snapshot.put("account_login_state", snapshotQuery(c, "SELECT * FROM account_login_state ORDER BY account"));
        snapshot.put("player_playtime", snapshotQuery(c, "SELECT * FROM player_playtime ORDER BY account"));
        snapshot.put("playtime_session", snapshotQuery(c, "SELECT * FROM playtime_session ORDER BY session_id"));
        snapshot.put("data_version", snapshotQuery(c, "SELECT * FROM data_version ORDER BY id"));
        return snapshot;
    }

    private static List<String> snapshotQuery(Connection c, String sql) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Statement statement = c.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            ResultSetMetaData meta = rs.getMetaData();
            int columns = meta.getColumnCount();
            while (rs.next()) {
                StringBuilder row = new StringBuilder();
                for (int column = 1; column <= columns; column++) {
                    if (column > 1) row.append('\u001f');
                    row.append(canonical(rs.getObject(column)));
                }
                rows.add(row.toString());
            }
        }
        return rows;
    }

    private static String canonical(Object value) {
        if (value == null) return "\u0000NULL";
        if (value instanceof byte[] bytes) return "hex:" + HexFormat.of().formatHex(bytes);
        if (value instanceof String text) return "str" + text.length() + ":" + text;
        return value.getClass().getSimpleName().toLowerCase(Locale.ROOT) + ":" + value;
    }
}

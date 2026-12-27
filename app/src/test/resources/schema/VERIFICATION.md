# DatabaseSchemaManager 三方言集成测试 — 重审与实测记录（脱敏）

日期：2026-12-26（本轮由 `schema-tests-v2` 独立重审、补强并重跑）。
被测代码：工作区分支 `feat/db-migration-schema` 最新未提交主代码（含 lead 本轮对 `DatabaseSchemaManager.bootstrap` 的两次修复）。
可写范围仅：`app/src/test/java/xyz/apleax/ALogin/SQL/Migrate/` 与 `app/src/test/resources/schema/`。本文档与测试代码均**不包含任何数据库口令**；口令只从环境变量或本机既有 `.cnf`/`ENV.md` 读取后注入进程环境。

> 本文件取代上一版 `VERIFICATION.md`：上一版的 15 用例/45 计数、耗时与“SQLite 写锁未测 / 未验证 HikariCP / 未比较列类型”等限制均已过期，已按本轮实测重写；历史缺陷记录保留并标明出处。**只记录本轮真实运行结果**；未重新验证的历史状态单独标注。

## 1. 运行方式（环境变量门控，默认不依赖外部库）

- MySQL（`ALOGIN_IT_MYSQL_ADMIN_URL` / `ALOGIN_IT_MYSQL_USER` / `ALOGIN_IT_MYSQL_PASSWORD`）：
  `jdbc:mysql://127.0.0.1:3306/?sslMode=DISABLED&allowPublicKeyRetrieval=true&characterEncoding=UTF-8&rewriteBatchedStatements=true`，用户 `root`，口令取自本机 `TestServer/testrun-20261216/mysql-root.cnf`（注入进程环境，不落盘/不回显）。
- SQL Server（`ALOGIN_IT_MSSQL_ADMIN_URL` / `ALOGIN_IT_MSSQL_USER` / `ALOGIN_IT_MSSQL_PASSWORD`）：
  `jdbc:sqlserver://127.0.0.1:1433;databaseName=master;encrypt=false;trustServerCertificate=true`，用户 `sa`，口令由 lead 指向同一本机测试口令来源（注入进程环境，不落盘/不回显）。
- 未设置对应三项环境变量时，该类全部用例由 `@BeforeEach` 的 `Assumptions.assumeTrue` 跳过；默认运行只跑 SQLite（文件库）。
- 每个外部库用例经 `MysqlBackend` / `SqlServerBackend` 创建唯一 `alogin_schema_it_<12位随机hex>` 临时库，`@AfterEach` 中 DROP；代码校验库名前缀/字符并只操作自己创建的临时库。SQLite 用例每个方法用 `@TempDir` 下独立 `.db` 文件，JUnit 结束清理。
- Maven 离线模式使用工作区 `.mvn/settings-local.xml` + `.mvnrepo` 本地仓库，`-pl app -am` 反应堆直接使用本次最新编译的 core/entity/server/app；未修改任何 pom/配置。

本轮实际执行的命令（仓库根目录，PowerShell 中 `-D...` 参数需整体加引号）：

```powershell
# 最终全量（三方言都启用环境变量；先 clean 重新编译最新主代码与测试）
mvn -o -pl app -am clean test `
  '-Dtest=SqliteSchemaMigrationTest,MysqlSchemaMigrationTest,SqlServerSchemaMigrationTest' `
  '-Dsurefire.failIfNoSpecifiedTests=false'

# 默认（不设外部库环境变量；同时匹配 core 的 SqlScriptSplitterTest 与三个方言类）
mvn -o -pl app -am '-Dtest=xyz.apleax.ALogin.SQL.Migrate.*Test' '-Dsurefire.failIfNoSpecifiedTests=false' test
```

## 2. 最终实测结果（最新主代码 + 本轮测试，clean 后同一次反应堆运行）

运行时间：2026-12-26 07:26（Asia/Shanghai）。日志：`%TEMP%\schema-final-all3.log`（临时文件，不含口令，结束时未入库）。

| 方言 | Tests run | Failures | Errors | Skipped | 耗时(s) | 结果 |
|---|---:|---:|---:|---:|---:|---|
| MySQL（本机 127.0.0.1:3306，MySQL 9.1.0） | 29 | 0 | 0 | 2 | 24.93 | PASS |
| SQLite（@TempDir 独立文件，sqlite-jdbc 3.51.2.0） | 29 | 0 | 0 | 1 | 6.912 | PASS |
| SQL Server（本机 127.0.0.1:1433，2022 RTM-GDR 16.0.1230.4） | 29 | 0 | 0 | 2 | 18.62 | PASS |
| **合计** | **87** | **0** | **0** | **5** | — | **BUILD SUCCESS** |

跳过明细（共 5）：
- MySQL / SQL Server 各跳过 2 个 SQLite 专用用例：`sqliteMigrationFailsFastWhenAnotherConnectionHoldsWriteLock`、`sqliteHikariSingleConnectionPoolBootstrapsAndRecoversAfterFailedMigration`（`sqliteWriteLockSupported()` 门控；SQLite 写锁/Hikari 单连接池场景不适用外部库）。
- SQLite 跳过 1 个：`migrationLockHeldByAnotherSessionAbortsWithoutAdvancingVersion`（SQLite 无 GET_LOCK/sp_getapplock，改用 BEGIN IMMEDIATE + busy_timeout，由上述两个 SQLite 专用用例覆盖）。

关键日志出现次数（最终全量日志实测）：
`数据库结构版本初始化: 4（新库）` 21 次、`数据库结构版本初始化: 1（存量库基线）` 23 次、`v1 -> v2` 32 次、`v2 -> v3` 48 次、`v3 -> v4` 57 次。

### 2.1 默认不设外部库环境变量（本轮实测）

- core：`xyz.apleax.ALogin.SQL.Migrate.SqlScriptSplitterTest` Tests run 2 / Failures 0 / Errors 0 / Skipped 0。
- app：`MysqlSchemaMigrationTest` 29 run / 29 skipped（0.100 s）；`SqlServerSchemaMigrationTest` 29 run / 29 skipped（0.026 s）；`SqliteSchemaMigrationTest` 29 run / 0 fail / 0 error / 1 skipped（6.983 s）。
- app 汇总：`Tests run: 87, Failures: 0, Errors: 0, Skipped: 59` / `BUILD SUCCESS`（surefire 的 Tests run 含 skipped；实际执行 28 个 SQLite 用例，全部通过；外部库类仅作 Assumptions 跳过，未连接外部库）。

### 2.2 清理核对（最终运行后实测）

- MySQL：`SELECT COUNT(*) FROM information_schema.SCHEMATA WHERE SCHEMA_NAME LIKE 'alogin_schema_it_%'` → `0`；既有 `alogin`、`alogin_test`、`alogin_test_lab` 均仍存在。
- SQL Server（JDBC 只读探针查询 `sys.databases`）：`alogin_schema_it_*` 残留 `0`；既有 `ALogin` 仍存在。未尝试连接/修改其它库。
- SQLite：临时库文件由 JUnit `@TempDir` 回收；仓库内无残留 `.db` 文件。临时探针源码/日志均已删除；仅本目录测试文件与 `VERIFICATION.md` 为交付物。

## 3. 本轮审计发现与修复

### 3.1 主代码缺陷（本轮新发现；只回报 lead，未改主代码）

1. **`initializeTables` 在迁移锁之外，双实例并发首启可致启动失败（中低）**
   - 位置（修复前）：`DatabaseSchemaManager.bootstrap` 先 `initializeTables(connection)` 再 `migrate(connection,newDatabase)`；命名锁只在 `migrate` 内取，SQLite 的 `BEGIN IMMEDIATE` 更晚。`initializeTables` 的 `tableExists→CREATE TABLE` 无锁、无 `IF NOT EXISTS`。
   - 复现（MySQL 9.1 临时库；确定性线程交错探针，测试完已删除）：用 JDBC 代理把实例 A 暂停在 `initializeTables` 已判定 `account` 不存在之后、执行 `CREATE TABLE account` 之前；期间实例 B 正常 bootstrap 到 v4；放行 A 后 A 抛 `IllegalStateException: 数据库表初始化失败: Table 'account' already exists`。另一探针：另一会话持有 `GET_LOCK('alogin_schema_migration')` 时，1 秒超时 manager 对空库 bootstrap，在报“无法获取数据库迁移锁”前已建出全部 9 张表。
   - 影响：多实例同时首启/滚动重启重叠时抢输的实例启动中止（需重启），但不会写坏数据，也不会半套建表。
   - lead 修复（现主代码已核读）：`bootstrap` 在 MySQL/SQL Server 先取命名锁再 `validateStoredVersionBeforeInitialization → tableExists → initializeTables → runMigrations → finally releaseNamedLock`；SQLite 把校验 + 建表 + `runMigrations` 全部并入同一个 `BEGIN IMMEDIATE … COMMIT` 事务（内部 `initializeTables(connection, true)` 直接逐条执行脚本、不切换提交模式）。`migrate(Connection,boolean)` 保持原有加锁逻辑。
   - 回归覆盖：`concurrentFreshBootstrapSerializesOnLockWithoutDuplicatedDdl`（确定性复现原交错：第一实例持锁暂停在建表前，第二实例 1 秒超时必须拿不到锁且 0 张表；放行后第一实例成功，第三实例幂等）、`lockHeldOnFreshDatabaseAbortsWithoutCreatingAnyTableAndSucceedsAfterRelease`、以及加强后的 `migrationLockHeldByAnotherSessionAbortsWithoutAdvancingVersion`（锁被占时除版本外不得出现任何新表/新列）。

2. **`stored > LATEST` 且结构不完整时，旧 bootstrap 会先补建缺失表再拒绝（migration-reviewer 发现，lead 修复）**
   - lead 在 `bootstrap` 锁内、`initializeTables` 之前新增 `validateStoredVersionBeforeInitialization`（`data_version` 表存在且版本行存在时，`version<1` 或 `>4` 立即 `IllegalStateException`）；`runMigrations` 内仍保留 `validateStoredVersion`。
   - 回归覆盖：`storedVersionAboveLatestOnIncompleteSchemaIsRejectedWithoutRecreatingMissingTables`（1.8.0 基线 5 表 + `data_version=5`，缺 v2/v3 三张表、skin 无 properties → 拒绝且不补建任何表/列、不改旧数据、版本保持 5；三方言实测通过）。

### 3.2 上一轮已修复的历史缺陷（本轮回归确认，修复前状态未重造）

- `migrateV2` 对 SQLite/SQL Server 的多语句 `playtime_session` 建表脚本误用单语句 `execute`，直调 `migrate` 会丢两条二级索引；上一轮改为 `executeScript` 逐条执行、`initializeTables` 改 `executeScriptAtomically`。
- 本轮核读现主代码仍为 `executeScript`/`executeScriptAtomically`，`directMigrateOnLegacyBaselineMatchesFreshBootstrapSchema` 在 SQLite（结构含 `ix_playtime_session_account_time`、`ix_playtime_session_uuid_time`）、MySQL、SQL Server 均实测通过；修复前的失败状态未回退主代码复现。

### 3.3 测试/支撑类修复与强化（不削弱原有断言）

- `SchemaInspector` 新增 `columnDetails` 与 `checkConstraints`：
  - `columnDetails` 读取列顺序、类型/长度/精度、可空、默认值、额外属性、字符集/排序规则（SQL Server 含默认约束名与定义）；`checkConstraints` 读取 MySQL `CHECK_CONSTRAINTS` / SQL Server `sys.check_constraints` 名称与定义（SQLite 内联 CHECK 无独立目录，返回空，由运行时拒绝用例覆盖）。
  - `freshAndLegacyMigratedSchemasHaveIdenticalTablesColumnsIndexesAndForeignKeys`、`directMigrateOnLegacyBaselineMatchesFreshBootstrapSchema` 在原有表/列集合、索引签名、外键签名之外，现同时断言列级元数据与 CHECK 定义完全一致；`newEmptyDatabaseBootstrapsToLatestVersionAndIsIdempotent` 断言二次 bootstrap 列级元数据不变。可发现“内置迁移 DDL 与 `SQL/<dialect>/*.sql` 类型/默认值/列顺序漂移”这类旧断言漏掉的缺陷。
- `afterV3StructureConflictIsRepairedBootstrapCanComplete` 补上 `assertLatestStructure`（原仅查 skin 有 properties + 数据）；`DialectSql.createLoginStateWithoutUpdatedAt` 补全与正式 DDL 同名的外键 `fk_account_login_state_account`，修复后的结构断言才覆盖完整约束。
- `migrationLockHeldByAnotherSessionAbortsWithoutAdvancingVersion` 改为断言失败时库内只有原基线 5 表 + 预置 `data_version`（不出现 `player_playtime`/`playtime_session`/`account_login_state`/`skin.properties`），并断言旧 `skin` 行数不变。
- `dataVersionZeroOrNegativeIsRejectedWithoutBackfill` 调整为断言 v2/v3 表“要么不存在、要么 0 行”（SQLite 新事务会把 initializeTables 一并回滚，MySQL/SQL Server 的 initializeTables 在锁内先提交为空表；两种都不允许回填），并校验 `account` 旧数据不变。
- 新增 `FaultInjectingConnections`（仅在真实 JDBC 连接外代理 `Statement.execute*(sql)` 注入指定错误码/消息的 `SQLException`，其余调用透传；事务回滚、autoCommit 恢复、锁释放仍由真实数据库结算）与 `PausingConnections`（确定性并发交错用暂停代理，仅测试支撑类）。
- `DialectBackend` 增加默认 `jdbcUrl()`（SQLite 文件库返回 JDBC URL，供 Hikari 用例）；`SqliteSchemaMigrationTest` 覆写 `sqliteWriteLockSupported()`。
- `schema/{mysql,sqlite,sqlserver}/*.sql` 基线 DDL 夹具文件零改动（见 §4 审计）；`LegacyFixtures` 合成数据仅新增索引 3 的 `account.properties=""` 空串边界（见 §4），行数/档位/计数不变。

## 4. 夹具与真实 1.8.0 结构审计

- **MySQL**：`schema/mysql/{account,login_throttle,skin,skin_library,user_config}.sql` 与 `git show HEAD:app/src/main/resources/SQL/mysql/<同名>.sql` 逐行内容完全一致（忽略文件末尾换行差异）；即真实 1.8.0 基线：`account` 含 `pepper_version`、`skin` 无 `properties`、`login_throttle` 为基线结构。无偏差、未修改。
- **SQLite / SQL Server**：仓库 `HEAD` 从未交付这两套方言的 1.8.0 DDL（当前 `SQL/sqlite|sqlserver/*` 均为本分支新增），故基线夹具是按 1.8.0 MySQL 语义等价手写的 5 份 DDL。实测逐文件对比：两方言基线夹具与当前最新 DDL 的 `account/login_throttle/skin_library/user_config` 完全相同，唯一差异是基线 `skin` 不含 `properties` 列（最新 `skin` 含）。无其它漂移；未修改夹具。
- 合成数据档位未变（`LegacyFixtures`）：完整档 1452 账号，其中 955 有 skin 且 account.properties 非 NULL、50 有 skin 但 properties 为 NULL、50 有 properties 无 skin 行（`skin` 行 1005）；IP 8 形态循环（IPv4/IPv6 大小写/NULL/空串）。精简档 96 账号：64 有属性+16 NULL 属性=80 skin 行，70 个 account.properties 非 NULL（含 6 个无 skin 行）。
- 本轮新增材料化边界（未改行数/档位）：`EMPTY_ACCOUNT_PROPERTIES_INDEX = 3`（三档位中均属于“有 skin 且 account.properties 非 NULL”组）的 `account.properties` 返回非 NULL 空串 `""`。`verifySkinBackfilled` 除逐行比对外显式断言 `skin.properties` 等于 `""` 且非 NULL（不得被 `IS NOT NULL` 条件漏成 NULL，也不得在“已非 NULL 覆盖”恢复用例中被当空值覆盖）；`verifyAccountsOriginalColumns` 断言旧 `account.properties` 原样保留空串。

## 5. 覆盖矩阵（每方言 29 个 @Test；SQLite 专用 2 个、命名锁 1 个按方言跳过）

| # | 用例（SchemaMigrationContract / SqliteSchemaMigrationTest 继承） | 覆盖点 |
|---:|---|---|
| 1 | newEmptyDatabaseBootstrapsToLatestVersionAndIsIdempotent | 新空库 → v4；9 表/全部列集合、主键/唯一/二级索引/FK；仅 data_version 一行 (1,4)；其余表空；二次 bootstrap 数据/结构/列级元数据不变 |
| 2 | legacy180DatabaseMigratesThroughAllVersionsBackfillsAndIsIdempotent | 1.8.0 基线 + 完整档 1452 行 → v4；登录态逐行（IP 归一含空串→NULL、last_login_time NULL、updated_at 同批且在时间窗）；皮肤 955 回填/50 保持 NULL/无新建；旧列旧表逐列原值；二次 bootstrap 全表快照不变 |
| 3 | dataVersionTableRejectsDuplicateIdAndInvalidId | id=1 重复被拒（三方言）；SQLite/SQL Server 的 CHECK(id=1) 拒绝 id=2；版本/行数不变 |
| 4 | recoversWhenV2TablesWereCreatedManuallyButVersionNotRecorded | 手工建好最新 v2 两表 + 标记行 + data_version=1 → 不重建/不覆盖标记行，结构完整，继续升到 4 并完成 v3/v4 |
| 5 | recoversWhenV3TableExistsEmptyAndVersionIsTwo | data_version=2 + 手工建好空 account_login_state → v3 回填并升到 4 |
| 6 | recoversWhenV3BackfillWasAlreadyCompletedButVersionIsTwo | v3 已手工完整回填（带非 NULL 标记时间）+ UPDATE/DELETE 写守护触发器 → 只补版本；标记值不变、触发器未触发 |
| 7 | recoversWhenV4ColumnAddedButNotBackfilledAndVersionIsThree | v3 已完成 + 手工 ALTER 加 properties 未回填 → v4 只回填、v3 标记值不被改写 |
| 8 | recoversWhenV4BackfillWasAlreadyCompletedButVersionIsThree | v4 已手工回填（第 0 行自定义 sentinel 值）+ skin 写守护 → 只补版本；已有值/标记值不被覆盖，触发器未触发 |
| 9 | v3StructureConflictAbortsWithoutAdvancingVersionOrRunningV4 | 预建缺 updated_at 的 account_login_state → 异常含 `版本 3`/`账号登录态表`/`updated_at` 且有 cause；版本仍 2、v4 未执行、登录态 0 行、旧数据完整 |
| 10 | afterV3StructureConflictIsRepairedBootstrapCanComplete | 修复缺列后重跑成功到 4；**新增**完整 `assertLatestStructure`（表/列/索引/FK/PK 全部最新） |
| 11 | migrationLockHeldByAnotherSessionAbortsWithoutAdvancingVersion | MySQL GET_LOCK / SQL Server sp_getapplock 被另一会话占用；1 秒超时抛含锁名/等待 ≥500ms；**强化**：版本仍 1 且不出现任何新表/新列（仅基线 5 表+data_version）、旧数据不变；释放锁后迁移成功 |
| 12 | storedVersionAboveLatestIsRejectedWithoutDdlOrBackfill | 完整 v4 库改 version=5 并人为制造待回填项（删 2 行登录态、1 行 skin.properties 置 NULL）→ 拒绝且版本 5/数据/结构/全表快照不变 |
| 13 | **新增** storedVersionAboveLatestOnIncompleteSchemaIsRejectedWithoutRecreatingMissingTables | 基线 5 表 + data_version=5、缺 v2/v3 三表且 skin 无 properties → 版本过高消息；不补建任何缺失表/列、不改旧数据、版本保持 5 |
| 14 | dataVersionZeroOrNegativeIsRejectedWithoutBackfill | version=0、再改 -3：异常含具体版本号与 `非法`；v2/v3 表不存在或为空、skin 无 properties、旧数据不变 |
| 15 | freshAndLegacyMigratedSchemasHaveIdenticalTablesColumnsIndexesAndForeignKeys | 新空库 bootstrap vs 1.8.0 基线迁移后：表/列集合、**列级元数据（类型/顺序/可空/默认/字符集/默认约束）**、索引签名、外键签名、CHECK 定义完全一致；逐项点名关键 PK/UNIQUE/索引/FK 及 ON DELETE/UPDATE CASCADE |
| 16 | directMigrateOnLegacyBaselineMatchesFreshBootstrapSchema | 不经 initializeTables 直调 `migrate(conn,false)`：内置 v2/v3/v4 DDL 建出的结构/索引/FK/列级元数据/CHECK 必须与新库一致，并校验回填数据（含 SQLite/SQL Server 多语句建表后的两条二级索引） |
| 17 | **新增** legacyBaselineWithoutRowsMigratesToLatestVersion | 1.8.0 基线零行数据 → v4 成功、9 表齐全、除 data_version 外全 0 行；二次 bootstrap 幂等 |
| 18 | **新增** initializeTablesCreatesOnlyMissingTablesAndLeavesExistingTablesUntouched | 已有 5 张 1.8.0 旧表（含 skin 无 properties）时直接调 public `initializeTables`：只补建缺失 4 张空表；旧表列/索引/FK/数据原样、不提前加列；重复调用 no-op；随后 bootstrap 仍能完成 v4 回填 |
| 19 | **新增** initializeTablesMidScriptFailureRollsBackWholeScriptAndCanBeRetried | 多语句建表脚本中途失败（SQLite 真实同名索引冲突；SQL Server/MySQL 连接代理让目标语句抛错）：该脚本整体回滚（login_throttle 表不残留）、此前脚本保留、autoCommit 恢复 true、不误报权限提示、异常保留底层原因；故障解除后重试补齐 9 表 |
| 20 | **新增** permissionDeniedDuringInitializationReportsManualMigrationHint | 代理注入三方言 DDL 权限错误码/消息：异常含“数据库表初始化失败 / 缺少 CREATE / ALTER / INDEX 等 DDL 权限 / SQL/migration/<dialect>/manual-upgrade.sql / 新空库请按 SQL/<dialect>/*.sql 手工建表 / data_version.version 置为 4 / 原始错误”；cause 为保留错误码的 SQLException；autoCommit 恢复、无半套表、重试成功 |
| 21 | **新增** permissionDeniedDuringV4MigrationReportsStepHintKeepsVersionAndReleasesLock | data_version=3 时对 ALTER 注入权限错误：异常含 `版本 4 / 皮肤属性列`、手工迁移脚本路径、`data_version.version 置为 4` 与根因；版本保持 3、无 properties 列、登录态标记值/旧数据不变；**原连接仍存活时另一会话可立即取到命名锁/BEGIN IMMEDIATE**（锁已释放）；故障解除后同一连接重试成功并回填 |
| 22 | **新增** lockHeldOnFreshDatabaseAbortsWithoutCreatingAnyTableAndSucceedsAfterRelease | 空库首启：命名锁或 SQLite BEGIN IMMEDIATE 被另一会话占用，1 秒超时抛错且等待 ≥500ms；三方言均断言库内 0 张用户表；释放锁后正常 bootstrap 到 4 且仅 data_version 1 行、其余空表 |
| 23 | **新增** concurrentFreshBootstrapSerializesOnLockWithoutDuplicatedDdl | 并发首启回归：第一实例持锁并在首个 CREATE TABLE 前被暂停；第二实例（1 秒超时）必须拿不到锁且不建任何表；放行后第一实例成功到 4（旧代码此处会 `Table 'account' already exists`）；第三实例普通 bootstrap 幂等 |
| 24 | **新增** recoversFromPartiallyCompletedV3BackfillWithoutRewritingExistingRows | 手工回填一半（偶数账号，带标记时间）+ 写守护触发器：bootstrap 只补插奇数行（last_login_time NULL、同批 updated_at 在时间窗内）；偶数行标记值原样、触发器未触发；v4 正常 |
| 25 | **新增** v3BackfillConflictingWithExistingLoginStateAbortsAndCanBeRepaired | 已有登录态两行与旧列冲突（非空 IP 不一致；account IP 为 NULL 但登录态残留非空 IP）→ 异常含 `版本 3 / 账号登录态表` 与 `account_login_state 回填校验失败`；全表快照逐列不变（冲突行不被覆盖、无半截回填、版本仍 2、v4 未执行）；修正冲突行后升级到 4，全部手工标记值保留 |
| 26 | **新增** rerunningStepsFromLoweredVersionOnMigratedSchemaIsIdempotentWithoutRewritingData | 已完成 v4 后把版本号改回 1，并对 account_login_state / skin 装 UPDATE/DELETE 写守护触发器：重放 v2/v3/v4 只校验并补版本到 4；除 data_version.version 外全表快照、结构、列级元数据不变，原 updated_at 时间窗不变 |
| 27 | **新增** playtimeTablesDefaultZeroAndRejectNegativeCounters | 新表语义：省略 playtime_ms/counted_ms 得 0 且非 NULL；server_id/last_heartbeat_at/ended_at 默认 NULL；负 playtime_ms / 负 counted_ms 插入被拒绝且不留行（SQLite/SQL Server CHECK；MySQL BIGINT UNSIGNED + 严格模式） |
| 28 | **新增（仅 SQLite）** sqliteMigrationFailsFastWhenAnotherConnectionHoldsWriteLock | 已迁移库改回 version=1、删 2 行登录态、置 1 行 skin.properties NULL；另一连接持 BEGIN IMMEDIATE：1 秒 busy_timeout 失败（实测 700–2800ms 区间，区别于驱动默认 3 秒），异常 `数据库结构迁移失败 [获取 SQLite 写锁...` 且保留 cause；版本/数据/结构完全不变；释放锁后只补回被删 2 行（新时间戳在第二次窗口）、既有行保持原时间戳、皮肤回填正确 |
| 29 | **新增（仅 SQLite）** sqliteHikariSingleConnectionPoolBootstrapsAndRecoversAfterFailedMigration | 对应 `DataBaseConfig` 的 Hikari `maxPoolSize=1` + `connectionInitSql=PRAGMA foreign_keys=ON`：经池完成 1.8.0 → v4 回填（校验 foreign_keys=1）；制造 v3 冲突 + 版本 2 + skin 待回填 → 池内连接 bootstrap 抛 `版本 3 / account_login_state 回填校验失败`，SQLite 事务回滚（缺行未残留、冲突 IP 未被覆盖、v4 未执行）；直连修复后池内同一连接重试成功：仅补插缺失行、回填皮肤、既有登录态 updated_at 保持首次窗口 |

## 6. 未验证项 / 已知限制

1. 仅在 MySQL 9.1.0、SQL Server 2022 RTM-GDR 16.0.1230.4（Express）、SQLite 3.51.2（sqlite-jdbc 3.51.2.0）实测；MySQL 8.0/8.4、其它 SQL Server 版本、旧 SQLite 未验证。
2. MySQL 的 `data_version` 按设计仅主键、无 `CHECK (id=1)`（最新 `SQL/mysql/data_version.sql` 与内置 DDL 一致，注释称“只允许一行”）；MySQL 用例只验证 id=1 主键冲突被拒；id=2 额外行不会被 MySQL schema 拒绝（生产库需靠应用只读写 id=1）。SQLite/SQL Server 的 CHECK(id=1) 有真实拒绝用例。
3. SQLite 的内联 CHECK 约束无独立 catalog 可读，`checkConstraints` 对 SQLite 返回空；其语义由运行时用例覆盖（data_version id=2、负 playtime_ms/counted_ms 被拒）。MySQL 负值拒绝依赖 `BIGINT UNSIGNED` + 默认 `STRICT_TRANS_TABLES`（本机默认，实测通过）；非严格模式未测。
4. MySQL/SQL Server/SQLite 的权限错误提示用例是通过 JDBC 连接代理注入各数据方言对应的错误码/消息验证**错误分支与文案**，未创建真实受限权限账号做最小授权实测；初始化中途失败的 SQL Server/MySQL 分支同样用代理注入，SQLite 分支为真实索引重名。
5. 并发首启回归用单进程线程 + 真实 JDBC 连接 + 暂停代理固定交错（验证锁顺序与无重复 DDL）；未做多进程/多实例 OS 级压力并发、长时间争用或网络分区测试。
6. Hikari 仅覆盖 SQLite 的 `maxPoolSize=1` 场景（与 `DataBaseConfig` 对 SQLite 的配置一致）；MySQL/SQL Server 的连接池行为、真实应用全流程启动（Solon/DataBaseConfig/Vault/邮件等）未做端到端验证。DataSource 迁移测试默认仍用 `SimpleDataSource`（每次 DriverManager 直连，不经连接池）。
7. 列级元数据/CHECK 对比只在同一方言内比较“最新 DDL 新建 vs 迁移后/内置 DDL 直调迁移”的一致性，不做跨方言类型等价映射；不比较注释、索引排序规则/存储参数、SQLite 原始 DDL 文本。
8. SQLite 外键在裸 JDBC 连接默认关闭；除 Hikari 用例断言 `PRAGMA foreign_keys=1` 外，未系统性做 SQLite 级联删除/外键违反运行时测试。
9. 初始化“脚本中途失败整体回滚”的真实故障只在 SQLite 上构造成立（SQLite 索引名库级唯一，真实同名索引令 login_throttle 脚本第 2 条语句失败）；SQL Server 索引名按表作用域、MySQL 建表脚本均为单语句（无多语句可中途失败），这两方言的同类用例用连接代理注入失败。`skin.properties` 已有非 NULL 值不被覆盖、从 NULL 回填、以及 `account.properties` 为空串的边界均已覆盖（见 §4、§5）。
10. 外部库类在未设置环境变量时全部记为 Skipped（非失败）；本次实测为仅回环本机测试实例临时库，未触及生产/远端。

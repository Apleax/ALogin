# ALogin 数据库手工迁移脚本（1.8.0 基线 → 结构版本 4）

当应用数据库账号缺少 DDL 权限、启动时无法自动建表/迁移，`DatabaseSchemaManager` 会报错并提示：

> 请让 DBA 执行 `SQL/migration/<dialect>/manual-upgrade.sql` 手工迁移（新空库请按 `SQL/<dialect>/*.sql` 手工建表），并把 `data_version.version` 置为 4 后重启。

本目录就是这条提示指向的手工迁移脚本集合（`<dialect>` 为 `mysql` / `sqlserver` / `sqlite`，与 `SQL/<dialect>/` 目录名一致）：

| 方言 | 脚本 | 执行后达到的版本 |
|---|---|---|
| MySQL | [mysql/manual-upgrade.sql](mysql/manual-upgrade.sql) | `data_version(id=1).version = 4` |
| SQL Server | [sqlserver/manual-upgrade.sql](sqlserver/manual-upgrade.sql) | `data_version(id=1).version = 4` |
| SQLite | [sqlite/manual-upgrade.sql](sqlite/manual-upgrade.sql) | `data_version(id=1).version = 4`（**仅可成功执行一次**，见下文） |

> 版本 `4` 是当前程序 `DatabaseSchemaManager.LATEST_SCHEMA_VERSION` 的值，与 `SQL/migration/<dialect>/` 在 classpath 中的位置（源码 `core/src/main/resources/SQL/migration/`）一并由自动迁移提示约定。脚本末尾会把 `data_version` 写成 `(1, 4)`，**执行成功后不需要再手工改版本号**；也不要把它改成其他值。

---

## 1. 适用前提

**只适用于已有 1.8.0 基线表的老库**，即同时满足：

- 已存在 1.8.0 基线的 5 张表：`account`、`skin`、`skin_library`、`user_config`、`login_throttle`；
- `account` 已有 `pepper_version`、`properties`、`last_login_ip`、`avatar` 等列；`skin` 已有 `avatar` 列，但**没有** `properties` 列；
- 还没有（或只有其中一部分）：`data_version`、`player_playtime`、`playtime_session`、`account_login_state`；
- 这是 1.8.0 基线（v1）结构，或自动迁移只做了一半的同一基线结构（例如版本已写到 2/3、部分新表已建好但随后因权限失败）。MySQL / SQL Server 脚本可重复执行，能从这种半完成状态继续补齐。

**不要用于新空库。** 新空库请直接按 `SQL/<dialect>/*.sql` 执行最新完整建表脚本（MySQL / SQL Server / SQLite 各 9 个文件），得到的就是最新结构；空库不在本脚本的设计输入内（SQL Server 会因 `player_playtime` 的外键找不到 `account` 报错误 1767 并回滚，SQLite 会在 `ALTER TABLE skin` 报 `no such table: skin` 并回滚；MySQL 会因外键找不到 `account` 报错误 1824 停在半路，已隐式提交的 `data_version` 空表会留下，应清理后按 `SQL/mysql/*.sql` 重来）。

更早的库（1.8.0 之前，缺少 `login_throttle`、`account.pepper_version` 或 `skin.avatar` 等）请先按 1.8.0 的升级说明补齐到 1.8.0 基线，再执行本脚本。

脚本**不会**：创建/修复 1.8.0 基线表；删除或修改 `account` 的旧列；改动 `skin_library`、`user_config`、`login_throttle` 的数据；导入 Plan 存量游玩时长（`player_playtime` 建成空表，由后续业务/维护脚本写入）；执行 v5 删列（见第 8 节）。

---

## 2. 操作前：先备份、先停服

1. **先备份**目标库（并验证备份可还原）。
   - MySQL：`mysqldump --single-transaction --routines --triggers --events <库名> > backup_before_v4.sql`（或物理备份/云快照）。
   - SQL Server：`BACKUP DATABASE [<库名>] TO DISK = N'<备份路径>.bak' WITH COPY_ONLY, CHECKSUM, INIT;`（或现有备份体系）。
   - SQLite：停掉应用后直接复制 `.db` 文件（若存在 `-wal`/`-shm` 一起保留，或使用 `VACUUM INTO '<备份文件>'` / `.backup`）。
2. **停掉 ALogin（所有实例）**，或在维护窗口内执行，确保没有其他实例正在启动/自动迁移，也没有业务写入。
   - 自动迁移在 MySQL / SQL Server 上会取命名锁 `alogin_schema_migration`，手工脚本**不取**这把锁；SQLite 的脚本自身用 `BEGIN IMMEDIATE` 取写锁，但仍建议先停应用。
3. 用具备 DDL 权限的 DBA 账号连接**目标数据库**执行对应方言的脚本（见第 4、6 节）。
4. 执行后按第 5 节核对，再启动 ALogin 重启服务。此时 `data_version.version = 4 = LATEST_SCHEMA_VERSION`，自动迁移会直接跳过，应用账号无需 DDL 权限也能正常启动。

---

## 3. 脚本做了什么，与自动迁移的对应关系

自动迁移路径（`core/src/main/java/xyz/apleax/ALogin/SQL/Migrate/DatabaseSchemaManager.java`）：

1. `initializeTables`：对不存在的表执行 `SQL/<dialect>/<table>.sql`（已存在的表不执行任何 DDL）；
2. `migrate`：确保 `data_version` 存在 → 老库没有版本行时初始化为 `1`（新库直接写 `LATEST`）→ 按版本依次执行 `migrateV2` → `migrateV3` → `migrateV4`，每完成一步写一次 `data_version.version`；
3. 任一步失败：版本停留在上一步，抛错并带出本文开头的手工迁移提示。

手工脚本把老库要做的 v2 → v3 → v4 一次性做完，**DDL 与回填 SQL 的语义与自动迁移一致**，最后直接把版本写成 4（不经过 1→2→3 的中间写入）：

| 结构版本 | 自动迁移步骤 | 手工脚本对应内容 | 幂等性保证（MySQL / SQL Server） |
|---|---|---|---|
| 1（基线） | `ensureDataVersionTable`；老库写 `version=1` | 第 0 步：`CREATE TABLE IF NOT EXISTS data_version`（SQL Server：`IF OBJECT_ID(...) IS NULL BEGIN CREATE TABLE ... END`） | 表已存在则跳过；版本号由脚本末尾 upsert 为 4 |
| 2 | `migrateV2`：创建 `player_playtime`、`playtime_session`（含主键、唯一键、索引、外键） | 第 1 步：同样的两段 `CREATE TABLE`，SQL Server 另建 `ix_playtime_session_account_time`、`ix_playtime_session_uuid_time`，SQLite 用 `CREATE INDEX IF NOT EXISTS` | `IF NOT EXISTS` / `IF OBJECT_ID(...) IS NULL`；SQL Server 索引按 `sys.indexes` 判断是否已存在 |
| 3 | `migrateV3`：创建 `account_login_state`；若存在缺失行/不一致则 `backfillLoginState` 并校验 | 第 2 步：建 `account_login_state`；回填：`account` 全量一账号一行，`last_login_ip = NULLIF(account.last_login_ip, '')`，`last_login_time = NULL`，`updated_at = 当前 epoch 毫秒` | 建表 `IF NOT EXISTS`；回填 `INSERT IGNORE`（MySQL）/ `INSERT ... WHERE NOT EXISTS`（SQL Server）/ `INSERT OR IGNORE`（SQLite）：已有登录态行不重复插入、不覆盖 |
| 4 | `migrateV4`：给 `skin` 加 `properties` 列；若存在未回填行则 `backfillSkinPropertiesSql` 并校验 | 第 3 步：列不存在才 `ALTER TABLE skin ADD ... properties`（列定义与自动迁移逐字一致）；第 4 步：只回填 `skin.properties IS NULL AND account.properties IS NOT NULL` 的行（按 `account.mc_uuid = skin.mc_uuid` 关联） | 加列前先查 `information_schema.COLUMNS` / `COL_LENGTH`；回填只填 NULL 行，已有非 NULL 值不覆盖 |
| 5（后续） | 无（不在当前代码中） | 无 | 见第 8 节：删 `account.last_login_ip` / `properties` / `avatar` 不随本脚本、也不随启动执行 |

回填口径的细节（与 `DatabaseSchemaManager` 一致）：

- **`account_login_state.last_login_ip`**：`NULLIF(account.last_login_ip, '')`。即 IPv4（如 `203.0.113.5`）、IPv6（如 `2001:db8::1`）等非空字符串原样复制；SQL `NULL` 保持 `NULL`；空字符串 `''` 归一为 `NULL`。
- **`account_login_state.last_login_time`**：未知，统一写 `NULL`（列可空，代码后续登录时再写）。
- **`account_login_state.updated_at`**：执行回填时刻的 UTC epoch 毫秒（MySQL `UNIX_TIMESTAMP() * 1000`；SQL Server `DATEDIFF_BIG(MILLISECOND, '1970-01-01T00:00:00', SYSUTCDATETIME())`；SQLite `CAST((julianday('now') - 2440587.5) * 86400000 AS INTEGER)`）。
- **账号范围**：`account` 表的全部账号各一行，不筛掉无皮肤/从未登录的账号；新表建有指向 `account(account)` 的外键（`ON DELETE CASCADE ON UPDATE CASCADE`）。
- **`skin.properties`**：仅当 `skin.properties IS NULL` 且同 `mc_uuid` 的 `account.properties IS NOT NULL` 时，把 `account.properties` 的值复制过来。`account.properties IS NULL` 时 `skin.properties` 保持 `NULL`；`account.properties` 为空字符串 `''` 时它仍是「非 NULL」，按原值复制为空字符串。已经有非 NULL 值的 `skin.properties` 行永远不被覆盖（重复执行也一样）。
- **`account` 旧列**：`last_login_ip`、`properties`、`avatar` 全部保留不动，回填只读 `account`，不修改它；`skin` 只新增 `properties` 列并回填该列，`skin` 原有列（`id`、`mc_uuid`、`skin_uuid`、`skin_img`、`avatar`）不动；`skin_library`、`user_config`、`login_throttle` 完全不碰。
- **`data_version`**：始终只有 `id = 1` 一行（MySQL 为 `PRIMARY KEY (id)`；SQLite 为 `pk_data_version` + `CHECK (id = 1)`；SQL Server 为 `pk_data_version` + `ck_data_version_single_row CHECK (id = 1)`）；不存在则插入 `(1, 4)`，存在则更新 `version = 4`。

> 说明：脚本写入 4 即代表 v2、v3、v4 三步的**结构都已创建、回填都已执行完毕**。如果只截取脚本的一部分执行，不要提前把版本写成 4；建议整份执行。

> 与自动迁移的校验差异：自动 `migrateV3` 会校验已有 `account_login_state` 行的 `last_login_ip` 也与 `account.last_login_ip` 一致，不一致会抛错中止；手工脚本的 `INSERT IGNORE` / `INSERT ... WHERE NOT EXISTS` / `INSERT OR IGNORE` 只补缺失账号，**不修改已有登录态行**。自动迁移中断留下的半完成状态里，已有行要么尚未回填、要么已通过 v3 校验，不会触发该差异；若是其他来源的半完成库，请先用第 5.3 节对账，确认已有行可信（必要时人工清理异常行）后再执行。

---

## 4. 三种数据库的执行方式

### 4.1 MySQL

- 适用版本：MySQL 8.0 及以上（DDL 使用 `utf8mb4_0900_ai_ci`，与 1.8.0 基线一致）；本轮实测 **MySQL 9.1.0**。
- 脚本特性：纯 SQL，无存储过程、不需要 `DELIMITER`。加列用 `information_schema.COLUMNS` + `PREPARE/EXECUTE/DEALLOCATE` 动态 SQL（列已存在时执行空操作 `DO 0`）。

```bash
# 在具备 DDL 权限的账号配置文件下执行；<数据库名> 建议放在命令行末尾作为默认库（脚本用 DATABASE() 判断当前库）
mysql --defaults-extra-file=/path/to/dba.cnf --default-character-set=utf8mb4 <数据库名> < manual-upgrade.sql
```

或先进入客户端再执行（必须先用 `USE` 选库，否则 `DATABASE()` 为 `NULL`，`ALTER TABLE skin` 会报未选库）：

```sql
USE `<数据库名>`;
SOURCE /绝对路径/SQL/migration/mysql/manual-upgrade.sql;
```

注意：

- **不要加 `--force`**，让错误立即中止；脚本按 `mysql` 客户端默认「遇错停止」设计。
- 脚本文件为 UTF-8（无 BOM），客户端用 `--default-character-set=utf8mb4` 读取（列注释含中文）。
- MySQL 的 DDL 会隐式提交，**无法把整个脚本包在一个事务里**：若中途失败（如权限不足、磁盘满、连接被 kill），失败前已成功的 `CREATE TABLE` / `ALTER TABLE` 会保留。排除原因后**直接重跑整份脚本**即可（脚本幂等，见第 7 节）；回填与版本号更新在脚本末尾的同一个 `START TRANSACTION … COMMIT` 内。
- 第 3 步动态 SQL 的注释文案与原列定义一致；实测重复执行时动态 SQL 分支执行 `DO 0` 成功且无输出。

### 4.2 SQL Server

- 适用版本：SQL Server 2016 及以上（`DATEDIFF_BIG` 为 2016 引入；`THROW` 需要 2012+，`SYSUTCDATETIME()` 更早即可用）；本轮实测 **SQL Server 2022（16.0.1230.4，Express Edition，64-bit）**。
- 脚本特性：整个文件是**一个 T-SQL 批次，不含 `GO`**；`SET NOCOUNT ON; SET XACT_ABORT ON;` + `BEGIN TRY … BEGIN TRANSACTION … COMMIT … END TRY BEGIN CATCH ROLLBACK; THROW; END CATCH`。对象名不加 schema 前缀，按调用方默认 schema 解析（`sa`/`dbo` 即 `dbo`，与自动迁移用 `OBJECT_ID(?, N'U')` 的假设一致）。

```bat
sqlcmd -S <服务器> -U <DBA账号> -d <数据库名> -f 65001 -b -i manual-upgrade.sql
```

- `-f 65001`：按 UTF-8 读取脚本（注释与报错文案含中文）。
- `-b`：出错返回非零退出码并终止（脚本本身只有一批，失败即回滚）。
- 也可以用 SSMS / Azure Data Studio 打开后选中目标库，整份执行；或任何能执行 T-SQL 批次的工具。
- **JDBC 执行注意（mssql-jdbc 13.2.1.jre11 实测）**：整份脚本要作为**一个批次**交给 `Statement.execute(script)`，并且调用方必须循环 `getMoreResults()` 把这一批的所有结果消费完。Microsoft JDBC 对多响应批次是流式读取的：只调用一次 `execute()` 而不消费后续结果时，后续语句或 `CATCH … THROW` 抛出的错误可能在 `execute()` 处不抛出（实测：空库与注入触发器失败两种场景，裸 `execute()` 均未当场抛异常，但服务器已回滚且目录无残留）；补上结果循环后分别收到 `SQLServerException`（错误 1767：外键引用了无效表 `account`；错误 50000：注入的触发器失败）。正确用法：
  ```java
  try (Statement st = conn.createStatement()) {
      boolean hasResultSet = st.execute(script); // 整份脚本，不拆分、不切批
      while (true) {
          if (hasResultSet) {
              try (ResultSet rs = st.getResultSet()) {
                  while (rs.next()) { /* 消费结果行 */ }
              }
          } else if (st.getUpdateCount() == -1) {
              break;
          }
          hasResultSet = st.getMoreResults();
      }
  }
  ```
- 脚本会在 `ALTER TABLE skin ADD properties` 之后回填 `skin.properties`。由于 SQL Server 先编译整个批次再执行，同一批次里直接写 `UPDATE … SET s.properties = …` 会报 `列名 'properties' 无效`（错误 207；独立探针实测：该批次编译失败、整批未执行，`properties` 列也不会被加上）。因此回填 UPDATE 通过 `EXEC sys.sp_executesql N'UPDATE …'` 在列已存在后编译执行；它仍在同一会话、同一事务内，失败同样被外层 `TRY/CATCH` 回滚。`sp_executesql` 的 EXECUTE 权限默认授予 `public`。
- 幂等：重复执行时建表/加列/建索引均先查系统目录，已存在则跳过；回填只插缺失行、只填 NULL；版本走 `IF EXISTS UPDATE ELSE INSERT`。实测第二次执行成功且返回 OK。

### 4.3 SQLite

- 适用版本：SQLite 3.24 及以上（末尾 UPSERT 需要）；本轮通过 **sqlite-jdbc 3.51.2.0**（驱动内置 SQLite 3.51.2）逐条执行实测；未使用 `sqlite3.exe`（测试机未安装）。
- **⚠ 仅允许成功执行一次！** SQLite 不支持 `ALTER TABLE … ADD COLUMN IF NOT EXISTS`，纯 SQL 也无法按条件分支决定是否执行 DDL，所以第 3 步 `ALTER TABLE skin ADD COLUMN properties TEXT NULL;` 不能写成「列已存在则跳过」。详见第 7 节「SQLite 重复执行」。

执行方式（先停掉 ALogin，再备份 `.db` 文件）：

```bash
sqlite3 -bail ALogin.db < manual-upgrade.sql
```

或用 `sqlite3 ALogin.db` 进入交互后：

```sql
.bail on
.read /绝对路径/SQL/migration/sqlite/manual-upgrade.sql
```

也可以用任意 SQLite 客户端（DB Browser for SQLite 等）打开目标库执行整个脚本；关键是要**遇错即停并回滚**（`sqlite3` 必须带 `-bail` 或先 `.bail on`）。

脚本结构：

1. `BEGIN IMMEDIATE;`（取写锁；SQLite 的 DDL 也在事务内，整个脚本原子执行）；
2. `CREATE TABLE IF NOT EXISTS`：`data_version`、`player_playtime`、`playtime_session`、`account_login_state`；
3. `CREATE INDEX IF NOT EXISTS`：`ix_playtime_session_account_time`、`ix_playtime_session_uuid_time`；
4. `ALTER TABLE skin ADD COLUMN properties TEXT NULL;`（**仅一次**）；
5. `INSERT OR IGNORE` 回填 `account_login_state`；`UPDATE` 回填 `skin.properties`；
6. `INSERT INTO data_version … ON CONFLICT(id) DO UPDATE` 写 `(1, 4)`；`COMMIT;`。

若成功后再执行一次：第 8 条语句（`ALTER TABLE skin …`）报 `duplicate column name: properties`。回滚后库保持执行前状态——正常已升级库即 `data_version` 仍为 `(1, 4)`、数据与结构不变；本轮通过 sqlite-jdbc 3.51.2.0 实测了「显式 `ROLLBACK`」与「直接关闭连接（未提交事务自动回滚）」两种方式都保持状态不变；`sqlite3 -bail` 命令行本机未安装，未直接运行，但 SQLite 关闭连接会回滚未提交事务。不要用 `sqlite3` 默认的不遇错退出模式去跑第二遍。若首次执行中途失败：整个事务回滚，库仍是执行前的基线状态（本轮用触发器在第 10 条 `UPDATE skin` 注入失败实测：4 张新表、`properties` 列、回填数据、`schema_version` 全部回滚，仅剩基线 5 表；移除触发器后重跑 12 条语句成功）。排除原因（文件只读、磁盘满、被占用等）后重新执行完整脚本即可。

---

## 5. 执行后核对

以下 SQL 直接对迁移后的库执行。期望值里「账号数」「皮肤数」等是**你库里的实际数量**，不是固定数字（本轮用 40 个合成账号 / 30 张皮肤实测，仅作记录）。

### 5.1 版本号

```sql
-- MySQL / SQL Server / SQLite 通用
SELECT id, version FROM data_version;
-- 期望：恰好 1 行，id=1, version=4
SELECT COUNT(*) FROM data_version;
-- 期望：1
```

### 5.2 结构（表 / 列 / 索引是否存在）

- **MySQL**：
  ```sql
  SHOW TABLES;
  -- 期望包含：account, account_login_state, data_version, login_throttle,
  --           player_playtime, playtime_session, skin, skin_library, user_config
  SHOW COLUMNS FROM skin LIKE 'properties';
  -- 期望：Type=varchar(2000), Null=YES, Default=NULL, Key=''；列注释为“当前皮肤 textures 的 value/signature（原 account.properties）”，位置在 avatar 之后
  SHOW INDEX FROM player_playtime;      -- PRIMARY(account)、uk_player_playtime_uuid(mc_uuid)
  SHOW INDEX FROM playtime_session;     -- PRIMARY(session_id)、idx_playtime_session_account_time(account,started_at)、idx_playtime_session_uuid_time(mc_uuid,started_at)
  SHOW INDEX FROM account_login_state;  -- PRIMARY(account)
  SHOW CREATE TABLE skin\G               -- 可见 properties 列及原有约束/索引
  ```
- **SQL Server**：
  ```sql
  SELECT s.name AS sch, t.name FROM sys.tables t JOIN sys.schemas s ON s.schema_id = t.schema_id ORDER BY t.name;
  -- 期望 9 张表，与上面的表名一致（默认在 dbo）
  SELECT COL_LENGTH(N'skin', N'properties') AS properties_bytes;  -- 期望 4000（NVARCHAR(2000)）
  SELECT name, is_nullable FROM sys.columns WHERE object_id = OBJECT_ID(N'skin') ORDER BY column_id;
  -- 期望最后一列为 properties，is_nullable=1
  SELECT i.name AS idx, i.is_unique, i.is_primary_key, i.is_unique_constraint
    FROM sys.indexes i WHERE i.object_id = OBJECT_ID(N'playtime_session') AND i.name IS NOT NULL ORDER BY i.name;
  -- 期望：ix_playtime_session_account_time / ix_playtime_session_uuid_time（均非唯一）+ pk_playtime_session（主键）
  SELECT name, delete_referential_action_desc, update_referential_action_desc
    FROM sys.foreign_keys WHERE parent_object_id IN (OBJECT_ID(N'player_playtime'), OBJECT_ID(N'playtime_session'), OBJECT_ID(N'account_login_state'));
  -- 期望：fk_player_playtime_account / fk_playtime_session_account / fk_account_login_state_account，DELETEs/UPDATE 均为 CASCADE
  ```
- **SQLite**：
  ```sql
  SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name; -- 期望 9 张表
  PRAGMA table_info('skin');           -- 期望最后一列: properties | TEXT | notnull=0 | dflt=NULL
  PRAGMA index_list('playtime_session');   -- ix_playtime_session_account_time / ix_playtime_session_uuid_time（unique=0）+ 主键自动索引
  PRAGMA index_info('ix_playtime_session_account_time'); -- account, started_at
  PRAGMA foreign_key_list('player_playtime');   -- account -> account(account), ON UPDATE/DELETE CASCADE
  PRAGMA foreign_key_list('playtime_session');
  PRAGMA foreign_key_list('account_login_state');
  PRAGMA integrity_check;              -- 期望 ok
  PRAGMA foreign_key_check;            -- 期望空结果
  ```

### 5.3 回填核对

> 以下回填对账查询以「首次从 1.8.0 基线迁移完成、新版本应用尚未写入」为前提。新代码只写 `account_login_state` / `skin.properties`，旧的 `account.last_login_ip` / `account.properties` 不再更新；投入运行后与旧列不一致属于正常，详见本节末说明。

`account_login_state`（除特别注明外为 MySQL / SQLite 通用写法；SQL Server 语义相同，字符串字面量可加 `N` 前缀）：

```sql
SELECT (SELECT COUNT(*) FROM account) AS accounts,
       (SELECT COUNT(*) FROM account_login_state) AS states;          -- 两者应相等
SELECT COUNT(*) FROM account a
  LEFT JOIN account_login_state s ON s.account = a.account
 WHERE s.account IS NULL;                                              -- 期望 0（无缺失账号）
-- SQL Server / SQLite 写法（两边 NULL/空串归一后逐项比较）：
SELECT COUNT(*) FROM account a
  JOIN account_login_state s ON s.account = a.account
 WHERE (s.last_login_ip IS NULL AND NULLIF(a.last_login_ip, '') IS NOT NULL)
    OR (s.last_login_ip IS NOT NULL AND NULLIF(a.last_login_ip, '') IS NULL)
    OR (s.last_login_ip IS NOT NULL AND NULLIF(a.last_login_ip, '') IS NOT NULL
        AND s.last_login_ip <> NULLIF(a.last_login_ip, ''));            -- 期望 0
-- 仅 MySQL 的等价简写（<=> 是 MySQL 专有运算符，SQL Server / SQLite 不支持）：
SELECT COUNT(*) FROM account a
  JOIN account_login_state s ON s.account = a.account
 WHERE NOT (s.last_login_ip <=> NULLIF(a.last_login_ip, ''));         -- 期望 0
SELECT COUNT(*) FROM account_login_state WHERE last_login_time IS NOT NULL; -- 首次迁移后期望 0（未知写 NULL；已有登录态行可能保留原值）
SELECT MIN(updated_at), MAX(updated_at) FROM account_login_state;      -- 期望落在执行脚本前后的 epoch 毫秒时间窗内（MySQL 为 UNIX_TIMESTAMP()*1000，精确到秒）
```

`skin.properties`：

```sql
SELECT COUNT(*) FROM skin s JOIN account a ON a.mc_uuid = s.mc_uuid
 WHERE s.properties IS NULL AND a.properties IS NOT NULL;               -- 期望 0（没有漏回填）
SELECT COUNT(*) FROM skin s JOIN account a ON a.mc_uuid = s.mc_uuid
 WHERE s.properties IS NOT NULL AND a.properties IS NULL;               -- 首次执行后期望 0（没有凭空写入）
SELECT s.id, s.properties, a.properties FROM skin s JOIN account a ON a.mc_uuid = s.mc_uuid
 WHERE s.properties IS NOT NULL AND s.properties <> a.properties;       -- 首次执行后期望 0 行
SELECT COUNT(*) FILTER (WHERE properties IS NOT NULL) AS with_props, COUNT(*) AS total FROM skin; -- SQLite
SELECT SUM(properties IS NOT NULL) AS with_props, COUNT(*) AS total FROM skin;                     -- MySQL（未回填的 account.properties 为 NULL 的行保持 NULL）
```

> 以上查询只在首次迁移完成、应用尚未写入时全部成立。脚本对已有数据只补缺失、只填 NULL：重复执行（MySQL / SQL Server）不会覆盖已有登录态行，也不会覆盖已有非 NULL 的 `skin.properties`。应用开始写入后，`account_login_state.last_login_ip` / `last_login_time` / `updated_at` 与旧 `account.last_login_ip` 不一致、`last_login_time` 非 NULL，或 `skin.properties <> account.properties`（旧列已停止更新）都可能正常出现；不要据此强行对齐或重复刷数。

另外可选核对「旧表未被动过」：

```sql
SELECT COUNT(*) FROM account;                 -- 迁移前后行数相同
SELECT COUNT(*) FROM skin;                    -- 迁移前后行数相同
SELECT account, last_login_ip, properties FROM account WHERE account = '<抽样账号>'; -- 原值仍在
```

---

## 6. 权限要求

手工脚本是给**有 DDL 权限的 DBA 账号**执行的；应用账号继续只拿日常 DML 权限即可。脚本实际执行的操作决定所需权限：

| 方言 | 所需权限（按脚本实际语句归纳） |
|---|---|
| MySQL | 目标库上：`CREATE`（新建 4 张表；索引都写在 `CREATE TABLE` 内随表创建，本脚本没有独立的 `CREATE INDEX` / `ALTER TABLE ... ADD INDEX`，因此不需要 `INDEX` 权限）、`ALTER`（给 `skin` 加列；动态 SQL 的 `ALTER TABLE` 同样需要）、`SELECT`、`INSERT`、`UPDATE`（回填 `skin.properties`、`data_version` upsert）；创建指向 `account` 的外键还需要父表上的 `REFERENCES` 权限。通常直接授予目标库的 `ALL PRIVILEGES`（或 `CREATE, ALTER, SELECT, INSERT, UPDATE, REFERENCES`）即可；不需要 `DROP`、`CREATE USER` 等全局权限。`PREPARE/EXECUTE/DEALLOCATE` 是会话级 SQL 语句，不额外需要 `EXECUTE` 动态权限。 |
| SQL Server | 目标库权限：`CREATE TABLE`（新建 4 张表；在目标 schema 建对象还需该 schema 的 `ALTER` 或 `db_ddladmin`）、对 `skin` 等表的 `ALTER`（加列；建索引同样要求对表有 `ALTER` 或属 `db_ddladmin`，SQL Server 没有名为 `CREATE INDEX` 的内建权限，`sys.fn_builtin_permissions` 实测无此项）、`SELECT`、`INSERT`、`UPDATE`、`REFERENCES`（外键）；`EXECUTE` 权限使用默认授予 `public` 的 `sys.sp_executesql`。实际上由 `sa`/`sysadmin` 或 `db_owner` 执行即可（脚本创建的 9 个对象及约束都落在执行者的默认 schema）。 |
| SQLite | 没有数据库账号概念：需要操作系统层对目标 `.db` 文件及所在目录有写权限（事务回滚日志/WAL 需要目录可写），且执行时没有其他进程正在写库（`BEGIN IMMEDIATE` 会立即取写锁；遇到其他写者时 SQLite 默认直接报 `SQLITE_BUSY`，`sqlite3` CLI 默认不等待；读连接在回滚日志模式下可与写事务并存，但仍应先停应用）。 |

> 上述权限清单由脚本语句与 SQL Server `sys.fn_builtin_permissions` 目录查询归纳，本轮未单独用「受限权限账号」做最小授权实测（未验证最小权限组合）。MySQL 侧常见的情况是：应用账号连 `CREATE/ALTER` 都没有，正是需要 DBA 代为执行本脚本的场景。

---

## 7. 重复执行与部分失败的注意

| 方言 | 成功后再执行一遍 | 中途失败（权限不足、磁盘满、被中断等） |
|---|---|---|
| MySQL | **可重复执行**：`rc=0`，无错误输出；已存在的表/列跳过（动态 SQL 走 `DO 0`），登录态不重复插、已有的登录态行与已有的非 NULL `skin.properties` 不被覆盖，缺失的登录态行会补插，`data_version` 仍为单行 `(1, 4)`。 | DDL 隐式提交，失败前已执行的 `CREATE/ALTER` **会保留**；回填与版本号在末尾同一事务里，不会留下半截回填。排除原因后**直接整份重跑**即可，重复执行安全。 |
| SQL Server | **可重复执行**：`rc=0`，无错误输出；`OBJECT_ID`/`COL_LENGTH`/`sys.indexes` 先判断，索引/约束不会重复创建；回填与版本更新语义同 MySQL（不重复、不覆盖，缺失补插）。 | 整份脚本在一个事务内，`XACT_ABORT ON` + `TRY/CATCH` 任何错误都会 `ROLLBACK` 本次执行的全部 DDL 与 DML；排除原因后整份重跑即可。实测在不支持的空库上执行失败后目录里 0 张表残留。 |
| SQLite | **不可重复执行**：第二遍会在第 8 条 `ALTER TABLE skin ADD COLUMN properties TEXT NULL` 报 `duplicate column name: properties`。按推荐方式（`-bail` / 遇错回滚）退出后库保持执行前状态——正常已升级库即 `data_version` 仍为 `(1, 4)`、数据与结构完全不变（本轮用 sqlite-jdbc 实测显式 `ROLLBACK` 与直接关闭连接两种方式）。**已经成功后不要再执行；若误执行，看到该报错即可，不要继续手工 `COMMIT`。** | 整份脚本在 `BEGIN IMMEDIATE … COMMIT` 一个事务里（SQLite 的 DDL 可回滚）：任何一步失败并回滚后，库仍是执行前状态；排除原因后重新执行**完整**脚本即可成功一次（本轮用触发器在第 10 条注入失败实测回滚到基线，随后重跑成功）。若所用客户端遇错后不停止而是继续执行后续语句，可能提交部分改动——请使用 `-bail`（或 `.bail on`）或遇错即回滚的客户端。 |

补充：

- **执行前停应用/确保单实例执行**：脚本没有内置等待重试或跨实例互斥重试（SQLite 的 `BEGIN IMMEDIATE` 自身带写锁互斥）；多实例并发执行同一脚本或与应用自动迁移同时进行，可能产生锁等待或竞争。
- **同名但结构错误的已有表不在自动修复范围**：脚本只按存在性跳过建表/加列（`IF NOT EXISTS` / `OBJECT_ID` / `COL_LENGTH`），不会校验或重建一个同名却缺列、缺约束的旧表；自动迁移 v2/v3 至少会校验列。请确认半完成状态里的新表确实由自动迁移或最新 DDL 创建（本轮验证的半完成状态：MySQL 失败后留下的 4 张新表 + `properties` 列与最新 DDL 一致）。
- **SQL Server 的 JDBC 注意（本轮实测纠正）**：本地 `sqlcmd.exe` 无法启动（环境问题），本轮用 `mssql-jdbc 13.2.1.jre11` 把整份脚本作为单个 T-SQL 批次执行。Microsoft JDBC 对多响应批次按需读取：只调用 `Statement.execute(脚本)` 而不消费后续结果时，后面的语句或 `CATCH … THROW` 抛出的错误不会在 `execute()` 处抛出（本轮实测：空库与触发器注入失败两种场景，裸 `execute()` 均未当场抛异常，但服务器已回滚全部改动）；按第 4.2 节的循环处理到 `getUpdateCount() == -1` 后，同一脚本分别收到 `SQLServerException`（错误 1767：外键引用了无效表 `account`；错误 50000：注入的触发器失败），正常路径则无异常。使用其他工具时也请确认它会显示批次错误并以非零状态退出（如 `sqlcmd -b` / SSMS）。
- **MySQL 探针**：通过 `mysql` 命令行客户端以 stdin 方式执行整份脚本（`--default-character-set=utf8mb4`），不是 JDBC。成功时 `rc=0` 且无输出；失败时 `rc=1` 且错误写到 stderr（实测空库错误 1824、注入失败错误 1644）。

---

## 8. 不包含 v5：删除 `account` 旧列是后续单独维护动作

- 方案中规划的 **v5**（删除 `account.last_login_ip`、`account.properties`、`account.avatar` 并同步收紧 `account.sql`）**不在本脚本范围内**，当前 `DatabaseSchemaManager.LATEST_SCHEMA_VERSION` 也是 4，没有实现 v5 迁移步骤，**不会随启动自动执行**，本目录也没有 v5 的脚本。
- 本脚本执行后，`account.last_login_ip`、`account.properties`、`account.avatar` 仍然存在且保留原值（迁移只读它们）。**保留旧列不代表可以直接回滚旧 jar**：新代码已不再写 `account.last_login_ip`/`account.properties`（改读 `account_login_state`/`skin.properties`），旧 jar 回连后读到的还是升级前的旧值，且会继续只写旧列导致新旧列分叉；新旧版本实例混跑同样会分叉。需要回退时，应先停写，按升级前备份恢复整库，或按新表把升级后数据回补到旧列并确认无新写入后再切回旧版本（不能用旧 jar 直接回连后继续运行）。
- `DROP COLUMN` 是破坏性、不可逆的结构变更：后续必须单独排期，**先完整备份并验证可恢复**，确认新代码已上线稳定且已不再需要旧列后，再用独立的维护脚本/人工执行；并按方案约定同步更新 `SQL/<dialect>/account.sql` 基线与版本规划。不要在本脚本执行后手动删这些列。
- `data_version.version` 保持 4，不要提前手工写成 5；若程序仍是 `LATEST_SCHEMA_VERSION = 4`，读到 `version > 4` 会拒绝启动。

---

## 9. 实测记录（2026-12-26 独立复核，合成数据）

> 本轮从全新隔离的 1.8.0 基线临时库/文件重新执行脚本并逐项断言，未沿用上一轮“已通过”的结论。**共 541 条断言全部通过：MySQL 222/222、SQL Server 153/153、SQLite 166/166**。临时库使用唯一随机名 `alogin_manual_it_v2_<8位hex>`（以及 `_ref` / `_empty` / `_fail` 后缀），SQLite 使用 `.tmp` 下唯一 `sqlite_<role>_<8位hex>.db`；结束时已全部 DROP / 删除（复查残留 0），未触碰任何既有库。数据库口令只从本机测试配置读入进程环境，不写入脚本、日志或本记录。

### 9.1 结果摘要

| 方言 / 服务版本 | 执行方式（实测） | 结果摘要 |
|---|---|---|
| **MySQL 9.1.0**（`mysql.exe Ver 9.1.0 for Win64`，`127.0.0.1:3306`） | 基线 = git `HEAD` 的 5 个原版文件（`account`、`skin`、`skin_library`、`user_config`、`login_throttle`，`git hash-object` 与 `HEAD` 一致）；`mysql --defaults-extra-file=<root 测试配置> --default-character-set=utf8mb4 <临时库> < manual-upgrade.sql`（stdin 整份执行） | 第 1 次 `rc=0`、stdout/stderr 为空：9 张表；`data_version` 单行 `(1,4)`；`account_login_state` 40 行 = 账号数，逐行 IP 归一 40/40 正确（IPv4 10、IPv6 10 原样；原始 SQL NULL 10、空串 10 均归一为 SQL NULL），`last_login_time` 全 NULL，`updated_at` 全在时间窗内且来自当前 `UNIX_TIMESTAMP()*1000`；`skin` 30 行中 24 行复制自 `account.properties`（含 1 个空串原样保留为 `''`，含中文、emoji、单引号/反斜杠的值逐字符一致）、6 行因 `account.properties IS NULL` 保持 NULL、无漏填/无凭空写入；5 张旧表全部行逐列与迁移前快照一致。与 `SQL/mysql/*.sql` 9 份最新 DDL 新建库对比：`SHOW CREATE TABLE` 9/9 文本完全一致，`information_schema` 列 72 / 索引行 32 / 外键行 6 完全一致；`skin.properties` 为 `varchar(2000) utf8mb4_0900_ai_ci NULL`、注释一致、在第 6 列（`avatar` 后）。第 2 次（先把 u001 登录态改为自定义 IP/时间/updated_at、删 u002 登录态、u003 IP 置 NULL、u007 空串皮肤属性保留、u008 已有非 NULL 皮肤属性改自定义值、u009 置 NULL、u010 在 account 为 NULL 时写自定义非 NULL、`data_version.version` 改 1）仍 `rc=0` 无输出：版本回到单行 `(1,4)`；已有自定义登录态/已有非 NULL `skin.properties` 未被覆盖，缺失的 u002 补插、u009 的 NULL 被回填、u007 空串保持，行数仍 40/30 无重复，结构与最新库仍 9/9 一致。第 3 次在失败后重跑见下。 |
| **SQL Server 2022 RTM-GDR 16.0.1230.4（Express Edition，64-bit）**（`127.0.0.1:1433`） | 基线 = `app/src/test/resources/schema/sqlserver/` 的 5 份 1.8.0 等价派生 DDL（`skin` 无 properties）；`mssql-jdbc-13.2.1.jre11.jar` 把整份脚本作为一个 T-SQL 批次 `Statement.execute(script)`，并按 README 4.2 的循环处理 `getMoreResults()` 直到 `getUpdateCount()==-1`。本地 `sqlcmd.exe` 不可用，未使用 | 第 1 次无异常：9 张表；`data_version` 单行 `(1,4)`；`account_login_state` 40 行，IP 逐行 40/40 正确（同为 IPv4 10 / IPv6 10 / NULL+空串归一 20），`last_login_time` 全 NULL，`updated_at` 全在窗口内（`DATEDIFF_BIG` 毫秒）；`skin` 30 行中 24 行复制（含空串及特殊字符逐字符一致）/ 6 行 NULL，无漏填/凭空写入；旧表全部行逐列不变；`skin.properties` 为 `nvarchar(2000)`（max_length 4000 bytes、nullable、column_id=6、`COL_LENGTH`=4000）。与 `SQL/sqlserver/*.sql` 9 份最新 DDL 新建库对比 `sys.*` 目录元数据完全一致：9 表 / 72 列 / 8 默认值 / 3 CHECK / 27 索引 / 32 索引列 / 6 外键 / 0 残留触发器；点名核对新主键、唯一键、两条二级索引（列序）、3 个外键的 `ON DELETE/UPDATE CASCADE`、3 个 CHECK 名、2 个新默认约束名均存在。第 2 次与 MySQL 相同的改值场景后再次整批执行无异常：版本回到单行 `(1,4)`，自定义已有登录态/非 NULL 皮肤属性保留，u002 补插、u009 NULL 回填，u010 仍保留，行数 40/30 无重复，目录元数据仍与最新库一致。 |
| **SQLite 3.51.2**（`sqlite-jdbc-3.51.2.0.jar`，`sqlite_version()=3.51.2`） | 基线 = `app/src/test/resources/schema/sqlite/` 的 5 份 1.8.0 等价派生 DDL（`skin` 无 properties）；用 sqlite-jdbc 逐条执行整份脚本（拆分为 12 条语句；遇错即停止并显式 `ROLLBACK`），连接开启 `foreign_keys=ON`、`busy_timeout=5000` | 第 1 次 12 条语句全部成功：9 张表；`data_version` 单行 `(1,4)` 整数；`account_login_state` 40 行，IP 逐行 40/40 正确（IPv4 10 / IPv6 10 / 原始 NULL 10 / 空串 10→NULL），`last_login_time` 全 NULL，`updated_at` 在当前 epoch 毫秒窗口；`skin` 30 行中 24 行复制（含空串、中文、emoji、引号/反斜杠）/ 6 行 NULL；旧表全部行逐列不变；`skin` 列顺序为 `id, mc_uuid, skin_uuid, skin_img, avatar, properties TEXT NULL`（最后，notnull=0、默认 NULL）；`PRAGMA integrity_check=ok`、`foreign_key_check` 空；直接插入验证 `playtime_ms` / `counted_ms` 默认 0，负值触发 `CHECK constraint failed`，`data_version.id=2` 触发 `CHECK constraint failed`。与 `SQL/sqlite/*.sql` 9 份最新 DDL 新建库对比：9 表、`PRAGMA table_xinfo` 72 行、归一化索引签名 22 条（PK/UNIQUE/显式索引；含两条显式索引列序 `account,started_at` 与 `mc_uuid,started_at`）、外键签名 6 条（新增 3 + 基线 3，全部 `ON UPDATE CASCADE / ON DELETE CASCADE`）完全一致，归一化 `sqlite_master` 的 `CREATE TABLE/INDEX` 文本完全一致（原始 `sqlite_master.sql` 仅 `skin` 一处因 `ALTER TABLE ADD COLUMN` 的空白/换行排版不同：新列插在 `avatar` 后、约束之前）。第 2 次执行（先把版本改 1、改 u001 登录态、删 u002、u003 IP 置 NULL、u008 自定义皮肤属性、u009 置 NULL、u010 写自定义值）在第 8 条 `ALTER TABLE skin ADD COLUMN` 报 `duplicate column name: properties`（前 7 条已执行）：显式 `ROLLBACK` 后库与执行前快照完全一致（`schema_version`、`sqlite_master`、全部表数据、版本仍 1、u002 仍缺失、u009 仍 NULL）；改用遇错后直接关闭连接（不显式 `ROLLBACK`）同样保持执行前状态不变。 |
| **空库误用 & 首次执行中途失败（三方言）** | 各自新建空库/空文件直接执行脚本；另在基线库上建临时触发器让回填 `UPDATE skin` 失败以验证“部分失败 → 排除原因 → 重跑” | **MySQL 空库**：`rc=1`，stderr `ERROR 1824 (HY000) at line 44: Failed to open the referenced table 'account'`，隐式提交只留下 `data_version`（README 1 节已写明需清理）。**SQL Server 空库**：结果循环收到 `SQLServerException` state `S0000` code `1767`（`fk_player_playtime_account` 引用了无效的表 `account`），`TRY/CATCH` 回滚后 0 张表。**SQLite 空库**：第 8 条报 `no such table: skin`（7 条已执行），回滚后 0 张表。**MySQL 注入失败**：`BEFORE UPDATE ON skin` 触发器 `SIGNAL 45000`，`rc=1`，stderr 首行 `ERROR 1644 (45000) at line 128: injected failure for rollback test`；因 DDL 隐式提交，9 张新表均已建好、`skin.properties` 列已加上，但回填与版本事务全部回滚（`account_login_state` 0 行、`data_version` 表存在但 0 行），旧表不变；删触发器后重跑 `rc=0`、无输出，版本单行 `(1,4)`、回填/目录全部通过所有断言。**SQL Server 注入失败**：`AFTER UPDATE` 触发器 `RAISERROR(...,16,1)`，结果循环收到 `SQLServerException` state `S0001` code `50000`、消息含 `injected failure for rollback test`；事务回滚后仍只有基线 5 表、无 `properties` 列（`COL_LENGTH` 为 NULL）、旧表所有行不变；删触发器后整份重跑成功，数据与目录全部通过断言。**SQLite 注入失败**：`BEFORE UPDATE ON skin` 触发器 `RAISE(ABORT, ...)`，执行完前 9 条后在第 10 条 `UPDATE skin` 报 `SQLITE_CONSTRAINT_TRIGGER ... injected failure for rollback test`；回滚后仍只有基线 5 表、无 `properties` 列、`schema_version` 恢复、schema+数据+触发器快照与执行前一致；删触发器后重跑 12 条全部成功，数据与目录通过全部断言。 |

### 9.2 合成数据规模（三方言相同）

- `account` 40 行、`skin` 30 行（账号 1–30 有皮肤，31–40 无皮肤）、`skin_library` 4 行、`user_config` 3 行、`login_throttle` 2 行；其他列（密码哈希、UUID、二进制头像、限流字段等）也在快照中逐列核对未被改动。
- `account.last_login_ip`：IPv4 10（`192.0.2.1`–`192.0.2.10`）、IPv6 10（含 `::1`、`2001:db8::*`、完整 8 段 `2001:0db8:85a3:0000:0000:8a2e:0370:7334`、IPv4 映射 `::ffff:192.0.2.128`）、SQL NULL 10、空串 `''` 10。
- `account.properties`：非 NULL 32（其中恰好 1 个空串、31 个含中文/emoji/引号/反斜杠的文本值，均 ≤2000 字符）、NULL 8；在有皮肤的 30 个账号中 24 个非 NULL（含该空串）、6 个 NULL，另有 8 个非 NULL 属于无皮肤账号（不应被写入任何 `skin` 行）。
- 另用独立场景验证了旧值保留与缺失补齐：已有登录态自定义 `last_login_ip/last_login_time/updated_at`、已有非 NULL `skin.properties` 不被覆盖；缺失登录态行会按 `NULLIF(last_login_ip,'')` 补插；`skin.properties` 为 NULL 且 `account.properties` 非 NULL 时会被重新回填；版本从 1/无行恢复为单行 `(1,4)`。

### 9.3 环境限制与未验证项

- 本轮实测版本：MySQL **9.1.0**、SQL Server **2022 16.0.1230.4 Express**、SQLite **3.51.2**（sqlite-jdbc 3.51.2.0）。README 声明的 MySQL 8.0+、SQL Server 2016+、SQLite 3.24+ 中，MySQL 8.0/8.4、SQL Server 2016–2019、SQLite 3.24–3.50 未实机运行；MySQL 语法（`utf8mb4_0900_ai_ci`、`INSERT IGNORE`、`ON DUPLICATE KEY UPDATE`、动态 SQL）与 SQL Server 2016 引入的 `DATEDIFF_BIG` 按官方版本能力判断，上线前仍建议在备份副本/同版本测试库演练。
- 本机 `sqlcmd.exe` 无法启动（0xC000007B），SQL Server 的 `sqlcmd -b` 命令行路径未直接运行；JDBC 整批执行与结果消费已实测（见上）。SSMS / Azure Data Studio 未实测。
- 本机未安装 `sqlite3.exe`，`sqlite3 -bail` / `.bail` 命令行路径未直接运行；事务回滚通过 sqlite-jdbc 的显式 `ROLLBACK` 与关闭连接两种方式实测。使用非遇错即停的客户端可能继续执行后续语句并提交，务必按第 4.3/7 节要求操作。
- 权限清单由脚本语句与 SQL Server `sys.fn_builtin_permissions` 目录查询推导；未用受限权限账号做最小授权实测（例如只授 `CREATE, ALTER, SELECT, INSERT, UPDATE, REFERENCES` 的 MySQL 账号或仅目标库权限的 SQL Server 账号）。由 `sa`/`root` 级别账号实测。
- 临时测试 Java 工具仅放在 `.tmp/manualdb-v2/` 用于本轮复核，已在本轮结束前清理，不随仓库交付；可复跑的证据数字与断言数即本节记录。

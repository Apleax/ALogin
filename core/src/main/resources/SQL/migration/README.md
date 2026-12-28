# ALogin 数据库手工迁移脚本（1.8.0 基线 → 结构版本 6）

当应用数据库账号缺少 DDL 权限、启动时无法自动建表/迁移，`DatabaseSchemaManager` 会报错并提示：

> 请让 DBA 执行 `SQL/migration/<dialect>/manual-upgrade.sql` 手工迁移（新空库请按 `SQL/<dialect>/*.sql` 手工建表），并把 `data_version.version` 置为 6 后重启。

本目录就是这条提示指向的手工迁移脚本集合（`<dialect>` 为 `mysql` / `sqlserver` / `sqlite`，与 `SQL/<dialect>/` 目录名一致）：

| 方言 | 脚本 | 执行后达到的版本 |
|---|---|---|
| MySQL | [mysql/manual-upgrade.sql](mysql/manual-upgrade.sql) | `data_version(id=1).version = 6` |
| SQL Server | [sqlserver/manual-upgrade.sql](sqlserver/manual-upgrade.sql) | `data_version(id=1).version = 6` |
| SQLite | [sqlite/manual-upgrade.sql](sqlite/manual-upgrade.sql) | `data_version(id=1).version = 6`（**仅可成功执行一次**，见下文） |

> 版本 `6` 是当前程序 `DatabaseSchemaManager.LATEST_SCHEMA_VERSION` 的值，与 `SQL/migration/<dialect>/` 在 classpath 中的位置（源码 `core/src/main/resources/SQL/migration/`）一并由自动迁移提示约定。脚本末尾会把 `data_version` 写成 `(1, 6)`，**执行成功后不需要再手工改版本号**；也不要把它改成其他值。
>
> **版本号说明**：早先方案里预留的 “v5 = 删除 `account` 旧列（`last_login_ip` / `properties` / `avatar`）” **只是未落地计划、从未执行**；实际 **v5 = 新增 TOTP 双因素认证表 `account_two_factor`、`two_factor_enrollment`**（2026-12-26）；当前 **v6 = `account_two_factor` 增加 `enabled` 启停列**（保留绑定凭据：有行=enabled 绑定，`enabled=1` 才强制登录，`0` 为暂停但保留凭据，解绑才删行）。删旧列顺延到后续单独排期，不在本脚本、`migrateV5` / `migrateV6` 或当前任何自动迁移步骤中。详见第 8 节。

---

## 1. 适用前提

**只适用于已有 1.8.0 基线表的老库**，即同时满足：

- 已存在 1.8.0 基线的 5 张表：`account`、`skin`、`skin_library`、`user_config`、`login_throttle`；
- `account` 已有 `pepper_version`、`properties`、`last_login_ip`、`avatar` 等列；`skin` 已有 `avatar` 列，但**没有** `properties` 列；
- 还没有（或只有其中一部分）：`data_version`、`player_playtime`、`playtime_session`、`account_login_state`、`account_two_factor`（最新定义含 v6 的 `enabled` 列）、`two_factor_enrollment`，以及 `skin.properties`；
- 这是 1.8.0 基线（v1）结构，或自动迁移只做了一半的同一基线结构（例如版本已写到 2/3/4/5、部分新表已建好但随后因权限失败）。MySQL / SQL Server 脚本可重复执行，能从这种半完成状态继续补齐；已经由上一版脚本升到 v4 或 v5 的 MySQL / SQL Server 库也可直接重跑本脚本：已有表/列/约束按存在性跳过，缺的 v5 两表补建、旧 v5 表（7 列、无 `enabled`）由 v6 步骤补列，最后把版本置为 6。

**不要用于新空库。** 新空库请直接按 `SQL/<dialect>/*.sql` 执行最新完整建表脚本（MySQL / SQL Server / SQLite 各 11 个文件），得到的就是最新结构；空库不在本脚本的设计输入内（SQL Server 会因 `player_playtime` 的外键找不到 `account` 报错误 1767 并回滚，SQLite 会在 `ALTER TABLE skin` 报 `no such table: skin` 并回滚；MySQL 会因外键找不到 `account` 报错误 1824 停在半路，已隐式提交的 `data_version` 空表会留下，应清理后按 `SQL/mysql/*.sql` 重来）。

更早的库（1.8.0 之前，缺少 `login_throttle`、`account.pepper_version` 或 `skin.avatar` 等）请先按 1.8.0 的升级说明补齐到 1.8.0 基线，再执行本脚本。

脚本**不会**：创建/修复 1.8.0 基线表；删除或修改 `account` 的旧列；改动 `skin_library`、`user_config`、`login_throttle` 的数据；导入 Plan 存量游玩时长（`player_playtime` 建成空表，由后续业务/维护脚本写入）；删除任何 `account_two_factor` 绑定行或改写其密文；执行原计划的“删 `account` 旧列”（已顺延，不属于 v5/v6，见第 8 节）。

---

## 2. 操作前：先备份、先停服

1. **先备份**目标库（并验证备份可还原）。
   - MySQL：`mysqldump --single-transaction --routines --triggers --events <库名> > backup_before_v6.sql`（或物理备份/云快照）。
   - SQL Server：`BACKUP DATABASE [<库名>] TO DISK = N'<备份路径>.bak' WITH COPY_ONLY, CHECKSUM, INIT;`（或现有备份体系）。
   - SQLite：停掉应用后直接复制 `.db` 文件（若存在 `-wal`/`-shm` 一起保留，或使用 `VACUUM INTO '<备份文件>'` / `.backup`）。
2. **停掉 ALogin（所有实例）**，或在维护窗口内执行，确保没有其他实例正在启动/自动迁移，也没有业务写入。
   - 自动迁移在 MySQL / SQL Server 上会取命名锁 `alogin_schema_migration`，手工脚本**不取**这把锁；SQLite 的脚本自身用 `BEGIN IMMEDIATE` 取写锁，但仍建议先停应用。
3. 用具备 DDL 权限的 DBA 账号连接**目标数据库**执行对应方言的脚本（见第 4、6 节）。
4. 执行后按第 5 节核对，再启动 ALogin 重启服务。此时 `data_version.version = 6 = LATEST_SCHEMA_VERSION`，自动迁移会直接跳过，应用账号无需 DDL 权限也能正常启动。

---

## 3. 脚本做了什么，与自动迁移的对应关系

自动迁移路径（`core/src/main/java/xyz/apleax/ALogin/SQL/Migrate/DatabaseSchemaManager.java`）：

1. `initializeTables`：对不存在的表执行 `SQL/<dialect>/<table>.sql`（已存在的表不执行任何 DDL）；
2. `migrate`：确保 `data_version` 存在 → 老库没有版本行时初始化为 `1`（新库直接写 `LATEST`）→ 按版本依次执行 `migrateV2` → `migrateV3` → `migrateV4` → `migrateV5` → `migrateV6`，每完成一步写一次 `data_version.version`；
3. 任一步失败：版本停留在上一步，抛错并带出本文开头的手工迁移提示。

手工脚本把老库要做的 v2 → v3 → v4 → v5 → v6 一次性做完，**DDL 与回填 SQL 的语义与自动迁移一致**，最后直接把版本写成 6（不经过 1→2→3→4→5 的中间写入）：

| 结构版本 | 自动迁移步骤 | 手工脚本对应内容 | 幂等性保证（MySQL / SQL Server） |
|---|---|---|---|
| 1（基线） | `ensureDataVersionTable`；老库写 `version=1` | 第 0 步：`CREATE TABLE IF NOT EXISTS data_version`（SQL Server：`IF OBJECT_ID(...) IS NULL BEGIN CREATE TABLE ... END`） | 表已存在则跳过；版本号由脚本末尾 upsert 为 6 |
| 2 | `migrateV2`：创建 `player_playtime`、`playtime_session`（含主键、唯一键、索引、外键） | 第 1 步：同样的两段 `CREATE TABLE`，SQL Server 另建 `ix_playtime_session_account_time`、`ix_playtime_session_uuid_time`，SQLite 用 `CREATE INDEX IF NOT EXISTS` | `IF NOT EXISTS` / `IF OBJECT_ID(...) IS NULL`；SQL Server 索引按 `sys.indexes` 判断是否已存在 |
| 3 | `migrateV3`：创建 `account_login_state`；若存在缺失行/不一致则 `backfillLoginState` 并校验 | 第 2 步：建 `account_login_state`；回填：`account` 全量一账号一行，`last_login_ip = NULLIF(account.last_login_ip, '')`，`last_login_time = NULL`，`updated_at = 当前 epoch 毫秒` | 建表 `IF NOT EXISTS`；回填 `INSERT IGNORE`（MySQL）/ `INSERT ... WHERE NOT EXISTS`（SQL Server）/ `INSERT OR IGNORE`（SQLite）：已有登录态行不重复插入、不覆盖 |
| 4 | `migrateV4`：给 `skin` 加 `properties` 列；若存在未回填行则 `backfillSkinPropertiesSql` 并校验 | 第 3 步：列不存在才 `ALTER TABLE skin ADD ... properties`（列定义与自动迁移逐字一致）；第 4 步：只回填 `skin.properties IS NULL AND account.properties IS NOT NULL` 的行（按 `account.mc_uuid = skin.mc_uuid` 关联） | 加列前先查 `information_schema.COLUMNS` / `COL_LENGTH`；回填只填 NULL 行，已有非 NULL 值不覆盖 |
| 5 | `migrateV5`：创建 TOTP 双因素认证表 `account_two_factor`（按最新内置 DDL，已含 v6 的 `enabled`）、`two_factor_enrollment`（含主键、CHECK、外键）；若同名表已存在，逐项校验列集合（`account_two_factor` 额外容忍 v5 时代的旧 7 列结构，交给 v6 补列）、主键、外键（`ON DELETE/UPDATE CASCADE`），其余不一致则拒绝并保持版本不升 | 第 3.5 步：同样的两段 `CREATE TABLE IF NOT EXISTS`（SQL Server：`IF OBJECT_ID(...) IS NULL BEGIN CREATE TABLE ... END`）；新建的 `account_two_factor` 直接带 `enabled` 完整定义，旧 v5 同名表由 `IF NOT EXISTS` 跳过、留给第 3.6 步 | 表已存在则跳过（列/约束与自动迁移逐字一致）；SQL Server / MySQL 可重复执行，SQLite 两段 `CREATE TABLE IF NOT EXISTS` 本身可重复，但整份脚本仍受第 3 步 `ALTER TABLE skin ...` 只可成功一次限制 |
| 6（当前最新） | `migrateV6`：`account_two_factor` 必须有表（直接 `migrate` 时缺失即拒绝）；旧 v5 七列结构先校验主键/外键，再用单条 `ALTER` 追加 `enabled`（`NOT NULL DEFAULT 1/TRUE`、`CHECK (enabled IN (0,1))`），既有行取默认值 1；已含 `enabled` 的最新八列只严格校验、不改写任何行（保留 `enabled=false`）；其余列集合/主键/外键异常在 `ALTER` 前拒绝，版本保持 5 | 第 3.6 步：MySQL 用 `information_schema.COLUMNS` + 动态 SQL 仅在缺列时执行同一条 `ALTER TABLE ... ADD COLUMN enabled ... AFTER updated_at, ADD CONSTRAINT ck_account_two_factor_enabled CHECK (enabled IN (0,1))`；SQL Server 用 `COL_LENGTH(N'account_two_factor', N'enabled') IS NULL` 判断后执行同一条 `ALTER TABLE account_two_factor ADD enabled BIT NOT NULL CONSTRAINT df_account_two_factor_enabled DEFAULT 1 CONSTRAINT ck_account_two_factor_enabled CHECK (enabled IN (0,1))`；SQLite 的 `account_two_factor` 由第 3.5 步按最新定义直接建出 `enabled`（无 `ADD COLUMN IF NOT EXISTS`，旧 v5 库见第 8 节 v6 片段） | MySQL / SQL Server 列已存在则跳过（`DO 0` / `COL_LENGTH` 非 NULL），已有旧 v5 行仅由默认值回填为 `enabled=1`，不逐行 `UPDATE`、不覆盖 `enabled=0`；重复执行版本仍单行 `(1, 6)` |
| 后续（删除 `account` 旧列） | 未实现、不随启动执行 | 无 | 见第 8 节：早先预留的“v5 删旧列”从未落地，已顺延；实际 v5 是双因素认证表 |

回填口径的细节（与 `DatabaseSchemaManager` 一致）：

- **`account_login_state.last_login_ip`**：`NULLIF(account.last_login_ip, '')`。即 IPv4（如 `203.0.113.5`）、IPv6（如 `2001:db8::1`）等非空字符串原样复制；SQL `NULL` 保持 `NULL`；空字符串 `''` 归一为 `NULL`。
- **`account_login_state.last_login_time`**：未知，统一写 `NULL`（列可空，代码后续登录时再写）。
- **`account_login_state.updated_at`**：执行回填时刻的 UTC epoch 毫秒（MySQL `UNIX_TIMESTAMP() * 1000`；SQL Server `DATEDIFF_BIG(MILLISECOND, '1970-01-01T00:00:00', SYSUTCDATETIME())`；SQLite `CAST((julianday('now') - 2440587.5) * 86400000 AS INTEGER)`）。
- **账号范围**：`account` 表的全部账号各一行，不筛掉无皮肤/从未登录的账号；新表建有指向 `account(account)` 的外键（`ON DELETE CASCADE ON UPDATE CASCADE`）。
- **`skin.properties`**：仅当 `skin.properties IS NULL` 且同 `mc_uuid` 的 `account.properties IS NOT NULL` 时，把 `account.properties` 的值复制过来。`account.properties IS NULL` 时 `skin.properties` 保持 `NULL`；`account.properties` 为空字符串 `''` 时它仍是「非 NULL」，按原值复制为空字符串。已经有非 NULL 值的 `skin.properties` 行永远不被覆盖（重复执行也一样）。
- **`account` 旧列**：`last_login_ip`、`properties`、`avatar` 全部保留不动，回填只读 `account`，不修改它；`skin` 只新增 `properties` 列并回填该列，`skin` 原有列（`id`、`mc_uuid`、`skin_uuid`、`skin_img`、`avatar`）不动；`skin_library`、`user_config`、`login_throttle` 完全不碰。
- **`data_version`**：始终只有 `id = 1` 一行（MySQL 为 `PRIMARY KEY (id)`；SQLite 为 `pk_data_version` + `CHECK (id = 1)`；SQL Server 为 `pk_data_version` + `ck_data_version_single_row CHECK (id = 1)`）；不存在则插入 `(1, 6)`，存在则更新 `version = 6`。
- **v5 两张新表**：`account_two_factor`（`account` 主键 + 外键、`credential_id varchar(36)`、`secret_ciphertext` 二进制密文、`key_version` 正数、`last_used_step` 可空、`created_at`、`updated_at`，以及 v6 追加在最后的 `enabled`）与 `two_factor_enrollment`（`account` 主键 + 外键、`credential_id`、`secret_ciphertext`、`key_version` 正数、`expires_at`、`created_at`；**没有** `enabled` 列）。从 1.8.0 基线整份执行时两表都建成**空表**，v5 不做任何数据回填；已有 `account` 行不受影响。`ON DELETE CASCADE ON UPDATE CASCADE` 表示删除/改名账号时对应 TOTP 凭据行随之级联。
- **v6 `account_two_factor.enabled`**：三方言均为 `NOT NULL DEFAULT 1`（MySQL `tinyint(1) NOT NULL DEFAULT 1` + 命名 `ck_account_two_factor_enabled CHECK (enabled IN (0,1))`；SQLite `INTEGER NOT NULL DEFAULT 1 CHECK (enabled IN (0,1))`；SQL Server `BIT NOT NULL` + 命名默认约束 `df_account_two_factor_enabled DEFAULT 1` 与命名 `ck_account_two_factor_enabled CHECK (enabled IN (0,1))`），列追加在 `updated_at` 之后（与最新完整建表 SQL 的列序一致）。语义：`account_two_factor` 有行=enabled 绑定；`enabled=1/true` 才强制密码登录通过 TOTP；`enabled=0/false` 为暂停验证但仍保留绑定密文与 `credential_id`；只有解绑才删除行。从旧 v5 库升级时，已有绑定行**全部由默认值回填为 `enabled=1`（启用）**，不改写密文、`key_version`、`last_used_step`、`created_at`、`updated_at`；v6 不逐行 `UPDATE`，重复执行/半完成（`enabled` 列已存在）只校验不改数据，已有的 `enabled=0` 不会被改回 1。

> 说明：脚本写入 6 即代表 v2、v3、v4、v5、v6 五步的**结构都已创建、回填都已执行完毕**。如果只截取脚本的一部分执行，不要提前把版本写成 6；建议整份执行。

> 与自动迁移的校验差异：自动 `migrateV3` 会校验已有 `account_login_state` 行的 `last_login_ip` 也与 `account.last_login_ip` 一致，不一致会抛错中止；手工脚本的 `INSERT IGNORE` / `INSERT ... WHERE NOT EXISTS` / `INSERT OR IGNORE` 只补缺失账号，**不修改已有登录态行**。自动迁移中断留下的半完成状态里，已有行要么尚未回填、要么已通过 v3 校验，不会触发该差异；若是其他来源的半完成库，请先用第 5.3 节对账，确认已有行可信（必要时人工清理异常行）后再执行。

---

## 4. 三种数据库的执行方式

### 4.1 MySQL

- 适用版本：MySQL 8.0 及以上（DDL 使用 `utf8mb4_0900_ai_ci`，与 1.8.0 基线一致；v5 起使用命名 `CHECK` 约束，MySQL 8.0.16+ 才真正执行校验）；v4 轮实测 **MySQL 9.1.0**（见第 9 节），v5 为第 10 节；本轮 v6 在 **MySQL 9.1.0** 实机复跑通过（见第 11 节）。
- 脚本特性：纯 SQL，无存储过程、不需要 `DELIMITER`。加列（`skin.properties`、v6 的 `account_two_factor.enabled`）用 `information_schema.COLUMNS` + `PREPARE/EXECUTE/DEALLOCATE` 动态 SQL（列已存在时执行空操作 `DO 0`）。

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
- 已由上一版脚本升到 4 或 5 的 MySQL 库可直接整份重跑：`CREATE TABLE IF NOT EXISTS` 跳过已有表；第 3 步动态 SQL 跳过已有的 `skin.properties`；第 3.5 步补建缺失的 v5 表（旧 v5 表已存在则跳过）；第 3.6 步动态 SQL 仅在缺 `enabled` 时执行 `ALTER`（旧 v5 表补列，已是最新结构则 `DO 0`）；最后把版本置为 6。本轮已在实机 MySQL 从 1.8.0 基线与真实 v5 结构各跑通一遍，并验证重复执行幂等（见第 11 节）。

### 4.2 SQL Server

- 适用版本：SQL Server 2016 及以上（`DATEDIFF_BIG` 为 2016 引入；`THROW` 需要 2012+，`SYSUTCDATETIME()` 更早即可用）；v4 轮实测 **SQL Server 2022（16.0.1230.4，Express Edition，64-bit）**（见第 9 节），v5 为第 10 节；本轮 v6 在同一 SQL Server 2022 实例实机复跑通过（见第 11 节）。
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
- v6 的 `ALTER TABLE account_two_factor ADD enabled BIT NOT NULL CONSTRAINT df_account_two_factor_enabled DEFAULT 1 CONSTRAINT ck_account_two_factor_enabled CHECK (enabled IN (0,1))` 只在 `COL_LENGTH(N'account_two_factor', N'enabled') IS NULL` 时执行；它只引用新列自身的列级默认约束与列级 CHECK，不在此批次后续语句里直接 `SELECT/UPDATE enabled`，因此不需要 `sp_executesql` 包装（本轮在实机 SQL Server 的批次编译/执行已验证，见第 11 节）。
- 幂等：重复执行时建表/加列/建索引均先查系统目录，已存在则跳过；回填只插缺失行、只填 NULL；版本走 `IF EXISTS UPDATE ELSE INSERT`。v4 轮实测第二次执行成功且返回 OK；v5 的两张新表同样先查 `OBJECT_ID` 再建；v6 的 `enabled` 列由 `COL_LENGTH` 判断，旧 v5 表补列、最新结构跳过。已由上一版脚本升到 4 或 5 的库可直接整份重跑补齐并置版本 6（本轮实机复跑见第 11 节）。

### 4.3 SQLite

- 适用版本：SQLite 3.24 及以上（末尾 UPSERT 需要；v5 表的命名 `CHECK`/外键不提高最低版本）；v4 轮通过 **sqlite-jdbc 3.51.2.0**（驱动内置 SQLite 3.51.2）逐条执行实测；v5 同步由 `SqliteManualUpgradeScriptTest` 用同一驱动实测（见第 10 节）；本轮 v6 继续由 `SqliteManualUpgradeScriptTest` / `SqliteSchemaMigrationTest` 用同一驱动实测（见第 11 节）；未使用 `sqlite3.exe`（测试机未安装）。
- **⚠ 整份脚本仍仅允许成功执行一次！** SQLite 不支持 `ALTER TABLE … ADD COLUMN IF NOT EXISTS`，纯 SQL 也无法按条件分支决定是否执行 DDL，所以第 3 步 `ALTER TABLE skin ADD COLUMN properties TEXT NULL;` 不能写成「列已存在则跳过」。v5 的两张新表使用 `CREATE TABLE IF NOT EXISTS`（`account_two_factor` 直接采用含 `enabled` 的最新定义；SQLite 不设无条件 `ADD COLUMN enabled`，因为从基线建表时它已存在），本身可重复执行，但整份脚本仍会被第 3 步挡住。详见第 7 节「SQLite 重复执行」与第 8 节「已升到 v4 / v5 的 SQLite 库如何继续升到 v6」。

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
2. `CREATE TABLE IF NOT EXISTS`：`data_version`、`player_playtime`、`playtime_session`、`account_login_state`、`account_two_factor`（最新定义，含 `enabled INTEGER NOT NULL DEFAULT 1 CHECK (enabled IN (0, 1))`）、`two_factor_enrollment`（无 `enabled`；其中 v5 两表位于 `ALTER TABLE skin` 之后）；
3. `CREATE INDEX IF NOT EXISTS`：`ix_playtime_session_account_time`、`ix_playtime_session_uuid_time`；
4. `ALTER TABLE skin ADD COLUMN properties TEXT NULL;`（**仅一次**）；
5. `INSERT OR IGNORE` 回填 `account_login_state`；`UPDATE` 回填 `skin.properties`；
6. `INSERT INTO data_version … ON CONFLICT(id) DO UPDATE` 写 `(1, 6)`；`COMMIT;`。

当前脚本共 14 条语句（见 `SqlScriptSplitter` 拆分）：`BEGIN IMMEDIATE` → 各 `CREATE TABLE/INDEX IF NOT EXISTS` → 第 8 条 `ALTER TABLE skin ADD COLUMN properties TEXT NULL` → v5 两段 `CREATE TABLE IF NOT EXISTS`（`account_two_factor` 已含 `enabled`）→ 两条回填 → upsert `data_version (1, 6)` → `COMMIT`。v6 的非空/默认/CHECK 约束直接写在 `account_two_factor` 的列定义里，不会再追加 DDL 语句。

若成功后再执行一次：第 8 条语句（`ALTER TABLE skin …`）报 `duplicate column name: properties`。回滚后库保持执行前状态——正常已升级库即 `data_version` 仍为 `(1, 6)`、数据与结构不变。v4 轮通过 sqlite-jdbc 3.51.2.0 实测了「显式 `ROLLBACK`」与「直接关闭连接（未提交事务自动回滚）」两种方式都保持状态不变（见第 9 节）；v5 脚本的二次执行回滚实测见第 10 节；v6 阶段二次执行回滚仍为版本 6、结构与数据不变（见第 11 节）。`sqlite3 -bail` 命令行本机未安装，未直接运行，但 SQLite 关闭连接会回滚未提交事务。不要用 `sqlite3` 默认的不遇错退出模式去跑第二遍。若首次执行中途失败：整个事务回滚，库仍是执行前的基线状态（v4 轮注入失败记录见第 9 节；v5 轮实测见第 10 节）。排除原因（文件只读、磁盘满、被占用等）后重新执行完整脚本即可。

**已升到 v5 的 SQLite 库**（上一版脚本建的 `account_two_factor` 是旧 7 列、无 `enabled`）：不能整份重跑（会在第 3 步 `ALTER TABLE skin` 报重复列并回滚），请只执行第 8 节的 v6 片段（`ALTER TABLE account_two_factor ADD COLUMN enabled INTEGER NOT NULL DEFAULT 1 CHECK (enabled IN (0, 1))` + `data_version` 置 6）。本轮已由 `SqliteManualUpgradeScriptTest` 实测：既有绑定行保留、默认启用、最终结构与自动 bootstrap 新库一致（见第 11 节）。

---

## 5. 执行后核对

以下 SQL 直接对迁移后的库执行。期望值里「账号数」「皮肤数」等是**你库里的实际数量**，不是固定数字（v4 轮用 40 个合成账号 / 30 张皮肤实测，仅作记录）。

### 5.1 版本号

```sql
-- MySQL / SQL Server / SQLite 通用
SELECT id, version FROM data_version;
-- 期望：恰好 1 行，id=1, version=6
SELECT COUNT(*) FROM data_version;
-- 期望：1
```

### 5.2 结构（表 / 列 / 索引是否存在）

- **MySQL**：
  ```sql
  SHOW TABLES;
  -- 期望包含：account, account_login_state, data_version, login_throttle,
  --           player_playtime, playtime_session, skin, skin_library, user_config,
  --           account_two_factor, two_factor_enrollment（共 11 张）
  SHOW COLUMNS FROM skin LIKE 'properties';
  -- 期望：Type=varchar(2000), Null=YES, Default=NULL, Key=''；列注释为“当前皮肤 textures 的 value/signature（原 account.properties）”，位置在 avatar 之后
  SHOW INDEX FROM player_playtime;      -- PRIMARY(account)、uk_player_playtime_uuid(mc_uuid)
  SHOW INDEX FROM playtime_session;     -- PRIMARY(session_id)、idx_playtime_session_account_time(account,started_at)、idx_playtime_session_uuid_time(mc_uuid,started_at)
  SHOW INDEX FROM account_login_state;  -- PRIMARY(account)
  SHOW CREATE TABLE skin\G               -- 可见 properties 列及原有约束/索引
  SHOW CREATE TABLE account_two_factor\G   -- 可见 enabled tinyint(1) NOT NULL DEFAULT 1（位于 updated_at 之后）、PRIMARY KEY(account)、fk_account_two_factor_account(CASCADE)、ck_account_two_factor_key_version(key_version > 0)、ck_account_two_factor_enabled(enabled in (0,1))
  SHOW CREATE TABLE two_factor_enrollment\G -- 可见 PRIMARY KEY(account)、fk_two_factor_enrollment_account(CASCADE)、ck_two_factor_enrollment_key_version(key_version > 0)
  -- 期望 two_factor_enrollment 没有 enabled 列
  ```
- **SQL Server**：
  ```sql
  SELECT s.name AS sch, t.name FROM sys.tables t JOIN sys.schemas s ON s.schema_id = t.schema_id ORDER BY t.name;
  -- 期望 11 张表，与上面的表名一致（默认在 dbo）
  SELECT COL_LENGTH(N'skin', N'properties') AS properties_bytes;  -- 期望 4000（NVARCHAR(2000)）
  SELECT name, is_nullable FROM sys.columns WHERE object_id = OBJECT_ID(N'skin') ORDER BY column_id;
  -- 期望最后一列为 properties，is_nullable=1
  SELECT i.name AS idx, i.is_unique, i.is_primary_key, i.is_unique_constraint
    FROM sys.indexes i WHERE i.object_id = OBJECT_ID(N'playtime_session') AND i.name IS NOT NULL ORDER BY i.name;
  -- 期望：ix_playtime_session_account_time / ix_playtime_session_uuid_time（均非唯一）+ pk_playtime_session（主键）
  SELECT name, delete_referential_action_desc, update_referential_action_desc
    FROM sys.foreign_keys WHERE parent_object_id IN (OBJECT_ID(N'player_playtime'), OBJECT_ID(N'playtime_session'), OBJECT_ID(N'account_login_state'));
  -- 期望：fk_player_playtime_account / fk_playtime_session_account / fk_account_login_state_account，DELETEs/UPDATE 均为 CASCADE
  SELECT name, delete_referential_action_desc, update_referential_action_desc
    FROM sys.foreign_keys WHERE parent_object_id IN (OBJECT_ID(N'account_two_factor'), OBJECT_ID(N'two_factor_enrollment'));
  -- 期望：fk_account_two_factor_account / fk_two_factor_enrollment_account，DELETEs/UPDATE 均为 CASCADE
  SELECT c.name, ty.name AS type_name, c.is_nullable, dc.name AS default_name, dc.definition
    FROM sys.columns c JOIN sys.types ty ON ty.user_type_id = c.user_type_id
    LEFT JOIN sys.default_constraints dc ON dc.parent_object_id = c.object_id AND dc.parent_column_id = c.column_id
   WHERE c.object_id = OBJECT_ID(N'account_two_factor') AND c.name = N'enabled';
  -- 期望 1 行：enabled | bit | is_nullable=0 | default_name=df_account_two_factor_enabled | definition=((1))
  SELECT OBJECT_NAME(parent_object_id) AS tbl, name, definition FROM sys.check_constraints
   WHERE parent_object_id IN (OBJECT_ID(N'account_two_factor'), OBJECT_ID(N'two_factor_enrollment'));
  -- 期望：ck_account_two_factor_key_version（key_version > 0）/ ck_account_two_factor_enabled（enabled=(0) OR enabled=(1) 的方言规范化文本）/ ck_two_factor_enrollment_key_version（key_version > 0）
  ```
- **SQLite**：
  ```sql
  SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name; -- 期望 11 张表
  PRAGMA table_info('skin');           -- 期望最后一列: properties | TEXT | notnull=0 | dflt=NULL
  PRAGMA index_list('playtime_session');   -- ix_playtime_session_account_time / ix_playtime_session_uuid_time（unique=0）+ 主键自动索引
  PRAGMA index_info('ix_playtime_session_account_time'); -- account, started_at
  PRAGMA foreign_key_list('player_playtime');   -- account -> account(account), ON UPDATE/DELETE CASCADE
  PRAGMA foreign_key_list('playtime_session');
  PRAGMA foreign_key_list('account_login_state');
  PRAGMA foreign_key_list('account_two_factor');  -- account -> account(account), ON UPDATE/DELETE CASCADE
  PRAGMA foreign_key_list('two_factor_enrollment');
  PRAGMA table_info('account_two_factor'); -- 期望最后一列: enabled | INTEGER | notnull=1 | dflt=1 | pk=0；two_factor_enrollment 不应有 enabled 列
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

`account_two_factor.enabled`（v6）：

```sql
-- 仅对“从旧 v5 库（7 列、无 enabled）升级到 v6、且新版本应用尚未写入 enabled=0 暂停状态”的库：
SELECT COUNT(*) FROM account_two_factor WHERE enabled = 1;          -- 期望等于 account_two_factor 总行数（原有绑定默认全部启用）
SELECT COUNT(*) FROM account_two_factor WHERE enabled IS NULL OR enabled NOT IN (0, 1); -- 期望 0
-- 应用上线后 enabled=0 是合法的“已暂停验证但保留绑定”状态，不应为了核对而强行改回 1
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

> 以上查询只在首次迁移完成、应用尚未写入时全部成立。脚本对已有数据只补缺失、只填 NULL：重复执行（MySQL / SQL Server）不会覆盖已有登录态行，也不会覆盖已有非 NULL 的 `skin.properties`；v6 不会改写既有 `account_two_factor` 行，只由默认值让旧 v5 行 `enabled=1`，重跑时已有的 `enabled=0/1` 原样保留。应用开始写入后，`account_login_state.last_login_ip` / `last_login_time` / `updated_at` 与旧 `account.last_login_ip` 不一致、`last_login_time` 非 NULL，或 `skin.properties <> account.properties`（旧列已停止更新）都可能正常出现；不要据此强行对齐或重复刷数。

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
| MySQL | 目标库上：`CREATE`（新建 6 张表：`data_version`、v2 两张、`account_login_state`、v5 两张；索引都写在 `CREATE TABLE` 内随表创建，本脚本没有独立的 `CREATE INDEX` / `ALTER TABLE ... ADD INDEX`，因此不需要 `INDEX` 权限）、`ALTER`（给 `skin` 与旧 v5 的 `account_two_factor` 加列 / 加命名 CHECK；动态 SQL 的 `ALTER TABLE` 同样需要）、`SELECT`、`INSERT`、`UPDATE`（回填 `skin.properties`、`data_version` upsert）；创建指向 `account` 的外键还需要父表上的 `REFERENCES` 权限。通常直接授予目标库的 `ALL PRIVILEGES`（或 `CREATE, ALTER, SELECT, INSERT, UPDATE, REFERENCES`）即可；不需要 `DROP`、`CREATE USER` 等全局权限。`PREPARE/EXECUTE/DEALLOCATE` 是会话级 SQL 语句，不额外需要 `EXECUTE` 动态权限。 |
| SQL Server | 目标库权限：`CREATE TABLE`（新建 6 张表：`data_version`、v2 两张、`account_login_state`、v5 两张；在目标 schema 建对象还需该 schema 的 `ALTER` 或 `db_ddladmin`）、对 `skin`、`account_two_factor` 等表的 `ALTER`（加列 / 加默认与 CHECK 约束；建索引同样要求对表有 `ALTER` 或属 `db_ddladmin`，SQL Server 没有名为 `CREATE INDEX` 的内建权限，`sys.fn_builtin_permissions` 实测无此项）、`SELECT`、`INSERT`、`UPDATE`、`REFERENCES`（外键）；`EXECUTE` 权限使用默认授予 `public` 的 `sys.sp_executesql`（v6 的 `ALTER` 不依赖它）。实际上由 `sa`/`sysadmin` 或 `db_owner` 执行即可（脚本创建的 11 个对象及约束都落在执行者的默认 schema）。 |
| SQLite | 没有数据库账号概念：需要操作系统层对目标 `.db` 文件及所在目录有写权限（事务回滚日志/WAL 需要目录可写），且执行时没有其他进程正在写库（`BEGIN IMMEDIATE` 会立即取写锁；遇到其他写者时 SQLite 默认直接报 `SQLITE_BUSY`，`sqlite3` CLI 默认不等待；读连接在回滚日志模式下可与写事务并存，但仍应先停应用）。 |

> 上述权限清单由脚本语句与 SQL Server `sys.fn_builtin_permissions` 目录查询归纳，v4 轮未单独用「受限权限账号」做最小授权实测；v5 未新增权限种类（v5 两表仍为 `CREATE TABLE` + `REFERENCES`），v6 也未新增权限种类（旧 v5 表补 `enabled` 列/默认/CHECK 仍是对 `account_two_factor` 的 `ALTER TABLE`，与 `skin` 加列同类权限；新建路径该列随 `CREATE TABLE` 一起建出），均未在实机重测最小授权组合。MySQL 侧常见的情况是：应用账号连 `CREATE/ALTER` 都没有，正是需要 DBA 代为执行本脚本的场景。

---

## 7. 重复执行与部分失败的注意

| 方言 | 成功后再执行一遍 | 中途失败（权限不足、磁盘满、被中断等） |
|---|---|---|
| MySQL | **可重复执行**（本轮已实机复跑）：已存在的表/列跳过（`CREATE TABLE IF NOT EXISTS` + 两处动态 SQL 走 `DO 0`），已有 v5 表跳过；登录态不重复插、已有的登录态行与已有的非 NULL `skin.properties` 不被覆盖，缺失的登录态行会补插；已有的 `account_two_factor`（含旧 v5 补列后的 `enabled=0/1`）不被改写，`data_version` 仍为单行 `(1, 6)`。 | DDL 隐式提交，失败前已执行的 `CREATE/ALTER` **会保留**；回填与版本号在末尾同一事务里，不会留下半截回填。排除原因后**直接整份重跑**即可，重复执行安全。 |
| SQL Server | **可重复执行**（本轮已实机复跑）：`OBJECT_ID`/`COL_LENGTH`/`sys.indexes` 先判断，已有表/列/索引/约束不会重复创建；回填与版本更新语义同 MySQL（不重复、不覆盖，缺失补插），v6 的 `enabled` 已存在则跳过，`data_version` 单行 `(1, 6)`。 | 整份脚本在一个事务内，`XACT_ABORT ON` + `TRY/CATCH` 任何错误都会 `ROLLBACK` 本次执行的全部 DDL 与 DML；排除原因后整份重跑即可。v4 轮实测在不支持的空库上执行失败后目录里 0 张表残留。 |
| SQLite | **整份脚本不可重复执行**：第二遍会在第 8 条 `ALTER TABLE skin ADD COLUMN properties TEXT NULL` 报 `duplicate column name: properties`。按推荐方式（`-bail` / 遇错回滚）退出后库保持执行前状态——正常已升级库即 `data_version` 仍为 `(1, 6)`、数据与结构完全不变（v4 轮用 sqlite-jdbc 实测显式 `ROLLBACK` 与直接关闭连接两种方式；v5 轮见第 10 节；v6 轮见第 11 节）。**已经成功后不要再执行；若误执行，看到该报错即可，不要继续手工 `COMMIT`。** | 整份脚本在 `BEGIN IMMEDIATE … COMMIT` 一个事务里（SQLite 的 DDL 可回滚）：任何一步失败并回滚后，库仍是执行前状态；排除原因后重新执行**完整**脚本即可成功一次（v4 轮用触发器注入失败实测回滚到基线，随后重跑成功，见第 9 节）。若所用客户端遇错后不停止而是继续执行后续语句，可能提交部分改动——请使用 `-bail`（或 `.bail on`）或遇错即回滚的客户端。 |

补充：

- **执行前停应用/确保单实例执行**：脚本没有内置等待重试或跨实例互斥重试（SQLite 的 `BEGIN IMMEDIATE` 自身带写锁互斥）；多实例并发执行同一脚本或与应用自动迁移同时进行，可能产生锁等待或竞争。
- **同名但结构错误的已有表不在手工脚本的自动修复范围**：脚本只按存在性跳过建表/加列（`IF NOT EXISTS` / `OBJECT_ID` / `COL_LENGTH` / `information_schema.COLUMNS`），不会校验或重建一个同名却缺列、缺约束的旧表（例如旧 `account_two_factor` 缺 `updated_at` 时，MySQL 的 `AFTER updated_at` 会直接报错，SQL Server/MySQL 不会把它自动修好）。**自动迁移更严格**：`migrateV5` 对已存在的 `two_factor_enrollment` 校验精确列集合、主键、外键；对 `account_two_factor` 接受“最新八列（含 `enabled`）”或“v5 旧七列（无 `enabled`）”两种精确集合（缺列/多余列拒绝）并校验主键 `(account)` 与 `ON DELETE/UPDATE CASCADE` 外键，任何一项不符即报错中止启动、版本保持 4。`migrateV6` 要求 `account_two_factor` 存在，列集合只能是上述两种之一：旧七列先校验主键/外键再单条 `ALTER` 补 `enabled`；最新八列只校验主键/外键、不改数据；其它列集合/约束不符在 `ALTER` 之前报错，版本保持 5，需 DBA 修复后重跑。手工脚本仍**不**校验已有同名表结构，请按第 5.2 节人工核对，确认半完成状态里的新表确实由自动迁移或最新 DDL 创建。
- **SQL Server 的 JDBC 注意（v4 轮实测纠正，v6 轮仍按同一方式执行）**：v4 轮本地 `sqlcmd.exe` 无法启动（环境问题），用 `mssql-jdbc 13.2.1.jre11` 把整份脚本作为单个 T-SQL 批次执行。Microsoft JDBC 对多响应批次按需读取：只调用 `Statement.execute(脚本)` 而不消费后续结果时，后面的语句或 `CATCH … THROW` 抛出的错误不会在 `execute()` 处抛出（v4 轮实测：空库与触发器注入失败两种场景，裸 `execute()` 均未当场抛异常，但服务器已回滚全部改动）；按第 4.2 节的循环处理到 `getUpdateCount() == -1` 后，同一脚本分别收到 `SQLServerException`（错误 1767：外键引用了无效表 `account`；错误 50000：注入的触发器失败），正常路径则无异常。本轮 v6 的外部手工脚本测试 `ExternalManualUpgradeScriptTest` 也用同样的整批 + 结果循环方式执行并全部通过（见第 11 节）。使用其他工具时也请确认它会显示批次错误并以非零状态退出（如 `sqlcmd -b` / SSMS）。
- **MySQL 探针**：v4 轮通过 `mysql` 命令行客户端以 stdin 方式执行整份脚本（`--default-character-set=utf8mb4`），不是 JDBC；成功时 `rc=0` 且无输出，失败时 `rc=1` 且错误写到 stderr（实测空库错误 1824、注入失败错误 1644）。本轮 v6 的 MySQL 手工脚本由 `ExternalManualUpgradeScriptTest` 经 JDBC 按 `SqlScriptSplitter` 逐条执行验证（动态 SQL 在同一连接同一会话内生效），未在本轮重新走 `mysql` CLI 路径。

---

## 8. 版本号澄清：v5 = 双因素认证表，v6 = enabled 启停列；删除 `account` 旧列已顺延

- **v5（2026-12-26，历史版本）**：新增 TOTP 双因素认证表 `account_two_factor`、`two_factor_enrollment`；自动迁移步骤 `migrateV5` 建表并校验，手工脚本第 3.5 步同步建表，版本写 `(1, 5)`。
- **v6（当前最新，`LATEST_SCHEMA_VERSION = 6`）**：`account_two_factor` 增加 `enabled` 启停列（三方言 `NOT NULL DEFAULT 1/TRUE` + 仅 0/1 约束，列追加在 `updated_at` 之后），保留绑定凭据、不再“关闭即删除绑定”：有行=enabled 绑定，`enabled=1` 才强制密码登录通过 TOTP，`enabled=0` 为暂停但行/密文/凭据代次仍保留，解绑才删行。`two_factor_enrollment` 不增加 `enabled`。自动迁移步骤 `migrateV6` 负责旧 v5 表补列与最新结构校验；手工脚本第 3.5 步的新建表已含 `enabled`（最新完整定义），第 3.6 步负责给旧 v5 表补列（SQLite 见下方 v6 片段），版本写 `(1, 6)`。
- **早先预留的 “v5 = 删旧列” 从未落地**：方案草稿里曾把“删除 `account.last_login_ip`、`account.properties`、`account.avatar` 并同步收紧 `account.sql`”预留为 v5，但那只是未实施计划——`migrateV5`、`migrateV6` 里没有任何删列语句，本目录脚本也不删列。该动作**顺延为后续另行排期的破坏性维护**，不计入当前任何结构版本。
- 本脚本与自动迁移执行后，`account.last_login_ip`、`account.properties`、`account.avatar` **仍然存在且保留原值**（迁移只读它们）。**保留旧列不代表可以直接回滚旧 jar**：新代码已不再写 `account.last_login_ip`/`account.properties`（改读 `account_login_state`/`skin.properties`），旧 jar 回连后读到的还是升级前的旧值，且会继续只写旧列导致新旧列分叉；新旧版本实例混跑同样会分叉。需要回退时，应先停写，按升级前备份恢复整库，或按新表把升级后数据回补到旧列并确认无新写入后再切回旧版本（不能用旧 jar 直接回连后继续运行）。
- `DROP COLUMN` 是破坏性、不可逆的结构变更：后续必须单独排期，**先完整备份并验证可恢复**，确认新代码已上线稳定且已不再需要旧列后，再用独立的维护脚本/人工执行；并按方案约定同步更新 `SQL/<dialect>/account.sql` 基线与版本规划。不要在本脚本执行后手动删这些列，也不要因为旧文档写了“v5 删列”就手工执行。
- `data_version.version` 保持 6；读到 `version > 6`（如手工误写 7）当前程序会拒绝启动（不执行任何 DDL/回填）。版本回退同样要谨慎：把版本号改小后重启会按旧步骤重放，v6 的 `enabled` 列已存在时只校验不改写（已暂停的 `enabled=0` 会保留），但仍建议整库备份而非只改版本号。

### 8.1 已升到 v4 或 v5 的库如何继续升到 v6

- **MySQL / SQL Server**：直接整份重跑本脚本（幂等，已有表/列跳过）。v4 库会补建 v5 两表（`account_two_factor` 按最新定义直接带 `enabled`）并把版本置 6；v5 库的旧 `account_two_factor`（7 列、无 `enabled`）由第 3.6 步补列并置版本 6。既有绑定行默认 `enabled=1`，不改写密文/时间步/时间戳。本轮已在实机 MySQL 9.1.0 与 SQL Server 2022 的隔离临时库从真实 v5 结构整份重跑验证（见第 11 节）。
- **SQLite（完整 v4 库，尚无 v5 两表）**：整份重跑会先在第 8 条 `ALTER TABLE skin` 报重复列并回滚，**不能**用于 v4 库；请由 DBA 在停服备份后只执行下面的 v4→v6 片段（两表 `CREATE TABLE IF NOT EXISTS` 的完整列定义见脚本 3.5 节，逐字复制，勿手改；新建的 `account_two_factor` 已带 `enabled`），或让有 DDL 权限的账号启动一次应用由 `migrateV5`+`migrateV6` 自动完成：
  ```sql
  BEGIN IMMEDIATE;
  -- 此处粘贴 SQL/migration/sqlite/manual-upgrade.sql 中 “3.5) v5” 的两段 CREATE TABLE IF NOT EXISTS ...（account_two_factor 含 enabled）
  INSERT INTO data_version (id, version) VALUES (1, 6)
  ON CONFLICT(id) DO UPDATE SET version = excluded.version;
  COMMIT;
  ```
  仅在库确实已经是完整 v4（`skin.properties`、`account_login_state` 等均已就绪，`data_version.version = 4`，且尚无 v5 两表）时使用；若 `account_two_factor` 已存在且是旧 v5 的 7 列结构，请改用 8.2 的 v6 片段（这里两个 `CREATE TABLE IF NOT EXISTS` 会跳过旧表、不会给它加 `enabled`）。
- **SQLite（完整 v5 库，上一版脚本或旧程序建了旧 7 列 `account_two_factor`）**：整份重跑同样卡在第 8 条 `ALTER TABLE skin` 并回滚，**不能**整份重跑；请在停服备份后执行 8.2 的 v6 片段，或让有 DDL 权限的账号启动一次应用由 `migrateV6` 自动补列（`migrateV5` 在自动迁移路径中已容忍旧 7 列结构并交由 `migrateV6` 处理）。

### 8.2 SQLite 已升到 v5 的库：v6 片段（执行一次）

先确认库是完整 v5（`skin.properties`、`account_login_state`、`player_playtime`、`playtime_session` 等均已就绪，`data_version.version = 5`，且 `account_two_factor` 为旧 7 列、**没有** `enabled` 列）：

```sql
BEGIN IMMEDIATE;
ALTER TABLE account_two_factor ADD COLUMN enabled INTEGER NOT NULL DEFAULT 1 CHECK (enabled IN (0, 1));
INSERT INTO data_version (id, version) VALUES (1, 6)
ON CONFLICT(id) DO UPDATE SET version = excluded.version;
COMMIT;
```

- 该 `ALTER` 与自动迁移 `migrateV6` 的 SQLite 语句、以及最新建表 SQL 中 `enabled` 的列定义一致；旧 v5 绑定行保留原密文/时间步/时间戳，仅由默认值取得 `enabled=1`（启用）。
- **只可执行一次**：若 `account_two_factor` 已有 `enabled`（已升到 v6 或手工加过列），再执行会在 `ALTER` 处报 `duplicate column name: enabled`；由于整个片段在事务内，遇错回滚后库保持执行前状态，**不要**继续 `COMMIT`。
- 执行后按第 5 节核对版本 6、`account_two_factor` 8 列（`enabled` 为最后一列、`NOT NULL DEFAULT 1`）以及既有绑定行 `enabled=1`。本轮已由 `SqliteManualUpgradeScriptTest` 用 sqlite-jdbc 3.51.2.0 实测：v5 库执行本片段后结构与列级元数据与自动 bootstrap 新库完全一致，随后自动 bootstrap 幂等（见第 11 节）。
- 若库仍是 v1 基线或更早的半完成状态，请按第 1 节使用整份脚本（仅能成功一次）或让应用自动迁移。

---

## 9. 历史实测记录：v4 阶段（2026-12-26 独立复核，合成数据）

> **历史说明**：以下 9.1–9.3 记录的是 **v4 阶段**（当时脚本只到版本 4、最新结构为 9 张表、SQLite 脚本 12 条语句）的实测证据，**不是当前 v6 脚本的实测数字**。现行脚本此后依次追加了 v5 两表与 v6 的 `enabled` 启停列（最新结构 11 张表、版本 6、SQLite 脚本仍为 14 条语句）；v5 轮验证见第 10 节，v6 轮验证见第 11 节。保留此节用于查阅回填口径、SQL Server JDBC 注意事项、SQLite 一次执行限制等仍然适用的结论。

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

---

## 10. v5 同步记录（2026-12-26，TOTP 双因素认证表；历史记录）

> **历史记录说明**：本节是 2026-12-26 **v5 阶段**的验证快照——当时最新结构版本为 5，`account_two_factor` 为 7 列、**不含 `enabled`**（v6 才新增），SQLite 脚本 14 条语句；本节内“当前/本轮/最新”等措辞都指 v5 阶段，不代表 v6。v6 阶段的验证与未验证项见第 11 节。

### 10.1 本轮实际执行的验证

- **SQLite 自动迁移契约**（`SqliteSchemaMigrationTest`，继承 `SchemaMigrationContract` 36 个用例）：`35 通过 / 0 失败 / 1 跳过`；跳过项是 `migrationLockHeldByAnotherSessionAbortsWithoutAdvancingVersion`（SQLite 不使用命名锁，按设计跳过）。其中 v5 新增/更新的实质断言包括：
  - 新空库直接到 `LATEST_SCHEMA_VERSION = 5`，11 张表；两张 v5 表列集合/类型/可空/默认值与最新 DDL 一致，含 `account_two_factor(account, credential_id, secret_ciphertext, key_version, last_used_step, created_at, updated_at)`、`two_factor_enrollment(account, credential_id, secret_ciphertext, key_version, expires_at, created_at)`；主键均为 `(account)`，外键均指向 `account(account)` 且 `ON DELETE/UPDATE CASCADE`；二次 bootstrap 结构/列元数据/数据不变。
  - v5 表语义：256 字节 `secret_ciphertext`（含 `0x00`/`0xFF`）用 `PreparedStatement.setBytes` / `ResultSet.getBytes`（与 `BytesTypeHandler` 同路径）原样往返；`last_used_step` 写入 `NULL` 保持 `NULL`、可保存超过 32 位的时间步；`key_version = 0 / -1` 被 CHECK 拒绝；重复主键被拒绝；不存在的账号被外键拒绝；`UPDATE account SET account=...` 与 `DELETE FROM account` 分别级联到两张 v5 表。
  - v4 库（合成 `data_version = 4`，v2/v3/v4 结构与回填齐备）：自动升到 5，只建/校验 v5 表，`account_login_state` 手工标记值、`skin.properties` 自定义标记值、`account` 旧列均不被改写；v5 表已有数据时二次 bootstrap 不清空、不重建。
  - 半应用恢复：仅 `account_two_factor` 已存在（带标记行）而 `two_factor_enrollment` 缺失 → 补齐缺失表并保留已有行，版本升 5。
  - 半应用拒绝：`account_two_factor` 缺 `updated_at` 列、缺指向 `account` 的外键，或 `two_factor_enrollment` 缺主键、多出 `unexpected_note` 列 → `bootstrap` 分别抛出 `数据库结构迁移失败 [版本 5 / 双因素认证表]`，错误包含对应表名与原因（缺少列 / 外键 / 主键 / 多余列）；版本保持 4，结构与全部行数据不变（含已有效的另一张 v5 表）；由测试删除错误同名表模拟 DBA 修复后重跑成功升到 5。
  - 超前版本拒绝：`data_version.version = 6` 时拒绝启动，不删除/不改写 v5 标记行，不执行任何 DDL。
- **SQLite 手工迁移脚本**（新增 `SqliteManualUpgradeScriptTest`）：1 通过 / 0 失败。用 sqlite-jdbc 3.51.2.0 从 1.8.0 基线 5 表 + 合成数据逐条执行 `SQL/migration/sqlite/manual-upgrade.sql`（14 条语句）：版本到 5、11 张表、两 v5 表空表；归一化表/列/索引/外键与自动 bootstrap 新库完全一致，`SchemaInspector.columnDetails` 列级元数据一致；`account_login_state` 96 行 IP 归一与 `last_login_time=NULL` 正确、`skin.properties` 非空/NULL 行数与规则正确、`account.last_login_ip/properties/avatar` 旧列仍存在、`PRAGMA integrity_check=ok`、外键检查无违规。对同一已升级库第二次整份执行在 `ALTER TABLE skin` 报 `duplicate column name`，`ROLLBACK` 后重开连接核对：版本仍 5、结构与列级元数据不变、全部 11 张表行快照与失败前完全一致。
- **相关 core 测试**（`RealDialectReadWriteTest`）：默认跑 `3 用例 / 1 通过（SQLite）/ 2 跳过（MySQL、SQL Server 未配置环境变量）/ 0 失败`；该测试的建表脚本数量期望与清表列表已同步加入 v5 两表。随后在专用临时 MySQL 库（库名 `alogin_rw_it_2fa_*`，跑完即 DROP）启用 `ALOGIN_RW_MYSQL_URL/USER/PASSWORD` 复跑同一测试：`3 用例 / 2 通过（SQLite + MySQL）/ 1 跳过（SQL Server）/ 0 失败`。
- **MySQL 补充实机（lead 在本机 MySQL 9.1.0 临时库补跑）**：`MysqlSchemaMigrationTest` **36 用例：34 通过 / 2 跳过（SQLite 专用两项）/ 0 失败**；每个用例仍由测试自己创建并清理 `alogin_schema_it_*`。修复了一处新增用例对既有初始化语义的误断言：MySQL/SQL Server 的 `initializeTables` 在版本迁移前按最新结构补建缺失表，故 v3 回填失败时可能已存在**空的** v5 表；用例改为 SQLite 断言整事务回滚不留表，外部方言只允许存在空表并断言 0 行，仍校验版本不升、不执行 v4/回填且原数据不变。`manual-upgrade.sql` 在 `alogin_2fa_manual_*` 从合成的 5 表旧结构（先去掉 v5 两表、v3/v2 表、data_version 与 skin.properties）实跑：第一次后 11 表、`data_version=5`、`account_two_factor` 7 列、`two_factor_enrollment` 6 列；第二次整份重跑退出 0，仍 11 表/版本 5/版本表 1 行。临时库已全部 DROP，无残留。
- 可复跑命令（离线 Maven）：
  ```bash
  mvn -o -pl app -am -Dtest=SqliteSchemaMigrationTest,SqliteManualUpgradeScriptTest,MysqlSchemaMigrationTest,SqlServerSchemaMigrationTest -Dsurefire.failIfNoSpecifiedTests=false test
  mvn -o -pl core -am -Dtest=RealDialectReadWriteTest -Dsurefire.failIfNoSpecifiedTests=false test
  ```
  未设置外部库环境变量时的默认合并结果：**Tests run: 109, Failures: 0, Errors: 0, Skipped: 73**；其中 MySQL 与 SQL Server 各 36 个全跳过（JUnit Assumptions），SQLite 侧 36 通过 + 1 跳过。MySQL 启用环境变量后的 34 通过/2 跳过结果见本节上条补充实机，SQL Server 仍跳过。

### 10.2 本轮未验证项（如实列出）

- **SQL Server 未实机运行**：当前不执行 SQL Server 的自动迁移测试（`SqlServerSchemaMigrationTest` 由 Assumptions 跳过）以及 `RealDialectReadWriteTest` 的 SQL Server 分支；其 `sys.indexes` / `sys.foreign_keys` 校验查询、命名约束与含 v5 建表的单批次 T-SQL 手工脚本仅完成代码/静态审阅，上线前需在有隔离测试库时补跑。
- 上一轮 v4 实测记录（第 9 节）不能作为 v5 脚本在 MySQL / SQL Server 上已执行的证据；它只证明 v4 部分当时可用。
- 从 v4 继续升 v5：自动迁移路径已由 SQLite 与 MySQL 用例覆盖；SQLite 的“仅执行 v5 片段”未单独自动化；SQL Server 未实机。MySQL 手工脚本已从 5 表旧结构实跑并重复执行，未单独构造“已由上一版脚本升到 4”的历史库跑手工脚本。
- MySQL 8.0 系列、SQL Server 2016–2019、SQLite 3.24–3.50 未实机运行；`sqlite3.exe` CLI 未安装，SQLite 手工脚本仅通过 sqlite-jdbc 3.51.2.0 实测，未使用 `-bail` 命令行路径。
- 本轮未执行任何删除 `account` 旧列的 SQL；原预留的“v5 删旧列”确认仅存在于历史方案，实际 v5 已改为双因素认证表。

---

## 11. v6 同步记录（2026-12-28，`account_two_factor.enabled` 启停列）

### 11.1 本轮实际执行的验证

本轮在本机三个真实数据库引擎上重新执行隔离临时库测试：**MySQL 9.1.0**、**SQL Server 2022**（服务 `MSSQL$APLEAXSQL`；版本号见第 9/10 节记录）、**SQLite 3.51.2**（sqlite-jdbc 3.51.2.0 内置）。外部库用例只创建并清理随机命名的 `alogin_schema_it_*` 临时库，不触碰任何既有库；口令只从本机既有测试配置读入进程环境，不写入仓库、日志或本文。统一命令（本轮未加 `-o`，依赖走 `.mvn/settings-local.xml` 的本机只读文件镜像；外部库需要 `ALOGIN_IT_MYSQL_*` 与 `ALOGIN_IT_MSSQL_*` 环境变量）：

```bash
mvn -pl app -am -Dtest=SqliteSchemaMigrationTest,SqliteManualUpgradeScriptTest,MysqlSchemaMigrationTest,SqlServerSchemaMigrationTest,ExternalManualUpgradeScriptTest -Dsurefire.failIfNoSpecifiedTests=false test
```

实测汇总：**`Tests run: 130, Failures: 0, Errors: 0, Skipped: 5` / `BUILD SUCCESS`**。

| 测试类 | Run | Fail | Error | Skip | 覆盖 |
|---|---|---|---|---|---|
| `SqliteSchemaMigrationTest`（继承 `SchemaMigrationContract`） | 42 | 0 | 0 | 1 | 42 个用例中 1 个是 MySQL/SQL Server 专用命名锁用例，按设计跳过；其余 41 个在真实 SQLite 文件库通过 |
| `MysqlSchemaMigrationTest`（继承 `SchemaMigrationContract`） | 42 | 0 | 0 | 2 | 2 个是 SQLite 专用写锁/Hikari 用例，按设计跳过；其余 40 个在本机真实 MySQL 9.1.0 临时库通过 |
| `SqlServerSchemaMigrationTest`（继承 `SchemaMigrationContract`） | 42 | 0 | 0 | 2 | 2 个是 SQLite 专用用例，按设计跳过；其余 40 个在本机真实 SQL Server 2022 临时库通过 |
| `SqliteManualUpgradeScriptTest` | 2 | 0 | 0 | 0 | 基线 5 表 → 整份 SQLite 手工脚本 → v6；v5 库 → README §8.2 v6 片段 → v6 |
| `ExternalManualUpgradeScriptTest`（本轮新增） | 2 | 0 | 0 | 0 | MySQL 与 SQL Server 各 1 个：基线 5 表 → 整份手工脚本 → v6 并重复执行；真实 v5 结构 → 整份重跑 → v6 并重复执行 |

`SchemaMigrationContract` 在原有 36 个用例基础上新增/强化了以下 v6 实质断言，三方言全部真实执行通过：

- **新库直接到 v6**：`LATEST_SCHEMA_VERSION = 6`，新空库建表后写 `data_version=6`；`account_two_factor` 列集合为 `account, credential_id, secret_ciphertext, key_version, last_used_step, created_at, updated_at, enabled`（`enabled` 在最后），`two_factor_enrollment` 仍为原 6 列、**无** `enabled`；二次 bootstrap 不改结构和元数据。
- **真实 v5 结构升级到 v6**：用 `schema-v5/<dialect>/account_two_factor.sql` 构造版本号=5 的旧库（7 列、无 `enabled`），插入两条绑定（一条为标记行；另一条 `secret_ciphertext` 含 `0x00/0xFF`、`last_used_step=NULL`）和待确认行；bootstrap 后版本=6，原有两行的 `account/credential_id/secret_ciphertext/key_version/last_used_step/created_at/updated_at` 逐列（密文逐字节）不变，两行 `enabled` 全为 `1` 且非 NULL；`two_factor_enrollment` 结构与数据不变；旧表/回填数据不变。迁移后的归一化结构、列级元数据（列序、类型、可空、默认值、MySQL 字符集/排序规则、SQL Server 默认约束名与定义）以及命名 CHECK 约束定义与“最新 DDL 新建库”完全一致（三方言均实际比较，不是仅单测 SQLite）。
- **`enabled` 列语义**：不写 `enabled` 的插入得到 `true/1` 且非 NULL；显式 `false` 写入后读回 `false`、库内为 `0`；`UPDATE` 在 `false`/`true` 间切换正确落为 `0/1`；写 `NULL` 被 NOT NULL 拒绝且不改原值；MySQL 与 SQLite 写入 `2` 被 CHECK 拒绝且不改原值（SQL Server `BIT` 本身只存 0/1，未对其参数化越界赋值作抛错断言）；只改 `enabled` 不会删除或改动凭据密文。
- **半完成与重放幂等**：版本=5 且 `enabled` 列已存在（模拟上次 `ALTER` 成功但版本号未写入）并已有绑定为 `enabled=false`，同时挂上 `BEFORE UPDATE`/`AFTER UPDATE` 写守护触发器：bootstrap 只校验目录并补版本号到 6，不再次 `ALTER`、不触发任何 `UPDATE/DELETE`，`enabled=false` 原样保留，全部业务表行快照与列级元数据不变；再次 bootstrap 仍保留 `false`。把已完成的 v6 库版本号人为回退到 1、标记绑定置为 `enabled=false` 并挂上 `account_login_state`/`skin`/`account_two_factor` 三个写守护触发器后重放 v2→v6：全部业务数据与 `enabled=false` 不变、结构和列级元数据不变、触发器未被触发。
- **异常结构拒绝（版本不升、不在失败时半改表）**：版本=5 旧表缺 `updated_at` 且无 `enabled` → `bootstrap` 抛 `数据库结构迁移失败 [版本 6 / 双因素启停列]`，消息含 `account_two_factor`、`缺少列`、`updated_at`；版本保持 5，结构完全不变（**不会**先单独补 `enabled`），行数据不变；DBA 补回 `updated_at` 后重跑成功升到 6，原凭据与密文保留且 `enabled=1`。版本=5 旧 7 列结构缺指向 `account` 的外键 → 报同一步骤且含 `外键`，版本保持 5，**不会**先补 `enabled` 列，行数据不变；删掉错误同名表后重跑升到 6。版本=5 但 `account_two_factor` 缺失 → 直接 `migrate(connection,false)` 抛含 `缺少 account_two_factor 表，无法升级到 v6` 的异常，版本保持 5、不静默建表、`two_factor_enrollment` 数据不变；经 `bootstrap` 时沿用既有 `initializeTables` 语义先按最新 DDL 补建缺失表，再校验通过升到 6。
- **原有 v5 约定保持**：v4 库/半应用 v5（旧 7 列或最新 8 列 `account_two_factor`）可完成 v5 并由 v6 校验最后列集合；缺列、缺外键、缺主键、多余列在对应步骤被拒绝且版本不升；超前版本（现在为 `stored=7 > 6`）拒绝启动且不执行任何 DDL/回填；权限不足提示指向 `manual-upgrade.sql` 并把 `data_version.version` 置为 6。
- **SQLite 手工脚本（`SqliteManualUpgradeScriptTest`）**：从 1.8.0 基线 5 表 + 合成数据（96 账号）逐条执行整份 `SQL/migration/sqlite/manual-upgrade.sql`（仍为 14 条语句）：版本到 6、11 张表、两 v5 表空表、`account_two_factor.enabled` 为最后一列且 `NOT NULL DEFAULT 1`；归一化结构、列级元数据与自动 bootstrap 新库完全一致；`account_login_state` 96 行回填与 `skin.properties` 回填规则通过；旧列保留、`PRAGMA integrity_check=ok`、外键检查无违规。对已升级库第二次整份执行仍在第 8 条 `ALTER TABLE skin` 报 `duplicate column name: properties`，`ROLLBACK` 后重开连接核对：版本仍 6、结构与列级元数据不变、全部 11 张表行快照与失败前一致。另以真实 v5 SQLite 结构（旧 7 列 + 一条含 `0x00/0xFF` 密文的绑定行、版本 5）执行 README §8.2 的 `ALTER … ADD COLUMN enabled INTEGER NOT NULL DEFAULT 1 CHECK (enabled IN (0, 1))` + 版本置 6：旧行保留且 `enabled=1`，归一化结构与列级元数据与自动 bootstrap 新库一致，随后自动 bootstrap 幂等。
- **MySQL / SQL Server 手工脚本（`ExternalManualUpgradeScriptTest`，本轮新增）**：每条方言各创建独立临时库验证两条路径，结束后全部 DROP：
  1. **1.8.0 基线 5 表 → 整份手工脚本**：版本到 6、11 张表；`information_schema`（MySQL）/`sys.columns`、`sys.default_constraints`、`sys.check_constraints`（SQL Server）确认 `enabled` 为 `NOT NULL DEFAULT 1` 且有命名 CHECK；96 行 `account_login_state`、`skin.properties` 回填计数正确、两 v5 表为空；第二次整份执行后版本仍单行 6，全部表行快照与列级元数据不变；归一化结构、列级元数据、CHECK 约束定义与自动 bootstrap 新库完全一致。
  2. **真实 v5 结构 → 整份重跑**：构造版本 5、旧 7 列 `account_two_factor`（无 `enabled`）并含一条绑定行（`0x00/0xFF` 密文、非空时间步）；重跑整份脚本后，MySQL 第 3.6 步动态 `ALTER`（此前 `enabled` 不存在）与 SQL Server 第 3.6 步 `COL_LENGTH IS NULL` 分支实际执行，版本到 6，绑定行旧列与密文逐字节保留且 `enabled=1`；第二次重跑（MySQL 走 `DO 0`、SQL Server 跳过 `ALTER`）后版本仍 6，行快照不变；归一化结构、列级元数据、CHECK 与自动 bootstrap 新库完全一致。MySQL 由 JDBC 按 `SqlScriptSplitter` 逐条执行（`PREPARE/EXECUTE/DEALLOCATE` 与 `START TRANSACTION/COMMIT` 均在同一连接同一会话），SQL Server 由 mssql-jdbc 以单个 T-SQL 批次执行并循环 `getMoreResults()` 消费到 `getUpdateCount() == -1`。

### 11.2 本轮未验证项（如实列出）

- **MySQL 8.0 系列、SQL Server 2016–2019、SQLite 3.24–3.50 未实机运行**；本轮实机仅覆盖上表列出的 MySQL 9.1.0、SQL Server 2022、SQLite 3.51.2（sqlite-jdbc 3.51.2.0）。
- **最小权限账号未实机复测**：MySQL / SQL Server 手工脚本与自动迁移均由本机 root / sa 级别测试账号在隔离临时库执行；v6 没有新增权限种类（沿用对 `account_two_factor` 的 `ALTER` 与建表权限），但未用仅授予最小权限集的账号验证。
- **SQLite 命令行路径未运行**：本机未安装 `sqlite3.exe`，`sqlite3 -bail` / `.bail` 未直接实测；SQLite 整份手工脚本与 §8.2 v6 片段均通过 sqlite-jdbc 3.51.2.0 实测。
- **MySQL 命令行路径本轮未重跑**：`ExternalManualUpgradeScriptTest` 通过 JDBC 逐条执行 MySQL 手工脚本，未在本轮重新用 `mysql.exe < manual-upgrade.sql`（stdin）路径；SQL Server 侧未在本轮使用 `sqlcmd`（本机该工具此前不可用），使用 JDBC 单批次路径。
- **SQL Server `BIT` 越界赋值未断言抛错**：`BIT` 只能存 0/1，自动迁移契约在 SQL Server 上验证了默认 1、显式 0/1 往返、NOT NULL 与命名默认/CHECK 约束定义一致；`CHECK (enabled IN (0,1))` 拒绝 `2` 的运行时断言只在 MySQL 与 SQLite 执行。
- SQLite 的 v5→v6 补列没有做成整份脚本内的无条件 `ALTER`（SQLite 无 `ADD COLUMN IF NOT EXISTS`，无条件 `ALTER` 会与第 3.5 步新建表冲突）；它作为 README §8.2 的独立片段交付并由测试执行验证，未新增单独 SQL 文件。
- 未执行任何删除 `account` 旧列、删除 `account_two_factor` 绑定行或修改生产数据的操作；所有测试库均为测试自建的隔离临时库/文件。

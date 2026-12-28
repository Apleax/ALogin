-- ============================================================================
-- ALogin 手工迁移脚本（SQLite）：已有 1.8.0 基线表的老库 -> data_version = 6
--
-- 对应自动迁移 xyz.apleax.ALogin.SQL.Migrate.DatabaseSchemaManager 的 migrateV2 / migrateV3 / migrateV4 / migrateV5 / migrateV6。
--
-- 适用前提：
--   * 库里已存在 1.8.0 基线表：account、skin、skin_library、user_config、login_throttle；
--     account 已有 pepper_version / properties / last_login_ip / avatar 等列，skin 已有 avatar 列。
--   * 需要补齐 data_version、player_playtime、playtime_session、account_login_state、skin.properties，
--     以及 v5 的双因素认证表 account_two_factor、two_factor_enrollment；v6 为 account_two_factor 增加
--     enabled 启停列（保留绑定凭据：enabled=1 才强制 TOTP 登录，0=暂停但仍保留凭据）。
--   * 新空库不要执行本脚本：请直接执行 SQL/sqlite/*.sql（最新完整结构）。
--   * 版本说明：早先规划的 v5“删除 account 旧列”只是未落地计划，已顺延；实际 v5 = 双因素认证表，v6 = account_two_factor.enabled。
--     本脚本不删除任何 account 旧列（last_login_ip / properties / avatar 均保留）。
--
-- !! 重要：本脚本只允许成功执行一次 !!
--   SQLite 不支持 ADD COLUMN IF NOT EXISTS，纯 SQL 也无法条件化 DDL，因此第 3 步
--   `ALTER TABLE skin ADD COLUMN properties TEXT NULL` 无法写成“列已存在则跳过”。
--   （v5 的两张新表使用 CREATE TABLE IF NOT EXISTS，本身可重复执行；但整个脚本仍受第 3 步限制。）
--   * 第一次执行：全部语句成功，库升级到版本 6。
--   * 对已升级的库再次执行：会在第 3 步报 `duplicate column name: properties`。
--     - 用 sqlite3 CLI 时请加 -bail（或 .bail on）：遇错立即退出，未提交事务随连接关闭回滚，库保持原版本不变；
--     - 用 sqlite-jdbc 等逐条执行的工具：遇错即停，回滚本次事务即可，库保持原版本不变；
--     - 不要在报错后手工 COMMIT / 继续执行脚本后半段。
--   若第一次执行中途失败：脚本整体在一个事务里（BEGIN IMMEDIATE ... COMMIT），回滚后库仍是执行前的状态，
--   排除原因（文件只读、磁盘满、库被占用等）后重新执行完整脚本即可。
--   * 已经从 v1 基线成功升级到 v4 的 SQLite 库不能再整份重跑（会卡在第 3 步），
--     请只执行下方“3.5) v5”两段建表 + 把 data_version 置为最新版本（详见 README 第 8 节）。
--   * 已经用上一版脚本升到 v5 的 SQLite 库（account_two_factor 为旧 7 列、无 enabled）也不能整份重跑：
--     SQLite 无法条件化 ADD COLUMN，请只执行 README 第 8 节的 v6 片段
--     （ALTER TABLE account_two_factor ADD COLUMN enabled ... + 版本置 6）；注意先停服并备份。
--
-- 执行方式（务必先备份 .db 文件；先停掉使用该库的 ALogin 进程）：
--   sqlite3 -bail ALogin.db < manual-upgrade.sql
--   或 sqlite3 ALogin.db 后输入：.bail on  与  .read /路径/manual-upgrade.sql
--   也可用任意 SQLite 客户端（DB Browser for SQLite 等）打开目标库后执行整个脚本。
--   （要求 SQLite >= 3.24，脚本末尾的 ON CONFLICT DO UPDATE 需要；ALogin 自带 sqlite-jdbc 3.51.2.0 满足。）
--
-- 幂等性（除第 3 步外的语句本身都可重复执行）：
--   * 建表、建索引均带 IF NOT EXISTS；
--   * 回填只在目标行缺失（account_login_state）或为 NULL（skin.properties）时写入，不覆盖已有值；
--   * data_version(id=1) 用 UPSERT 置为 6，始终单行。
-- ============================================================================

BEGIN IMMEDIATE;

-- ----------------------------------------------------------------------------
-- 0) data_version：单行版本表（v1 引入）。老库原先没有此表；由脚本末尾写入 id = 1, version = 6。
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS data_version
(
    id      INTEGER NOT NULL CHECK (id = 1),
    version INTEGER NOT NULL,
    CONSTRAINT pk_data_version PRIMARY KEY (id)
);

-- ----------------------------------------------------------------------------
-- 1) v2：游玩时间表 player_playtime、playtime_session
--    （DDL 与 DatabaseSchemaManager.createPlayerPlaytimeSql / createPlaytimeSessionSql 完全一致）
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS player_playtime
(
    account     TEXT    NOT NULL,
    mc_uuid     TEXT    NOT NULL,
    playtime_ms INTEGER NOT NULL DEFAULT 0 CHECK (playtime_ms >= 0),
    updated_at  INTEGER NOT NULL,
    CONSTRAINT pk_player_playtime PRIMARY KEY (account),
    CONSTRAINT uk_player_playtime_uuid UNIQUE (mc_uuid),
    CONSTRAINT fk_player_playtime_account FOREIGN KEY (account) REFERENCES account (account)
        ON DELETE CASCADE ON UPDATE CASCADE
);

CREATE TABLE IF NOT EXISTS playtime_session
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

CREATE INDEX IF NOT EXISTS ix_playtime_session_account_time ON playtime_session (account, started_at);
CREATE INDEX IF NOT EXISTS ix_playtime_session_uuid_time ON playtime_session (mc_uuid, started_at);

-- ----------------------------------------------------------------------------
-- 2) v3：账号登录态表 account_login_state
--    （DDL 与 DatabaseSchemaManager.createAccountLoginStateSql 完全一致）
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS account_login_state
(
    account         TEXT    NOT NULL,
    last_login_ip   TEXT    NULL,
    last_login_time INTEGER NULL,
    updated_at      INTEGER NOT NULL,
    CONSTRAINT pk_account_login_state PRIMARY KEY (account),
    CONSTRAINT fk_account_login_state_account FOREIGN KEY (account) REFERENCES account (account)
        ON DELETE CASCADE ON UPDATE CASCADE
);

-- ----------------------------------------------------------------------------
-- 3) v4：skin 增加 properties 列（当前皮肤 textures 的 value/signature，从 account.properties 并回）。
--    与 DatabaseSchemaManager.alterSkinAddPropertiesSql 完全一致；SQLite 无 IF NOT EXISTS，只可成功执行一次。
-- ----------------------------------------------------------------------------
ALTER TABLE skin ADD COLUMN properties TEXT NULL;

-- ----------------------------------------------------------------------------
-- 3.5) v5：TOTP 双因素认证表 account_two_factor、two_factor_enrollment
--      （DDL 与 DatabaseSchemaManager.createAccountTwoFactorSql / createTwoFactorEnrollmentSql 完全一致）
--      两表均按 account 主键并外键引用 account(account) ON DELETE CASCADE ON UPDATE CASCADE。
--      account_two_factor 采用最新完整定义，直接包含 v6 的 enabled 列（NOT NULL DEFAULT 1 CHECK 0/1）：
--      从 1.8.0 基线整份执行一次即得到 v6 结构，不需要也不能再对本脚本新建的表无条件 ADD COLUMN enabled。
--      使用 IF NOT EXISTS，本身可重复执行；但整个脚本仍受上面第 3 步 ALTER 只可成功一次的限制。
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS account_two_factor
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
);

CREATE TABLE IF NOT EXISTS two_factor_enrollment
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
);

-- ----------------------------------------------------------------------------
-- 3.6) v6：account_two_factor.enabled 启停列说明（SQLite 无 IF NOT EXISTS，本脚本不设无条件 ALTER）
--      * 本脚本从 1.8.0 基线执行：3.5 已按最新定义建出带 enabled 的表（DEFAULT 1），无需额外 DDL；
--      * 已用上一版脚本升到 v5 的库（旧表 7 列、无 enabled）：整份重跑会先在第 3 步 ALTER skin 报重复列并回滚，
--        不能重跑；请在停服备份后执行 README 第 8 节的 v6 片段（语义与自动迁移 migrateV6 的
--        alterAccountTwoFactorAddEnabledSql 完全一致）：
--          ALTER TABLE account_two_factor ADD COLUMN enabled INTEGER NOT NULL DEFAULT 1 CHECK (enabled IN (0, 1));
--        旧 v5 表已有行取默认值 1（启用），由默认值回填、不逐行 UPDATE、不触碰凭据密文；随后把 data_version 置 6。
-- ----------------------------------------------------------------------------

-- ----------------------------------------------------------------------------
-- 4) 回填 + 写版本号（仍在同一事务内，随 COMMIT 一起生效）
-- ----------------------------------------------------------------------------

-- 4.1 登录态回填：account 全量一账号一行；空串与 NULL 都归一为 NULL；last_login_time 未知写 NULL；
--     updated_at 为回填时刻的 epoch 毫秒（UTC）。INSERT OR IGNORE 保证已有登录态行不重复插入、不覆盖。
INSERT OR IGNORE INTO account_login_state (account, last_login_ip, last_login_time, updated_at)
SELECT account, NULLIF(last_login_ip, ''), NULL, CAST((julianday('now') - 2440587.5) * 86400000 AS INTEGER)
  FROM account;

-- 4.2 皮肤属性回填：只回填 skin.properties 为 NULL 且同 mc_uuid 的 account.properties 非 NULL 的行；
--     已有非 NULL 值不覆盖，account.properties 为 NULL 时保持 NULL。
UPDATE skin
   SET properties = (SELECT a.properties FROM account a WHERE a.mc_uuid = skin.mc_uuid)
 WHERE properties IS NULL
   AND EXISTS (SELECT 1 FROM account a WHERE a.mc_uuid = skin.mc_uuid AND a.properties IS NOT NULL);

-- 4.3 data_version 置为 6：有 id=1 行则更新，没有则插入，始终只有这一行。
INSERT INTO data_version (id, version) VALUES (1, 6)
ON CONFLICT(id) DO UPDATE SET version = excluded.version;

COMMIT;

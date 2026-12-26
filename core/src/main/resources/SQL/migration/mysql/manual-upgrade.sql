-- ============================================================================
-- ALogin 手工迁移脚本（MySQL）：已有 1.8.0 基线表的老库 -> data_version = 5
--
-- 对应自动迁移 xyz.apleax.ALogin.SQL.Migrate.DatabaseSchemaManager 的 migrateV2 / migrateV3 / migrateV4 / migrateV5。
--
-- 适用前提：
--   * 库里已存在 1.8.0 基线表：account、skin、skin_library、user_config、login_throttle；
--     account 已有 pepper_version / properties / last_login_ip / avatar 等列，skin 已有 avatar 列。
--   * 需要补齐 data_version、player_playtime、playtime_session、account_login_state、skin.properties，
--     以及 v5 的双因素认证表 account_two_factor、two_factor_enrollment。
--   * 新空库不要执行本脚本：请直接执行 SQL/mysql/*.sql（最新完整结构）。
--   * 版本说明：早先规划的 v5“删除 account 旧列”只是未落地计划，已顺延；实际 v5 = 双因素认证表。
--     本脚本不删除任何 account 旧列（last_login_ip / properties / avatar 均保留）。
--
-- 执行方式（务必先备份；在目标库上下文中执行，例如）：
--   mysql --defaults-extra-file=<有 DDL 权限的账号配置文件> --default-character-set=utf8mb4 <数据库名> < manual-upgrade.sql
--   或登录后：USE <数据库名>; SOURCE /路径/manual-upgrade.sql;
--
-- 幂等性：可重复执行。
--   * 建表全部使用 CREATE TABLE IF NOT EXISTS；
--   * skin.properties 先查 information_schema，只有列不存在时才 PREPARE 执行 ALTER；
--   * 回填只在目标行缺失（account_login_state）或为 NULL（skin.properties）时写入，不覆盖已有值；
--   * data_version(id=1) 用 upsert 置为 5，始终单行。
--   * 已由上一版脚本升到 4 的库可直接重跑本脚本：已有表/列跳过，补建 v5 两表并把版本置为 5。
--
-- 事务说明：MySQL 的 DDL 会隐式提交，无法把整个脚本放进一个事务。
--   若中途失败（例如权限不足、磁盘满、被 kill），已成功的 DDL 会保留；排除原因后直接重跑本脚本即可。
--   PREPARE / EXECUTE / DEALLOCATE 为普通会话语句，不依赖 DELIMITER 或存储过程。
-- ============================================================================

-- ----------------------------------------------------------------------------
-- 0) data_version：单行版本表（v1 引入）。
--    老库原先没有此表；建好后由脚本末尾写入 id = 1, version = 5。
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `data_version`
(
    `id`      TINYINT NOT NULL COMMENT '固定为 1，只允许一行',
    `version` INT     NOT NULL COMMENT '当前已应用到的结构版本',
    PRIMARY KEY (`id`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci;

-- ----------------------------------------------------------------------------
-- 1) v2：游玩时间表 player_playtime、playtime_session
--    （DDL 与 DatabaseSchemaManager.createPlayerPlaytimeSql / createPlaytimeSessionSql 完全一致）
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `player_playtime`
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
  COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `playtime_session`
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
  COLLATE = utf8mb4_0900_ai_ci;

-- ----------------------------------------------------------------------------
-- 2) v3：账号登录态表 account_login_state
--    （DDL 与 DatabaseSchemaManager.createAccountLoginStateSql 完全一致）
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `account_login_state`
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
  COLLATE = utf8mb4_0900_ai_ci;

-- ----------------------------------------------------------------------------
-- 3) v4：skin 增加 properties 列（当前皮肤 textures 的 value/signature，从 account.properties 并回）。
--    MySQL 的 ADD COLUMN 不支持 IF NOT EXISTS，先查 information_schema，再决定是否用动态 SQL 执行；
--    列已存在时执行空操作 DO 0。列定义与 DatabaseSchemaManager.alterSkinAddPropertiesSql 完全一致。
--    依赖当前默认库：DATABASE() 必须非 NULL（执行前先 USE <数据库名> 或在命令行指定库名）。
-- ----------------------------------------------------------------------------
SET @skin_properties_exists := (
    SELECT COUNT(*)
      FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE()
       AND TABLE_NAME = 'skin'
       AND COLUMN_NAME = 'properties'
);
SET @skin_alter_sql := IF(@skin_properties_exists = 0,
    'ALTER TABLE `skin` ADD COLUMN `properties` varchar(2000) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci DEFAULT NULL COMMENT ''当前皮肤 textures 的 value/signature（原 account.properties）'' AFTER `avatar`',
    'DO 0');
PREPARE alogin_manual_upgrade_stmt FROM @skin_alter_sql;
EXECUTE alogin_manual_upgrade_stmt;
DEALLOCATE PREPARE alogin_manual_upgrade_stmt;

-- ----------------------------------------------------------------------------
-- 3.5) v5：TOTP 双因素认证表 account_two_factor、two_factor_enrollment
--      （DDL 与 DatabaseSchemaManager.createAccountTwoFactorSql / createTwoFactorEnrollmentSql 完全一致）
--      两表均按 account 主键并外键引用 account(account) ON DELETE CASCADE ON UPDATE CASCADE。
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `account_two_factor`
(
    `account`           varchar(8)     NOT NULL COMMENT '账号',
    `credential_id`     varchar(36)    NOT NULL COMMENT 'TOTP 凭据 ID',
    `secret_ciphertext` varbinary(256) NOT NULL COMMENT 'TOTP 密钥密文（不存明文）',
    `key_version`       int            NOT NULL COMMENT '加密密钥版本（正整数）',
    `last_used_step`    bigint                  DEFAULT NULL COMMENT '已成功使用的最大 TOTP 时间步，用于防重放；NULL=从未使用',
    `created_at`        bigint         NOT NULL COMMENT '创建时间（epoch 毫秒）',
    `updated_at`        bigint         NOT NULL COMMENT '更新时间（epoch 毫秒）',
    PRIMARY KEY (`account`),
    CONSTRAINT `ck_account_two_factor_key_version` CHECK (`key_version` > 0),
    CONSTRAINT `fk_account_two_factor_account` FOREIGN KEY (`account`) REFERENCES `account` (`account`)
        ON DELETE CASCADE ON UPDATE CASCADE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `two_factor_enrollment`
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
  COLLATE = utf8mb4_0900_ai_ci;

-- ----------------------------------------------------------------------------
-- 4) 回填 + 写版本号（放在同一个事务里）
-- ----------------------------------------------------------------------------
START TRANSACTION;

-- 4.1 登录态回填：account 全量一账号一行；空串与 NULL 都归一为 NULL；last_login_time 未知写 NULL；
--     updated_at 为回填时刻的 epoch 毫秒。INSERT IGNORE 保证已有登录态行不会被重复插入或覆盖。
INSERT IGNORE INTO `account_login_state` (`account`, `last_login_ip`, `last_login_time`, `updated_at`)
SELECT `account`, NULLIF(`last_login_ip`, ''), NULL, UNIX_TIMESTAMP() * 1000
  FROM `account`;

-- 4.2 皮肤属性回填：只回填 skin.properties 为 NULL 且同 mc_uuid 的 account.properties 非 NULL 的行；
--     已有非 NULL 值不覆盖，account.properties 为 NULL 时保持 NULL。
UPDATE `skin` s
  JOIN `account` a ON a.`mc_uuid` = s.`mc_uuid`
   SET s.`properties` = a.`properties`
 WHERE s.`properties` IS NULL
   AND a.`properties` IS NOT NULL;

-- 4.3 data_version 置为 5：表中有 id=1 行则更新，没有则插入，始终只有这一行。
INSERT INTO `data_version` (`id`, `version`) VALUES (1, 5)
ON DUPLICATE KEY UPDATE `version` = 5;

COMMIT;

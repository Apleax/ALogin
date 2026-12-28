-- ============================================================================
-- ALogin 手工迁移脚本（SQL Server 2016+）：已有 1.8.0 基线表的老库 -> data_version = 6
--
-- 对应自动迁移 xyz.apleax.ALogin.SQL.Migrate.DatabaseSchemaManager 的 migrateV2 / migrateV3 / migrateV4 / migrateV5 / migrateV6。
--
-- 适用前提：
--   * 库里已存在 1.8.0 基线表：account、skin、skin_library、user_config、login_throttle；
--     account 已有 pepper_version / properties / last_login_ip / avatar 等列，skin 已有 avatar 列。
--   * 需要补齐 data_version、player_playtime、playtime_session、account_login_state、skin.properties，
--     以及 v5 的双因素认证表 account_two_factor、two_factor_enrollment；v6 为 account_two_factor 增加
--     enabled 启停列（保留绑定凭据：enabled=1 才强制 TOTP 登录，0=暂停但仍保留凭据）。
--   * 新空库不要执行本脚本：请直接执行 SQL/sqlserver/*.sql（最新完整结构）。
--   * 版本说明：早先规划的 v5“删除 account 旧列”只是未落地计划，已顺延；实际 v5 = 双因素认证表，v6 = account_two_factor.enabled。
--     本脚本不删除任何 account 旧列（last_login_ip / properties / avatar 均保留）。
--
-- 执行方式（务必先备份；选中目标数据库后执行整个文件）：
--   sqlcmd -S <服务器> -U <DBA账号> -d <数据库名> -f 65001 -b -i manual-upgrade.sql
--   或用 SSMS / Azure Data Studio 打开本文件，切换到目标库后执行（整个文件是一个批次，不依赖 GO）。
--   -f 65001 表示脚本按 UTF-8 读取（注释与报错文案含中文）。
--   要求 SQL Server 2016+：DATEDIFF_BIG 为 2016 引入（THROW 需要 2012+，SYSUTCDATETIME 更早即可用）。
--   用 JDBC 执行整批时，必须循环 getMoreResults() 消费完全部结果，错误才会可靠抛出（详见 README 第 4.2、7 节）。
--
-- 对象命名：与自动迁移一致，不写死 schema；未限定的表名按调用方的默认 schema 解析（dbo 登录名即 dbo）。
--
-- 幂等性：可重复执行。
--   * 建表、加列、建索引均先查系统视图/函数（OBJECT_ID、COL_LENGTH、sys.indexes），已存在则跳过；
--   * 回填只在目标行缺失（account_login_state）或为 NULL（skin.properties）时写入，不覆盖已有值；
--   * data_version(id=1) 有则 UPDATE、无则 INSERT，始终单行。
--   * 已由上一版脚本升到 4 或 5 的库可直接重跑本脚本：已有表/列跳过（旧 v5 表缺 enabled 时由第 3.6 步补列），
--     补齐 v5/v6 并把版本置为 6。
--
-- 事务：整个脚本在一个事务里，XACT_ABORT ON + TRY/CATCH；任何一步失败都会回滚本次执行的全部改动，
--   修正原因（权限、磁盘、连接中断等）后直接重跑即可，不会留下“建了一半”的结构。
-- ============================================================================

SET NOCOUNT ON;
SET XACT_ABORT ON;

BEGIN TRY
    BEGIN TRANSACTION;

    -- ------------------------------------------------------------------------
    -- 0) data_version：单行版本表（v1 引入）。老库原先没有此表。
    -- ------------------------------------------------------------------------
    IF OBJECT_ID(N'data_version', N'U') IS NULL
    BEGIN
        CREATE TABLE data_version
        (
            id      TINYINT NOT NULL,
            version INT     NOT NULL,
            CONSTRAINT pk_data_version PRIMARY KEY (id),
            CONSTRAINT ck_data_version_single_row CHECK (id = 1)
        );
    END;

    -- ------------------------------------------------------------------------
    -- 1) v2：游玩时间表 player_playtime、playtime_session
    --    （DDL 与 DatabaseSchemaManager.createPlayerPlaytimeSql / createPlaytimeSessionSql 完全一致）
    -- ------------------------------------------------------------------------
    IF OBJECT_ID(N'player_playtime', N'U') IS NULL
    BEGIN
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
        );
    END;

    IF OBJECT_ID(N'playtime_session', N'U') IS NULL
    BEGIN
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
    END;

    -- 两个二级索引单独判断（按索引名 + 所属表），即使表已存在但索引缺失也能补齐。
    IF OBJECT_ID(N'playtime_session', N'U') IS NOT NULL
       AND NOT EXISTS (SELECT 1
                         FROM sys.indexes
                        WHERE object_id = OBJECT_ID(N'playtime_session')
                          AND name = N'ix_playtime_session_account_time')
    BEGIN
        CREATE INDEX ix_playtime_session_account_time ON playtime_session (account, started_at);
    END;

    IF OBJECT_ID(N'playtime_session', N'U') IS NOT NULL
       AND NOT EXISTS (SELECT 1
                         FROM sys.indexes
                        WHERE object_id = OBJECT_ID(N'playtime_session')
                          AND name = N'ix_playtime_session_uuid_time')
    BEGIN
        CREATE INDEX ix_playtime_session_uuid_time ON playtime_session (mc_uuid, started_at);
    END;

    -- ------------------------------------------------------------------------
    -- 2) v3：账号登录态表 account_login_state
    --    （DDL 与 DatabaseSchemaManager.createAccountLoginStateSql 完全一致）
    -- ------------------------------------------------------------------------
    IF OBJECT_ID(N'account_login_state', N'U') IS NULL
    BEGIN
        CREATE TABLE account_login_state
        (
            account         NVARCHAR(8)   NOT NULL,
            last_login_ip   NVARCHAR(100) NULL,
            last_login_time BIGINT        NULL,
            updated_at      BIGINT        NOT NULL,
            CONSTRAINT pk_account_login_state PRIMARY KEY (account),
            CONSTRAINT fk_account_login_state_account FOREIGN KEY (account) REFERENCES account (account)
                ON DELETE CASCADE ON UPDATE CASCADE
        );
    END;

    -- ------------------------------------------------------------------------
    -- 3) v4：skin 增加 properties 列（当前皮肤 textures 的 value/signature，从 account.properties 并回）。
    --    COL_LENGTH 为 NULL 说明列不存在才 ALTER；列已存在则跳过。
    --    列定义与 DatabaseSchemaManager.alterSkinAddPropertiesSql 完全一致。
    -- ------------------------------------------------------------------------
    IF OBJECT_ID(N'skin', N'U') IS NULL
    BEGIN
        ;THROW 50001, N'缺少 skin 表，无法升级到 v4：本脚本只适用于已有 1.8.0 基线表的老库（新空库请直接执行 SQL/sqlserver/*.sql）。', 1;
    END;

    IF COL_LENGTH(N'skin', N'properties') IS NULL
    BEGIN
        ALTER TABLE skin ADD properties NVARCHAR(2000) NULL;
    END;

    -- ------------------------------------------------------------------------
    -- 3.5) v5：TOTP 双因素认证表 account_two_factor、two_factor_enrollment
    --      （DDL 与 DatabaseSchemaManager.createAccountTwoFactorSql / createTwoFactorEnrollmentSql 完全一致）
    --      两表均按 account 主键并外键引用 account(account) ON DELETE CASCADE ON UPDATE CASCADE。
    --      新建的 account_two_factor 已含 v6 的 enabled 列（最新完整定义）；已存在的旧 v5 表（7 列、无 enabled）
    --      由 IF OBJECT_ID IS NULL 跳过后交给下一步 3.6 补列。
    -- ------------------------------------------------------------------------
    IF OBJECT_ID(N'account_two_factor', N'U') IS NULL
    BEGIN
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
        );
    END;

    -- ------------------------------------------------------------------------
    -- 3.6) v6：account_two_factor 增加 enabled 启停列（有行=enabled 绑定，enabled=1 才强制登录；解绑才删行）
    --      列不存在才 ALTER（3.5 按最新定义新建、或已跑过本脚本时跳过）；
    --      列定义与 DatabaseSchemaManager.alterAccountTwoFactorAddEnabledSql 完全一致：
    --      单条 ALTER 追加 NOT NULL 的 BIT 列，同时建默认约束 1 与 CHECK(0/1)；列追加在 updated_at 之后，
    --      与最新 DDL 的列顺序/默认约束名/CHECK 名一致。旧 v5 表已有行取默认值 1（启用），不逐行 UPDATE。
    --      只引用新列自身的列级约束，不在此批次后续语句里直接 SELECT/UPDATE enabled，无需 sp_executesql。
    -- ------------------------------------------------------------------------
    IF COL_LENGTH(N'account_two_factor', N'enabled') IS NULL
    BEGIN
        ALTER TABLE account_two_factor ADD enabled BIT NOT NULL CONSTRAINT df_account_two_factor_enabled DEFAULT 1 CONSTRAINT ck_account_two_factor_enabled CHECK (enabled IN (0, 1));
    END;

    IF OBJECT_ID(N'two_factor_enrollment', N'U') IS NULL
    BEGIN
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
        );
    END;

    -- ------------------------------------------------------------------------
    -- 4) 回填 + 写版本号
    -- ------------------------------------------------------------------------

    -- 4.1 登录态回填：account 全量一账号一行；空串与 NULL 都归一为 NULL；last_login_time 未知写 NULL；
    --     updated_at 为回填时刻的 epoch 毫秒（UTC，1970-01-01 起）。NOT EXISTS 保证已有登录态行不重复插入、不覆盖。
    DECLARE @alogin_now_ms BIGINT = DATEDIFF_BIG(MILLISECOND, CAST('1970-01-01T00:00:00' AS DATETIME2), SYSUTCDATETIME());

    INSERT INTO account_login_state (account, last_login_ip, last_login_time, updated_at)
    SELECT a.account, NULLIF(a.last_login_ip, N''), NULL, @alogin_now_ms
      FROM account a
     WHERE NOT EXISTS (SELECT 1 FROM account_login_state s WHERE s.account = a.account);

    -- 4.2 皮肤属性回填：只回填 skin.properties 为 NULL 且同 mc_uuid 的 account.properties 非 NULL 的行；
    --     已有非 NULL 值不覆盖，account.properties 为 NULL 时保持 NULL。
    --     注意：SQL Server 先编译整个批次再执行；本批次上面的 ALTER TABLE 刚加的 properties 列，
    --     普通 UPDATE 在同一批次编译时会报“列名 'properties' 无效”(207)，因此这里用 sp_executesql
    --     在列已存在之后再做编译执行（仍是同一会话、同一事务）。
    EXEC sys.sp_executesql N'UPDATE s
       SET s.properties = a.properties
      FROM skin s
      INNER JOIN account a ON a.mc_uuid = s.mc_uuid
     WHERE s.properties IS NULL
       AND a.properties IS NOT NULL;';

    -- 4.3 data_version 置为 6：有 id=1 行则更新，没有则插入，始终只有这一行。
    IF EXISTS (SELECT 1 FROM data_version WHERE id = 1)
        UPDATE data_version SET version = 6 WHERE id = 1;
    ELSE
        INSERT INTO data_version (id, version) VALUES (1, 6);

    COMMIT TRANSACTION;
END TRY
BEGIN CATCH
    IF @@TRANCOUNT > 0
        ROLLBACK TRANSACTION;
    THROW;
END CATCH;

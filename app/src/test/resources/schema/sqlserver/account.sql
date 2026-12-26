CREATE TABLE account
(
    id                         BIGINT         NOT NULL,
    account                    NVARCHAR(8)    NOT NULL,
    email                      NVARCHAR(255)  NOT NULL,
    nick_name                  NVARCHAR(32)   NOT NULL,
    password                   NVARCHAR(255)  NOT NULL,
    salt                       NVARCHAR(32)   NOT NULL,
    algorithm                  NVARCHAR(15)   NOT NULL,
    pepper_version             INT            NULL,
    avatar                     NVARCHAR(255)  NULL,
    mc_uuid                    NVARCHAR(38)   NOT NULL,
    premium_uuid               NVARCHAR(36)   NULL,
    premium_name               NVARCHAR(32)   NULL,
    bedrock_xuid               NVARCHAR(32)   NULL,
    bedrock_name               NVARCHAR(32)   NULL,
    properties                 NVARCHAR(2000) NULL,
    qq_account                 BIGINT         NULL,
    registration_time          BIGINT         NOT NULL,
    bind_qq_account_time       BIGINT         NULL,
    last_login_ip              NVARCHAR(100)  NULL,
    last_change_nick_name_time BIGINT         NULL,
    previous_name              NVARCHAR(32)   NULL,
    CONSTRAINT pk_account PRIMARY KEY (id),
    CONSTRAINT uk_account_nick_name UNIQUE (nick_name),
    CONSTRAINT uk_account_mc_uuid UNIQUE (mc_uuid),
    CONSTRAINT uk_account_email UNIQUE (email),
    CONSTRAINT uk_account_name UNIQUE (account)
);

-- MySQL 的唯一索引允许多个 NULL；SQL Server 的普通 UNIQUE 只允许一个 NULL，可空唯一列改用过滤唯一索引
CREATE UNIQUE INDEX ux_account_premium_uuid ON account (premium_uuid) WHERE premium_uuid IS NOT NULL;
CREATE UNIQUE INDEX ux_account_bedrock_xuid ON account (bedrock_xuid) WHERE bedrock_xuid IS NOT NULL;
CREATE UNIQUE INDEX ux_account_qq_account ON account (qq_account) WHERE qq_account IS NOT NULL;
CREATE UNIQUE INDEX ux_account_previous_name ON account (previous_name) WHERE previous_name IS NOT NULL;

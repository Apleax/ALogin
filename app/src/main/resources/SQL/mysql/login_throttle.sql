CREATE TABLE `login_throttle`
(
    `account`              varchar(8)  NOT NULL COMMENT '账号',
    `window_start`         bigint      NOT NULL COMMENT '30 分钟窗口起点(ms)',
    `fail_count`           int         NOT NULL DEFAULT '0' COMMENT '窗口内密码失败次数',
    `challenge_required`   tinyint(1)  NOT NULL DEFAULT '0' COMMENT '是否需要邮箱验证码',
    `challenge_sent_at`    bigint               DEFAULT NULL COMMENT '最近发送时间(ms)',
    `send_count`           int         NOT NULL DEFAULT '0' COMMENT '24h 内发送次数',
    `send_window_start`    bigint               DEFAULT NULL COMMENT '24h 发送窗口起点',
    `verified_until`       bigint               DEFAULT NULL COMMENT '验证码通过后的可尝试截止(ms)',
    `with_code_fail_count` int         NOT NULL DEFAULT '0' COMMENT '验证码通过后的密码失败次数',
    `locked_until`         bigint               DEFAULT NULL COMMENT '锁定截止(ms)',
    `last_fail_ip`         varchar(45)          DEFAULT NULL COMMENT '最近失败 IP',
    `updated_at`           bigint      NOT NULL COMMENT '更新时间(ms)',
    PRIMARY KEY (`account`),
    KEY `idx_locked_until` (`locked_until`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci

-- 存量库迁移（本文件的建表语句只在"表不存在"时由应用启动自动执行，见 DataBaseConfig.initializeTable）：
-- 1.8.0 之前的库没有 login_throttle 表，应用启动会自动创建；若应用使用的数据库账号没有 DDL 权限，请手工执行上面的 CREATE TABLE。
-- account 表新增的 pepper_version 列不会自动添加（表已存在时跳过），必须手工 ALTER，见 docs/升级说明-登录限流与Pepper-1.8.0.md。
-- SQL Server：按升级说明处理，本仓库不交付 SQL Server DDL。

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

-- 本文件是最新完整结构，只对"表不存在"时由启动建表执行（见 DatabaseSchemaManager.initializeTables）；
-- 1.8.0 之前的库没有 login_throttle、pepper_version 等结构时，按 docs/升级说明-登录限流与Pepper-1.8.0.md 的 1.8.0 基线升级处理。

CREATE TABLE `playtime_session`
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

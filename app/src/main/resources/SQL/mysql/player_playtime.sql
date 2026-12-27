CREATE TABLE `player_playtime`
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

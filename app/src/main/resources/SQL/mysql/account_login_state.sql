CREATE TABLE `account_login_state`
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

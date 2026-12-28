CREATE TABLE `account_two_factor`
(
    `account`           varchar(8)     NOT NULL COMMENT '账号',
    `credential_id`     varchar(36)    NOT NULL COMMENT 'TOTP 凭据 ID',
    `secret_ciphertext` varbinary(256) NOT NULL COMMENT 'TOTP 密钥密文（不存明文）',
    `key_version`       int            NOT NULL COMMENT '加密密钥版本（正整数）',
    `last_used_step`    bigint                  DEFAULT NULL COMMENT '已成功使用的最大 TOTP 时间步，用于防重放；NULL=从未使用',
    `created_at`        bigint         NOT NULL COMMENT '创建时间（epoch 毫秒）',
    `updated_at`        bigint         NOT NULL COMMENT '更新时间（epoch 毫秒）',
    `enabled`           tinyint(1)     NOT NULL DEFAULT 1 COMMENT '是否启用 TOTP 强制验证：1=启用（密码登录必须通过 TOTP），0=停用（保留绑定凭据，密码登录不强制）',
    PRIMARY KEY (`account`),
    CONSTRAINT `ck_account_two_factor_key_version` CHECK (`key_version` > 0),
    CONSTRAINT `ck_account_two_factor_enabled` CHECK (`enabled` IN (0, 1)),
    CONSTRAINT `fk_account_two_factor_account` FOREIGN KEY (`account`) REFERENCES `account` (`account`)
        ON DELETE CASCADE ON UPDATE CASCADE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci;

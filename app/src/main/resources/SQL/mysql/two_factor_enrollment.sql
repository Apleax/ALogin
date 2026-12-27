CREATE TABLE `two_factor_enrollment`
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

CREATE TABLE `skin_library`
(
    `id`         bigint                                                        NOT NULL,
    `account`    varchar(8)                                                    NOT NULL COMMENT '所属账号',
    `skin_uuid`  varchar(38)                                                   NOT NULL COMMENT 'MineSkin 返回的皮肤 UUID',
    `file_hash`  char(64)                                                      NOT NULL COMMENT '上传文件的 SHA-256 十六进制，用于同账号查重',
    `variant`    varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci DEFAULT NULL COMMENT 'CLASSIC / SLIM，存量迁移行为空',
    `skin_img`   blob                                                          NOT NULL COMMENT '64×64 皮肤原图',
    `avatar`     blob                                                          DEFAULT NULL COMMENT '16×8 头像贴图，为空时读路径现场生成',
    `properties` varchar(2000) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT 'textures 的 value/signature，切换时直接复用',
    `created_at` bigint                                                        NOT NULL COMMENT '创建时间（epoch 毫秒），衣柜按此排序',
    PRIMARY KEY (`id`),
    -- 同账号同文件只允许一条，并发上传时由唯一键兜底
    UNIQUE KEY `uk_account_hash` (`account`, `file_hash`),
    -- 同账号同纹理只允许一条，兜住"同一张图换编码再传"（字节不同但 MineSkin 返回同一 skin_uuid）
    UNIQUE KEY `uk_account_skin_uuid` (`account`, `skin_uuid`),
    KEY `idx_account_created` (`account`, `created_at`),
    CONSTRAINT `fk_library_account` FOREIGN KEY (`account`) REFERENCES `account` (`account`)
        ON DELETE CASCADE ON UPDATE CASCADE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci

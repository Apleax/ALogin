CREATE TABLE `skin`
(
    `id`        bigint                                                       NOT NULL,
    `mc_uuid`   varchar(38)                                                  NOT NULL,
    `skin_uuid` varchar(38) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
    `skin_img`  blob                                                         NOT NULL,
    -- 头像贴图缓存：16×8 PNG（左 8×8 头部正面 + 右 8×8 帽子层正面），由 skin_img 生成；为空时读路径现场生成
    `avatar`    blob                                                         DEFAULT NULL,
    `properties` varchar(2000) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci DEFAULT NULL COMMENT '当前皮肤 textures 的 value/signature（原 account.properties）',
    PRIMARY KEY (`id`) USING BTREE,
    UNIQUE KEY `fk_mc_uuid` (`mc_uuid`) USING BTREE,
    -- skin_uuid 不加唯一约束：不同玩家上传相同图片会得到相同 skin_uuid，需允许多行共享同一纹理
    KEY `idx_skin_uuid` (`skin_uuid`) USING BTREE,
    CONSTRAINT `fk_uuid` FOREIGN KEY (`mc_uuid`) REFERENCES `account` (`mc_uuid`) ON DELETE CASCADE ON UPDATE CASCADE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci

-- 本文件是最新完整结构，只对"表不存在"时由启动建表执行；
-- 1.8.0 存量库（skin 已存在、缺 properties 列）由启动迁移 v4 自动补列并回填，或由 DBA 执行 SQL/migration/<dialect>/manual-upgrade.sql。

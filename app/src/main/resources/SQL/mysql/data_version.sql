CREATE TABLE `data_version`
(
    `id`      TINYINT NOT NULL COMMENT '固定为 1，只允许一行',
    `version` INT     NOT NULL COMMENT '当前已应用到的结构版本',
    PRIMARY KEY (`id`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci;

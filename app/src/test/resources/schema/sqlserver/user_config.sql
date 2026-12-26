CREATE TABLE user_config
(
    id                 BIGINT      NOT NULL,
    account            NVARCHAR(8) NOT NULL,
    auto_login_java    BIT         NOT NULL CONSTRAINT df_user_config_auto_login_java DEFAULT 1,
    auto_login_bedrock BIT         NOT NULL CONSTRAINT df_user_config_auto_login_bedrock DEFAULT 1,
    update_time        BIGINT      NULL,
    CONSTRAINT pk_user_config PRIMARY KEY (id),
    CONSTRAINT uk_user_config_account UNIQUE (account),
    CONSTRAINT fk_user_config_account FOREIGN KEY (account) REFERENCES account (account)
        ON DELETE CASCADE ON UPDATE CASCADE
);

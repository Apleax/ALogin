CREATE TABLE user_config
(
    id                 INTEGER NOT NULL,
    account            TEXT    NOT NULL,
    auto_login_java    INTEGER NOT NULL DEFAULT 1,
    auto_login_bedrock INTEGER NOT NULL DEFAULT 1,
    update_time        INTEGER NULL,
    CONSTRAINT pk_user_config PRIMARY KEY (id),
    CONSTRAINT uk_user_config_account UNIQUE (account),
    CONSTRAINT fk_user_config_account FOREIGN KEY (account) REFERENCES account (account)
        ON DELETE CASCADE ON UPDATE CASCADE
);

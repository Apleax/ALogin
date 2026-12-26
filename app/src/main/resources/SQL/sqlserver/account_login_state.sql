CREATE TABLE account_login_state
(
    account         NVARCHAR(8)   NOT NULL,
    last_login_ip   NVARCHAR(100) NULL,
    last_login_time BIGINT        NULL,
    updated_at      BIGINT        NOT NULL,
    CONSTRAINT pk_account_login_state PRIMARY KEY (account),
    CONSTRAINT fk_account_login_state_account FOREIGN KEY (account) REFERENCES account (account)
        ON DELETE CASCADE ON UPDATE CASCADE
);

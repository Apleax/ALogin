CREATE TABLE account_login_state
(
    account         TEXT    NOT NULL,
    last_login_ip   TEXT    NULL,
    last_login_time INTEGER NULL,
    updated_at      INTEGER NOT NULL,
    CONSTRAINT pk_account_login_state PRIMARY KEY (account),
    CONSTRAINT fk_account_login_state_account FOREIGN KEY (account) REFERENCES account (account)
        ON DELETE CASCADE ON UPDATE CASCADE
);

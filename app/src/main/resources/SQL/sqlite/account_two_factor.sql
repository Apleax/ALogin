CREATE TABLE account_two_factor
(
    account           TEXT    NOT NULL,
    credential_id     TEXT    NOT NULL,
    secret_ciphertext BLOB    NOT NULL,
    key_version       INTEGER NOT NULL,
    last_used_step    INTEGER NULL,
    created_at        INTEGER NOT NULL,
    updated_at        INTEGER NOT NULL,
    enabled           INTEGER NOT NULL DEFAULT 1 CHECK (enabled IN (0, 1)),
    CONSTRAINT pk_account_two_factor PRIMARY KEY (account),
    CONSTRAINT ck_account_two_factor_key_version CHECK (key_version > 0),
    CONSTRAINT fk_account_two_factor_account FOREIGN KEY (account) REFERENCES account (account)
        ON DELETE CASCADE ON UPDATE CASCADE
);

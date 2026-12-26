CREATE TABLE two_factor_enrollment
(
    account           TEXT    NOT NULL,
    credential_id     TEXT    NOT NULL,
    secret_ciphertext BLOB    NOT NULL,
    key_version       INTEGER NOT NULL,
    expires_at        INTEGER NOT NULL,
    created_at        INTEGER NOT NULL,
    CONSTRAINT pk_two_factor_enrollment PRIMARY KEY (account),
    CONSTRAINT ck_two_factor_enrollment_key_version CHECK (key_version > 0),
    CONSTRAINT fk_two_factor_enrollment_account FOREIGN KEY (account) REFERENCES account (account)
        ON DELETE CASCADE ON UPDATE CASCADE
);

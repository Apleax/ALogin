CREATE TABLE account_two_factor
(
    account           NVARCHAR(8)    NOT NULL,
    credential_id     NVARCHAR(36)   NOT NULL,
    secret_ciphertext VARBINARY(256) NOT NULL,
    key_version       INT            NOT NULL,
    last_used_step    BIGINT         NULL,
    created_at        BIGINT         NOT NULL,
    updated_at        BIGINT         NOT NULL,
    CONSTRAINT pk_account_two_factor PRIMARY KEY (account),
    CONSTRAINT ck_account_two_factor_key_version CHECK (key_version > 0),
    CONSTRAINT fk_account_two_factor_account FOREIGN KEY (account) REFERENCES account (account)
        ON DELETE CASCADE ON UPDATE CASCADE
);

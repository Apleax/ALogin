CREATE TABLE account_two_factor
(
    account           NVARCHAR(8)    NOT NULL,
    credential_id     NVARCHAR(36)   NOT NULL,
    secret_ciphertext VARBINARY(256) NOT NULL,
    key_version       INT            NOT NULL,
    last_used_step    BIGINT         NULL,
    created_at        BIGINT         NOT NULL,
    updated_at        BIGINT         NOT NULL,
    enabled           BIT            NOT NULL CONSTRAINT df_account_two_factor_enabled DEFAULT 1 CONSTRAINT ck_account_two_factor_enabled CHECK (enabled IN (0, 1)),
    CONSTRAINT pk_account_two_factor PRIMARY KEY (account),
    CONSTRAINT ck_account_two_factor_key_version CHECK (key_version > 0),
    CONSTRAINT fk_account_two_factor_account FOREIGN KEY (account) REFERENCES account (account)
        ON DELETE CASCADE ON UPDATE CASCADE
);

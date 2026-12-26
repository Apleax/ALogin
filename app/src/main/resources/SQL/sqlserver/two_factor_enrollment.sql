CREATE TABLE two_factor_enrollment
(
    account           NVARCHAR(8)    NOT NULL,
    credential_id     NVARCHAR(36)   NOT NULL,
    secret_ciphertext VARBINARY(256) NOT NULL,
    key_version       INT            NOT NULL,
    expires_at        BIGINT         NOT NULL,
    created_at        BIGINT         NOT NULL,
    CONSTRAINT pk_two_factor_enrollment PRIMARY KEY (account),
    CONSTRAINT ck_two_factor_enrollment_key_version CHECK (key_version > 0),
    CONSTRAINT fk_two_factor_enrollment_account FOREIGN KEY (account) REFERENCES account (account)
        ON DELETE CASCADE ON UPDATE CASCADE
);

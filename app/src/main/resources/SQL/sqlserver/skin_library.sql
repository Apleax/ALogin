CREATE TABLE skin_library
(
    id         BIGINT           NOT NULL,
    account    NVARCHAR(8)      NOT NULL,
    skin_uuid  NVARCHAR(38)     NOT NULL,
    file_hash  CHAR(64)         NOT NULL,
    variant    NVARCHAR(16)     NULL,
    skin_img   VARBINARY(MAX)   NOT NULL,
    avatar     VARBINARY(MAX)   NULL,
    properties NVARCHAR(2000)   NOT NULL,
    created_at BIGINT           NOT NULL,
    CONSTRAINT pk_skin_library PRIMARY KEY (id),
    CONSTRAINT uk_skin_library_account_hash UNIQUE (account, file_hash),
    CONSTRAINT uk_skin_library_account_skin_uuid UNIQUE (account, skin_uuid),
    CONSTRAINT fk_skin_library_account FOREIGN KEY (account) REFERENCES account (account)
        ON DELETE CASCADE ON UPDATE CASCADE
);

CREATE INDEX ix_skin_library_account_created ON skin_library (account, created_at);

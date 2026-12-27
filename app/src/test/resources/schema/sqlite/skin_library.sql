CREATE TABLE skin_library
(
    id         INTEGER NOT NULL,
    account    TEXT    NOT NULL,
    skin_uuid  TEXT    NOT NULL,
    file_hash  TEXT    NOT NULL,
    variant    TEXT    NULL,
    skin_img   BLOB    NOT NULL,
    avatar     BLOB    NULL,
    properties TEXT    NOT NULL,
    created_at INTEGER NOT NULL,
    CONSTRAINT pk_skin_library PRIMARY KEY (id),
    CONSTRAINT uk_skin_library_account_hash UNIQUE (account, file_hash),
    CONSTRAINT uk_skin_library_account_skin_uuid UNIQUE (account, skin_uuid),
    CONSTRAINT fk_skin_library_account FOREIGN KEY (account) REFERENCES account (account)
        ON DELETE CASCADE ON UPDATE CASCADE
);

CREATE INDEX ix_skin_library_account_created ON skin_library (account, created_at);

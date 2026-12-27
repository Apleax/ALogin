CREATE TABLE skin
(
    id         INTEGER NOT NULL,
    mc_uuid    TEXT    NOT NULL,
    skin_uuid  TEXT    NOT NULL,
    skin_img   BLOB    NOT NULL,
    avatar     BLOB    NULL,
    properties TEXT    NULL,
    CONSTRAINT pk_skin PRIMARY KEY (id),
    CONSTRAINT uk_skin_mc_uuid UNIQUE (mc_uuid),
    CONSTRAINT fk_skin_account FOREIGN KEY (mc_uuid) REFERENCES account (mc_uuid)
        ON DELETE CASCADE ON UPDATE CASCADE
);

CREATE INDEX ix_skin_skin_uuid ON skin (skin_uuid);

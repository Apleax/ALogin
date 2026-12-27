CREATE TABLE skin
(
    id         BIGINT           NOT NULL,
    mc_uuid    NVARCHAR(38)     NOT NULL,
    skin_uuid  NVARCHAR(38)     NOT NULL,
    skin_img   VARBINARY(MAX)   NOT NULL,
    avatar     VARBINARY(MAX)   NULL,
    properties NVARCHAR(2000)   NULL,
    CONSTRAINT pk_skin PRIMARY KEY (id),
    CONSTRAINT uk_skin_mc_uuid UNIQUE (mc_uuid),
    CONSTRAINT fk_skin_account FOREIGN KEY (mc_uuid) REFERENCES account (mc_uuid)
        ON DELETE CASCADE ON UPDATE CASCADE
);

CREATE INDEX ix_skin_skin_uuid ON skin (skin_uuid);

CREATE TABLE player_playtime
(
    account     NVARCHAR(8) NOT NULL,
    mc_uuid     NVARCHAR(38) NOT NULL,
    playtime_ms BIGINT NOT NULL CONSTRAINT df_player_playtime_playtime_ms DEFAULT 0,
    updated_at  BIGINT NOT NULL,
    CONSTRAINT pk_player_playtime PRIMARY KEY (account),
    CONSTRAINT uk_player_playtime_uuid UNIQUE (mc_uuid),
    CONSTRAINT ck_player_playtime_nonnegative CHECK (playtime_ms >= 0),
    CONSTRAINT fk_player_playtime_account FOREIGN KEY (account) REFERENCES account (account)
        ON DELETE CASCADE ON UPDATE CASCADE
);

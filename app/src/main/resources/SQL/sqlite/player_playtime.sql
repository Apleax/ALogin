CREATE TABLE player_playtime
(
    account     TEXT    NOT NULL,
    mc_uuid     TEXT    NOT NULL,
    playtime_ms INTEGER NOT NULL DEFAULT 0 CHECK (playtime_ms >= 0),
    updated_at  INTEGER NOT NULL,
    CONSTRAINT pk_player_playtime PRIMARY KEY (account),
    CONSTRAINT uk_player_playtime_uuid UNIQUE (mc_uuid),
    CONSTRAINT fk_player_playtime_account FOREIGN KEY (account) REFERENCES account (account)
        ON DELETE CASCADE ON UPDATE CASCADE
);

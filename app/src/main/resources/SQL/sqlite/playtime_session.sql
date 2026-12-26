CREATE TABLE playtime_session
(
    session_id        TEXT    NOT NULL,
    account           TEXT    NOT NULL,
    mc_uuid           TEXT    NOT NULL,
    server_id         TEXT    NULL,
    started_at        INTEGER NOT NULL,
    last_heartbeat_at INTEGER NULL,
    ended_at          INTEGER NULL,
    counted_ms        INTEGER NOT NULL DEFAULT 0 CHECK (counted_ms >= 0),
    created_at        INTEGER NOT NULL,
    CONSTRAINT pk_playtime_session PRIMARY KEY (session_id),
    CONSTRAINT fk_playtime_session_account FOREIGN KEY (account) REFERENCES account (account)
        ON DELETE CASCADE ON UPDATE CASCADE
);

CREATE INDEX ix_playtime_session_account_time ON playtime_session (account, started_at);
CREATE INDEX ix_playtime_session_uuid_time ON playtime_session (mc_uuid, started_at);

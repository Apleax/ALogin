CREATE TABLE playtime_session
(
    session_id        NVARCHAR(64) NOT NULL,
    account           NVARCHAR(8)  NOT NULL,
    mc_uuid           NVARCHAR(38) NOT NULL,
    server_id         NVARCHAR(32) NULL,
    started_at        BIGINT       NOT NULL,
    last_heartbeat_at BIGINT       NULL,
    ended_at          BIGINT       NULL,
    counted_ms        BIGINT       NOT NULL CONSTRAINT df_playtime_session_counted_ms DEFAULT 0,
    created_at        BIGINT       NOT NULL,
    CONSTRAINT pk_playtime_session PRIMARY KEY (session_id),
    CONSTRAINT ck_playtime_session_counted_nonnegative CHECK (counted_ms >= 0),
    CONSTRAINT fk_playtime_session_account FOREIGN KEY (account) REFERENCES account (account)
        ON DELETE CASCADE ON UPDATE CASCADE
);

CREATE INDEX ix_playtime_session_account_time ON playtime_session (account, started_at);
CREATE INDEX ix_playtime_session_uuid_time ON playtime_session (mc_uuid, started_at);

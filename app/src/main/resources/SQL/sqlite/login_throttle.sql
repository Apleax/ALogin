CREATE TABLE login_throttle
(
    account              TEXT    NOT NULL,
    window_start         INTEGER NOT NULL,
    fail_count           INTEGER NOT NULL DEFAULT 0,
    challenge_required   INTEGER NOT NULL DEFAULT 0,
    challenge_sent_at    INTEGER NULL,
    send_count           INTEGER NOT NULL DEFAULT 0,
    send_window_start    INTEGER NULL,
    verified_until       INTEGER NULL,
    with_code_fail_count INTEGER NOT NULL DEFAULT 0,
    locked_until         INTEGER NULL,
    last_fail_ip         TEXT    NULL,
    updated_at           INTEGER NOT NULL,
    CONSTRAINT pk_login_throttle PRIMARY KEY (account)
);

CREATE INDEX ix_login_throttle_locked_until ON login_throttle (locked_until);

CREATE TABLE login_throttle
(
    account              NVARCHAR(8)  NOT NULL,
    window_start         BIGINT       NOT NULL,
    fail_count           INT          NOT NULL CONSTRAINT df_login_throttle_fail_count DEFAULT 0,
    challenge_required   BIT          NOT NULL CONSTRAINT df_login_throttle_challenge_required DEFAULT 0,
    challenge_sent_at    BIGINT       NULL,
    send_count           INT          NOT NULL CONSTRAINT df_login_throttle_send_count DEFAULT 0,
    send_window_start    BIGINT       NULL,
    verified_until       BIGINT       NULL,
    with_code_fail_count INT          NOT NULL CONSTRAINT df_login_throttle_with_code_fail_count DEFAULT 0,
    locked_until         BIGINT       NULL,
    last_fail_ip         NVARCHAR(45) NULL,
    updated_at           BIGINT       NOT NULL,
    CONSTRAINT pk_login_throttle PRIMARY KEY (account)
);

CREATE INDEX ix_login_throttle_locked_until ON login_throttle (locked_until);

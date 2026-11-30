CREATE TABLE user_login_history (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    logged_in_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    source_ip inet NOT NULL
);

CREATE INDEX user_login_history_account_time ON user_login_history(user_id, logged_in_at DESC, id DESC);

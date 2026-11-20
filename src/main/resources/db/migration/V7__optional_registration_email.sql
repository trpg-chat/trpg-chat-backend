ALTER TABLE users ALTER COLUMN email DROP NOT NULL;

ALTER TABLE users ADD CONSTRAINT users_login_identifier_check
    CHECK (email IS NOT NULL OR qq_number IS NOT NULL);

CREATE UNIQUE INDEX users_qq_login_idx ON users (qq_number) WHERE email IS NULL;

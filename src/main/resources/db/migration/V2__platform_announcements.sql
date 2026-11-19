CREATE TABLE platform_announcements (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    actor_id bigint NOT NULL REFERENCES users(id),
    title text NOT NULL,
    body text NOT NULL,
    release_version text,
    published_at timestamptz NOT NULL DEFAULT now(),
    expires_at timestamptz NOT NULL,
    withdrawn_at timestamptz
);

CREATE INDEX platform_announcements_release ON platform_announcements(release_version)
    WHERE withdrawn_at IS NULL;

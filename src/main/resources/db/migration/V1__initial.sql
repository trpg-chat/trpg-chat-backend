CREATE TABLE users (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    email text NOT NULL UNIQUE,
    password_hash text NOT NULL,
    name text NOT NULL,
    avatar_url text,
    platform_admin boolean NOT NULL DEFAULT false,
    banned boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE sessions (
    token_hash text PRIMARY KEY,
    user_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    expires_at timestamptz NOT NULL
);
CREATE INDEX sessions_user ON sessions(user_id);
CREATE TABLE password_resets (
    token_hash text PRIMARY KEY,
    user_id bigint NOT NULL UNIQUE REFERENCES users(id) ON DELETE CASCADE,
    expires_at timestamptz NOT NULL
);
CREATE TABLE servers (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name text NOT NULL,
    icon_url text,
    owner_id bigint NOT NULL REFERENCES users(id),
    disabled boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE members (
    server_id bigint NOT NULL REFERENCES servers(id) ON DELETE CASCADE,
    user_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    role text NOT NULL CHECK (role IN ('OWNER','ADMIN','MEMBER')),
    PRIMARY KEY (server_id, user_id)
);
CREATE INDEX members_user ON members(user_id);
CREATE TABLE categories (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    server_id bigint NOT NULL REFERENCES servers(id) ON DELETE CASCADE,
    name text NOT NULL,
    position integer NOT NULL,
    UNIQUE (id, server_id)
);
CREATE INDEX categories_order ON categories(server_id, position, id);
CREATE TABLE channels (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    server_id bigint NOT NULL REFERENCES servers(id) ON DELETE CASCADE,
    category_id bigint,
    name text NOT NULL,
    position integer NOT NULL,
    private_channel boolean NOT NULL DEFAULT false,
    archived boolean NOT NULL DEFAULT false,
    FOREIGN KEY (category_id, server_id) REFERENCES categories(id, server_id)
);
CREATE INDEX channels_order ON channels(server_id, category_id, position, id);
CREATE TABLE invites (
    code text PRIMARY KEY,
    server_id bigint NOT NULL REFERENCES servers(id) ON DELETE CASCADE,
    expires_at timestamptz NOT NULL
);
CREATE INDEX invites_server ON invites(server_id);
CREATE TABLE messages (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    channel_id bigint NOT NULL REFERENCES channels(id),
    author_id bigint NOT NULL REFERENCES users(id),
    body text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    edited_at timestamptz,
    deleted boolean NOT NULL DEFAULT false
);
CREATE INDEX messages_channel ON messages(channel_id, id);
CREATE TABLE reports (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    message_id bigint NOT NULL REFERENCES messages(id),
    reporter_id bigint NOT NULL REFERENCES users(id),
    body text NOT NULL,
    reason text NOT NULL,
    status text NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN','RESOLVED','DISMISSED')),
    resolution text,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE(message_id, reporter_id)
);
CREATE TABLE audit_log (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    actor_id bigint NOT NULL REFERENCES users(id),
    action text NOT NULL,
    target_type text NOT NULL,
    target_id bigint NOT NULL,
    reason text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

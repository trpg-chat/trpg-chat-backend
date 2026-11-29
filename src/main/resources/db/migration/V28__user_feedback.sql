CREATE TABLE user_feedback (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id bigint NOT NULL REFERENCES users(id),
    type text NOT NULL CHECK (type IN ('bug', 'suggestion', 'other')),
    title text NOT NULL CHECK (char_length(title) BETWEEN 1 AND 100),
    description text NOT NULL CHECK (char_length(description) BETWEEN 1 AND 4000),
    contact text CHECK (char_length(contact) BETWEEN 1 AND 120),
    submitted_at timestamptz NOT NULL DEFAULT now()
);

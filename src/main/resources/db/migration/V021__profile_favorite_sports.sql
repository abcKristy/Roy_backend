CREATE TABLE user_favorite_sports (
    user_id uuid NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    sport_key text NOT NULL REFERENCES topic_presets(key),
    PRIMARY KEY (user_id, sport_key),
    CONSTRAINT user_favorite_sports_sport_check CHECK (sport_key IN (
        'football', 'volleyball', 'basketball', 'tennis',
        'running', 'workout', 'table_tennis', 'badminton'
    ))
);

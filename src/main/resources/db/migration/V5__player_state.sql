CREATE TABLE player_state (
    guild_id BIGINT PRIMARY KEY,
    channel_id VARCHAR(32),
    volume INT NOT NULL DEFAULT 1000,
    is_paused BOOLEAN NOT NULL DEFAULT TRUE,
    repeat_track BOOLEAN NOT NULL DEFAULT FALSE,
    queue_looping BOOLEAN NOT NULL DEFAULT FALSE,
    track_fade BOOLEAN NOT NULL DEFAULT FALSE,
    current_track_json VARCHAR,
    current_position_ms BIGINT NOT NULL DEFAULT 0,
    queue_json VARCHAR NOT NULL,
    saved_at_epoch_ms BIGINT NOT NULL
);

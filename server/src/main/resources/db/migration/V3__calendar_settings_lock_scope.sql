ALTER TABLE calendar_state
    ADD COLUMN time_zone VARCHAR(64) NOT NULL DEFAULT 'UTC';

UPDATE calendar_state c
JOIN users u ON u.id = c.owner_id
SET c.time_zone = u.time_zone;

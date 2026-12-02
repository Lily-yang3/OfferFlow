ALTER TABLE outbox_events
    DROP CHECK ck_outbox_attempt,
    ADD COLUMN publish_limit INT NOT NULL DEFAULT 8,
    ADD UNIQUE KEY uk_outbox_owner_job (owner_id, job_id, id),
    ADD CONSTRAINT ck_outbox_attempt CHECK (
        attempt BETWEEN 1 AND 5 AND generation >= 0
        AND publish_limit >= 8 AND MOD(publish_limit, 8) = 0
        AND publish_attempts BETWEEN 0 AND publish_limit);

CREATE TABLE outbox_recoveries (
    event_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    job_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    publish_limit INT NOT NULL,
    previous_publish_attempts INT NOT NULL,
    previous_error VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin,
    job_version BIGINT NOT NULL,
    request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (event_id, publish_limit),
    CONSTRAINT fk_outbox_recovery_event FOREIGN KEY (owner_id, job_id, event_id) REFERENCES outbox_events (owner_id, job_id, id),
    CONSTRAINT ck_outbox_recovery_budget CHECK (
        previous_publish_attempts >= 8 AND MOD(previous_publish_attempts, 8) = 0
        AND publish_limit = previous_publish_attempts + 8 AND job_version >= 0)
);

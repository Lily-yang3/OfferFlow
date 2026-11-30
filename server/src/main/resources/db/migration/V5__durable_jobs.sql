CREATE TABLE job_input_snapshots (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    content_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    content MEDIUMTEXT NOT NULL,
    revision BIGINT NOT NULL DEFAULT 1,
    available BOOLEAN NOT NULL DEFAULT TRUE,
    created_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_job_input_owner (owner_id, id),
    UNIQUE KEY uk_job_input_content (owner_id, content_hash),
    CONSTRAINT fk_job_input_owner FOREIGN KEY (owner_id) REFERENCES users (id),
    CONSTRAINT ck_job_input_revision CHECK (revision >= 1),
    CONSTRAINT ck_job_input_json CHECK (JSON_VALID(content))
);

CREATE TABLE processing_jobs (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    operation VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    processor_version VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    input_snapshot_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    input_revision BIGINT NOT NULL,
    definition_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    state VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_processing_job_owner (owner_id, id),
    UNIQUE KEY uk_processing_job_equivalent (owner_id, operation, input_snapshot_id, processor_version),
    CONSTRAINT fk_processing_job_input FOREIGN KEY (owner_id, input_snapshot_id) REFERENCES job_input_snapshots (owner_id, id),
    CONSTRAINT ck_processing_job_state CHECK (state IN ('QUEUED', 'RUNNING', 'RETRY_WAIT', 'COMPLETED', 'FAILED', 'CANCELLED', 'EXPIRED')),
    CONSTRAINT ck_processing_job_versions CHECK (version >= 0 AND input_revision >= 1)
);

CREATE TABLE job_steps (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    job_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    step_order INT NOT NULL,
    name VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    state VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    attempt INT NOT NULL DEFAULT 0,
    max_attempts INT NOT NULL,
    generation BIGINT NOT NULL DEFAULT 0,
    worker_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    lease_until DATETIME(6),
    next_attempt_at DATETIME(6),
    result_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    result_json MEDIUMTEXT,
    last_error VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_job_step_owner (owner_id, job_id, id),
    UNIQUE KEY uk_job_step_order (job_id, step_order),
    UNIQUE KEY uk_job_step_name (job_id, name),
    UNIQUE KEY uk_job_step_result (result_id),
    KEY ix_job_expired_lease (state, lease_until),
    CONSTRAINT fk_job_step_job FOREIGN KEY (owner_id, job_id) REFERENCES processing_jobs (owner_id, id),
    CONSTRAINT ck_job_step_state CHECK (state IN ('BLOCKED', 'QUEUED', 'RUNNING', 'RETRY_WAIT', 'COMPLETED', 'FAILED', 'CANCELLED', 'EXPIRED')),
    CONSTRAINT ck_job_step_attempt CHECK (step_order BETWEEN 0 AND 7 AND max_attempts BETWEEN 1 AND 5 AND attempt BETWEEN 0 AND max_attempts AND generation >= 0),
    CONSTRAINT ck_job_step_lease CHECK (
        (state = 'RUNNING' AND worker_id IS NOT NULL AND lease_until IS NOT NULL)
        OR (state <> 'RUNNING' AND worker_id IS NULL AND lease_until IS NULL)),
    CONSTRAINT ck_job_step_result CHECK (
        (state = 'COMPLETED' AND result_id IS NOT NULL AND result_json IS NOT NULL)
        OR (state <> 'COMPLETED' AND result_id IS NULL AND result_json IS NULL)),
    CONSTRAINT ck_job_step_json CHECK (result_json IS NULL OR JSON_VALID(result_json))
);

CREATE TABLE outbox_events (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    job_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    step_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    attempt INT NOT NULL,
    state VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'PENDING',
    publish_attempts INT NOT NULL DEFAULT 0,
    generation BIGINT NOT NULL DEFAULT 0,
    publisher_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    lease_until DATETIME(6),
    available_at DATETIME(6),
    last_error VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_outbox_step_attempt (step_id, attempt),
    KEY ix_outbox_due (state, available_at, lease_until),
    CONSTRAINT fk_outbox_step FOREIGN KEY (owner_id, job_id, step_id) REFERENCES job_steps (owner_id, job_id, id),
    CONSTRAINT ck_outbox_state CHECK (state IN ('PENDING', 'PUBLISHING', 'PUBLISHED', 'FAILED')),
    CONSTRAINT ck_outbox_attempt CHECK (attempt BETWEEN 1 AND 5 AND publish_attempts BETWEEN 0 AND 8 AND generation >= 0),
    CONSTRAINT ck_outbox_lease CHECK (
        (state = 'PUBLISHING' AND publisher_id IS NOT NULL AND lease_until IS NOT NULL)
        OR (state <> 'PUBLISHING' AND publisher_id IS NULL AND lease_until IS NULL)),
    CONSTRAINT ck_outbox_available CHECK (
        (state IN ('PENDING', 'PUBLISHING') AND available_at IS NOT NULL)
        OR (state IN ('PUBLISHED', 'FAILED') AND available_at IS NULL))
);

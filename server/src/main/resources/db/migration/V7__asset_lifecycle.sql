CREATE TABLE assets (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    application_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    interview_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    file_name VARCHAR(200) NOT NULL,
    declared_content_type VARCHAR(100),
    kind VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    expected_bytes BIGINT NOT NULL,
    object_key VARCHAR(180) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    upload_state VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'WAITING',
    upload_token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin,
    received_bytes BIGINT,
    upload_failure VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin,
    verification_job_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    cleanup_job_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    delete_requested_at DATETIME(6),
    version BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    upload_expires_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_asset_owner (owner_id, id),
    UNIQUE KEY uk_asset_object (object_key),
    KEY ix_asset_interview (owner_id, application_id, interview_id, created_at DESC, id DESC),
    KEY ix_asset_abandoned (delete_requested_at, verification_job_id, upload_expires_at),
    CONSTRAINT fk_asset_interview FOREIGN KEY (owner_id, application_id, interview_id)
        REFERENCES interviews (owner_id, application_id, id),
    CONSTRAINT fk_asset_verification FOREIGN KEY (owner_id, verification_job_id)
        REFERENCES processing_jobs (owner_id, id),
    CONSTRAINT fk_asset_cleanup FOREIGN KEY (owner_id, cleanup_job_id)
        REFERENCES processing_jobs (owner_id, id),
    CONSTRAINT ck_asset_kind_size CHECK (
        expected_bytes > 0 AND
        ((kind = 'AUDIO' AND expected_bytes <= 200000000)
        OR (kind = 'IMAGE' AND expected_bytes <= 10000000)
        OR (kind = 'PDF' AND expected_bytes <= 20000000))),
    CONSTRAINT ck_asset_upload_state CHECK (upload_state IN ('WAITING', 'RECEIVING', 'STORING', 'STORED', 'FAILED')),
    CONSTRAINT ck_asset_token CHECK (
        (upload_state = 'WAITING' AND upload_token IS NULL)
        OR (upload_state <> 'WAITING' AND upload_token IS NOT NULL)),
    CONSTRAINT ck_asset_digest CHECK (
        (sha256 IS NULL AND received_bytes IS NULL)
        OR (sha256 IS NOT NULL AND received_bytes IS NOT NULL AND received_bytes = expected_bytes)),
    CONSTRAINT ck_asset_stored CHECK (upload_state NOT IN ('STORING', 'STORED') OR sha256 IS NOT NULL),
    CONSTRAINT ck_asset_version CHECK (version >= 0),
    CONSTRAINT ck_asset_expiry CHECK (upload_expires_at > created_at),
    CONSTRAINT ck_asset_deletion CHECK (
        (delete_requested_at IS NULL AND cleanup_job_id IS NULL)
        OR (delete_requested_at IS NOT NULL AND cleanup_job_id IS NOT NULL))
);

CREATE TABLE asset_runs (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    asset_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    purpose VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    run_number INT NOT NULL,
    job_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_asset_run_number (asset_id, purpose, run_number),
    UNIQUE KEY uk_asset_run_job (owner_id, job_id),
    CONSTRAINT fk_asset_run_asset FOREIGN KEY (owner_id, asset_id) REFERENCES assets (owner_id, id),
    CONSTRAINT fk_asset_run_job FOREIGN KEY (owner_id, job_id) REFERENCES processing_jobs (owner_id, id),
    CONSTRAINT ck_asset_run_purpose CHECK (purpose IN ('VERIFY', 'CLEANUP')),
    CONSTRAINT ck_asset_run_number CHECK (run_number >= 1)
);

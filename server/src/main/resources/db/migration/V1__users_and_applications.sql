CREATE TABLE users (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    username VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    password_hash VARCHAR(100) NOT NULL,
    display_name VARCHAR(80) NOT NULL,
    time_zone VARCHAR(64) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_users_username (username)
);

CREATE TABLE applications (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    company_name VARCHAR(120) NOT NULL,
    job_title VARCHAR(160) NOT NULL,
    source VARCHAR(120),
    notes VARCHAR(2000),
    follow_up_date DATE,
    stage VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    material_revision INT NOT NULL DEFAULT 1,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_application_owner (owner_id, id),
    KEY ix_application_list (owner_id, created_at DESC, id DESC),
    CONSTRAINT fk_application_owner FOREIGN KEY (owner_id) REFERENCES users (id),
    CONSTRAINT ck_application_stage CHECK (stage IN ('SAVED', 'SUBMITTED', 'INTERVIEWING', 'OFFER', 'REJECTED', 'WITHDRAWN')),
    CONSTRAINT ck_application_version CHECK (version >= 0 AND material_revision >= 1)
);

CREATE TABLE application_stage_history (
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    application_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    application_version BIGINT NOT NULL,
    from_stage VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin,
    to_stage VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    changed_at DATETIME(6) NOT NULL,
    PRIMARY KEY (owner_id, application_id, application_version),
    CONSTRAINT fk_stage_application FOREIGN KEY (owner_id, application_id) REFERENCES applications (owner_id, id),
    CONSTRAINT ck_stage_version CHECK (application_version >= 0),
    CONSTRAINT ck_stage_from CHECK (from_stage IS NULL OR from_stage IN ('SAVED', 'SUBMITTED', 'INTERVIEWING', 'OFFER', 'REJECTED', 'WITHDRAWN')),
    CONSTRAINT ck_stage_to CHECK (to_stage IN ('SAVED', 'SUBMITTED', 'INTERVIEWING', 'OFFER', 'REJECTED', 'WITHDRAWN'))
);

CREATE TABLE jd_snapshots (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    content TEXT NOT NULL,
    created_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_jd_owner (owner_id, id),
    CONSTRAINT fk_jd_owner FOREIGN KEY (owner_id) REFERENCES users (id)
);

CREATE TABLE resume_versions (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    content TEXT NOT NULL,
    created_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_resume_owner (owner_id, id),
    CONSTRAINT fk_resume_owner FOREIGN KEY (owner_id) REFERENCES users (id)
);

CREATE TABLE application_material_versions (
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    application_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision INT NOT NULL,
    jd_snapshot_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    resume_version_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (owner_id, application_id, revision),
    CONSTRAINT fk_material_application FOREIGN KEY (owner_id, application_id) REFERENCES applications (owner_id, id),
    CONSTRAINT fk_material_jd FOREIGN KEY (owner_id, jd_snapshot_id) REFERENCES jd_snapshots (owner_id, id),
    CONSTRAINT fk_material_resume FOREIGN KEY (owner_id, resume_version_id) REFERENCES resume_versions (owner_id, id),
    CONSTRAINT ck_material_revision CHECK (revision >= 1)
);

CREATE TABLE interviews (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    application_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    round_name VARCHAR(80) NOT NULL,
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    notes VARCHAR(2000),
    version BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    KEY ix_interview_application (owner_id, application_id, created_at, id),
    CONSTRAINT fk_interview_application FOREIGN KEY (owner_id, application_id) REFERENCES applications (owner_id, id),
    CONSTRAINT ck_interview_status CHECK (status IN ('PLANNED', 'COMPLETED', 'CANCELLED')),
    CONSTRAINT ck_interview_version CHECK (version >= 0)
);

CREATE TABLE idempotency_records (
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    operation VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    idempotency_key CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    result_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (owner_id, operation, idempotency_key),
    CONSTRAINT fk_idempotency_owner FOREIGN KEY (owner_id) REFERENCES users (id)
);

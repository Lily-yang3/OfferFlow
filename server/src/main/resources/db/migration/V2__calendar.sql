CREATE TABLE calendar_state (
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    revision BIGINT NOT NULL DEFAULT 0,
    time_zone_confirmed BOOLEAN NOT NULL DEFAULT FALSE,
    CONSTRAINT fk_calendar_owner FOREIGN KEY (owner_id) REFERENCES users (id),
    CONSTRAINT ck_calendar_revision CHECK (revision >= 0)
);

INSERT INTO calendar_state (owner_id) SELECT id FROM users;

ALTER TABLE interviews ADD UNIQUE KEY uk_interview_owner_application (owner_id, application_id, id);

CREATE TABLE calendar_events (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    title VARCHAR(160) NOT NULL,
    kind VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'SCHEDULED',
    starts_at DATETIME(6) NOT NULL,
    ends_at DATETIME(6) NOT NULL,
    time_zone VARCHAR(64) NOT NULL,
    application_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    interview_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    deadline_at DATETIME(6),
    notes VARCHAR(2000),
    version BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    scheduled_interview_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin
        GENERATED ALWAYS AS (CASE WHEN status = 'SCHEDULED' THEN interview_id ELSE NULL END) STORED,
    UNIQUE KEY uk_event_owner (owner_id, id),
    UNIQUE KEY uk_scheduled_interview (owner_id, scheduled_interview_id),
    KEY ix_event_range (owner_id, status, starts_at, ends_at),
    CONSTRAINT fk_event_owner FOREIGN KEY (owner_id) REFERENCES users (id),
    CONSTRAINT fk_event_application FOREIGN KEY (owner_id, application_id) REFERENCES applications (owner_id, id),
    CONSTRAINT fk_event_interview FOREIGN KEY (owner_id, application_id, interview_id)
        REFERENCES interviews (owner_id, application_id, id),
    CONSTRAINT ck_event_kind CHECK (kind IN ('INTERVIEW', 'EXAM', 'COURSE', 'PREPARATION', 'OTHER')),
    CONSTRAINT ck_event_status CHECK (status IN ('SCHEDULED', 'CANCELLED')),
    CONSTRAINT ck_event_range CHECK (starts_at < ends_at),
    CONSTRAINT ck_event_version CHECK (version >= 0),
    CONSTRAINT ck_event_interview CHECK (interview_id IS NULL OR (application_id IS NOT NULL AND kind IN ('INTERVIEW', 'EXAM'))),
    CONSTRAINT ck_event_deadline CHECK (deadline_at IS NULL OR (kind = 'PREPARATION' AND ends_at <= deadline_at))
);

CREATE TABLE availability_windows (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    title VARCHAR(160) NOT NULL,
    starts_at DATETIME(6) NOT NULL,
    ends_at DATETIME(6) NOT NULL,
    time_zone VARCHAR(64) NOT NULL,
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'SCHEDULED',
    version BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    KEY ix_window_range (owner_id, status, starts_at, ends_at),
    CONSTRAINT fk_window_owner FOREIGN KEY (owner_id) REFERENCES users (id),
    CONSTRAINT ck_window_range CHECK (starts_at < ends_at),
    CONSTRAINT ck_window_status CHECK (status IN ('SCHEDULED', 'CANCELLED')),
    CONSTRAINT ck_window_version CHECK (version >= 0)
);

CREATE TABLE interview_reminder_settings (
    interview_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    application_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    one_hour BOOLEAN NOT NULL DEFAULT FALSE,
    one_day BOOLEAN NOT NULL DEFAULT FALSE,
    version BIGINT NOT NULL DEFAULT 0,
    updated_at DATETIME(6) NOT NULL,
    CONSTRAINT fk_reminder_settings_interview FOREIGN KEY (owner_id, application_id, interview_id)
        REFERENCES interviews (owner_id, application_id, id),
    CONSTRAINT ck_reminder_settings_version CHECK (version >= 0)
);

CREATE TABLE interview_reminders (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    application_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    interview_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    event_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    event_version BIGINT NOT NULL,
    settings_version BIGINT NOT NULL,
    offset_minutes INT NOT NULL,
    starts_at DATETIME(6) NOT NULL,
    due_at DATETIME(6) NOT NULL,
    state VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    generation BIGINT NOT NULL DEFAULT 0,
    version BIGINT NOT NULL DEFAULT 0,
    job_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    problem VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin,
    generated_at DATETIME(6),
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_reminder_owner (owner_id, id),
    UNIQUE KEY uk_reminder_schedule (owner_id, event_id, event_version, offset_minutes),
    KEY ix_reminder_due (state, due_at, id),
    CONSTRAINT fk_reminder_interview FOREIGN KEY (owner_id, application_id, interview_id)
        REFERENCES interviews (owner_id, application_id, id),
    CONSTRAINT fk_reminder_event FOREIGN KEY (owner_id, event_id) REFERENCES calendar_events (owner_id, id),
    CONSTRAINT fk_reminder_job FOREIGN KEY (owner_id, job_id) REFERENCES processing_jobs (owner_id, id),
    CONSTRAINT ck_reminder_offset CHECK (offset_minutes IN (60, 1440)),
    CONSTRAINT ck_reminder_versions CHECK (event_version >= 0 AND settings_version >= 0 AND generation >= 0 AND version >= 0),
    CONSTRAINT ck_reminder_state CHECK (state IN ('PENDING', 'QUEUED', 'GENERATED', 'DISABLED', 'SUPERSEDED', 'INACTIVE', 'COALESCED', 'EXPIRED', 'FAILED')),
    CONSTRAINT ck_reminder_problem CHECK (
        (state = 'FAILED' AND problem IS NOT NULL AND problem IN ('DISPATCH_FAILED', 'EXECUTION_FAILED', 'INPUT_UNAVAILABLE', 'INVALID_RESULT'))
        OR (state <> 'FAILED' AND problem IS NULL)),
    CONSTRAINT ck_reminder_generated CHECK (
        (state = 'GENERATED' AND generated_at IS NOT NULL AND job_id IS NOT NULL)
        OR (state <> 'GENERATED' AND generated_at IS NULL)),
    CONSTRAINT ck_reminder_queued CHECK (state NOT IN ('QUEUED', 'FAILED') OR job_id IS NOT NULL),
    CONSTRAINT ck_reminder_due CHECK (due_at = DATE_SUB(starts_at, INTERVAL offset_minutes MINUTE))
);

CREATE TABLE reminder_runs (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    reminder_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    generation BIGINT NOT NULL,
    job_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_reminder_run_generation (owner_id, reminder_id, generation),
    UNIQUE KEY uk_reminder_run_job (owner_id, job_id),
    CONSTRAINT fk_reminder_run_reminder FOREIGN KEY (owner_id, reminder_id) REFERENCES interview_reminders (owner_id, id),
    CONSTRAINT fk_reminder_run_job FOREIGN KEY (owner_id, job_id) REFERENCES processing_jobs (owner_id, id),
    CONSTRAINT ck_reminder_run_generation CHECK (generation >= 0)
);

CREATE TABLE notifications (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    reminder_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    application_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    interview_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    event_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    event_version BIGINT NOT NULL,
    company_name VARCHAR(120) NOT NULL,
    round_name VARCHAR(80) NOT NULL,
    event_title VARCHAR(160) NOT NULL,
    starts_at DATETIME(6) NOT NULL,
    due_at DATETIME(6) NOT NULL,
    offset_minutes INT NOT NULL,
    created_at DATETIME(6) NOT NULL,
    read_at DATETIME(6),
    UNIQUE KEY uk_notification_reminder (owner_id, reminder_id),
    KEY ix_notification_page (owner_id, created_at DESC, id DESC),
    KEY ix_notification_unread (owner_id, read_at),
    CONSTRAINT fk_notification_reminder FOREIGN KEY (owner_id, reminder_id) REFERENCES interview_reminders (owner_id, id),
    CONSTRAINT fk_notification_interview FOREIGN KEY (owner_id, application_id, interview_id)
        REFERENCES interviews (owner_id, application_id, id),
    CONSTRAINT fk_notification_event FOREIGN KEY (owner_id, event_id) REFERENCES calendar_events (owner_id, id),
    CONSTRAINT ck_notification_offset CHECK (offset_minutes IN (60, 1440)),
    CONSTRAINT ck_notification_times CHECK (due_at <= created_at AND created_at < starts_at AND (read_at IS NULL OR read_at >= created_at))
);

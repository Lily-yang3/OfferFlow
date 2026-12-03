CREATE TABLE plan_drafts (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    analysis_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    input_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    proposal_action_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    analysis_version BIGINT NOT NULL,
    input_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    sources_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    sources_json TEXT,
    calendar_revision BIGINT NOT NULL,
    actions_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    body_json MEDIUMTEXT,
    revision BIGINT NOT NULL DEFAULT 0,
    state VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'DRAFT',
    redacted_at DATETIME(6),
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_plan_owner (owner_id, id),
    KEY ix_plan_analysis (owner_id, analysis_id, created_at DESC, id DESC),
    CONSTRAINT fk_plan_input FOREIGN KEY (owner_id, analysis_id, input_id)
        REFERENCES agent_inputs (owner_id, run_id, id),
    CONSTRAINT fk_plan_action FOREIGN KEY (owner_id, analysis_id, proposal_action_id)
        REFERENCES agent_actions (owner_id, run_id, id),
    CONSTRAINT ck_plan_versions CHECK (revision >= 0 AND analysis_version >= 0 AND calendar_revision >= 0),
    CONSTRAINT ck_plan_state CHECK (state IN ('DRAFT', 'REJECTED', 'SUBMITTED', 'SOURCE_UNAVAILABLE')),
    CONSTRAINT ck_plan_json CHECK ((body_json IS NULL OR JSON_VALID(body_json))
        AND (sources_json IS NULL OR JSON_VALID(sources_json))),
    CONSTRAINT ck_plan_redaction CHECK (
        (redacted_at IS NULL AND body_json IS NOT NULL AND sources_json IS NOT NULL)
        OR (redacted_at IS NOT NULL AND body_json IS NULL AND sources_json IS NULL AND state = 'SOURCE_UNAVAILABLE'))
);

CREATE TABLE plan_confirmations (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    plan_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    plan_revision BIGINT NOT NULL,
    input_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    input_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    sources_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    calendar_revision BIGINT NOT NULL,
    actions_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    consumed_at DATETIME(6),
    invalidated_at DATETIME(6),
    created_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_confirmation_plan (owner_id, plan_id, id),
    CONSTRAINT fk_confirmation_plan FOREIGN KEY (owner_id, plan_id) REFERENCES plan_drafts (owner_id, id),
    CONSTRAINT ck_confirmation_versions CHECK (plan_revision >= 0 AND calendar_revision >= 0),
    CONSTRAINT ck_confirmation_expiry CHECK (expires_at > created_at),
    CONSTRAINT ck_confirmation_consumed CHECK (consumed_at IS NULL OR (consumed_at >= created_at AND consumed_at < expires_at))
);

CREATE TABLE plan_submissions (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    plan_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    confirmation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    state VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    attempt_token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    lease_until DATETIME(6) NOT NULL,
    result_json TEXT,
    problem VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_submission_owner (owner_id, id),
    CONSTRAINT fk_submission_confirmation FOREIGN KEY (owner_id, plan_id, confirmation_id)
        REFERENCES plan_confirmations (owner_id, plan_id, id),
    CONSTRAINT ck_submission_state CHECK (
        (state = 'PROCESSING' AND result_json IS NULL AND problem IS NULL)
        OR (state = 'COMPLETED' AND result_json IS NOT NULL AND problem IS NULL)
        OR (state = 'FAILED' AND result_json IS NULL AND problem IS NOT NULL)),
    CONSTRAINT ck_submission_json CHECK (result_json IS NULL OR JSON_VALID(result_json))
);

CREATE TABLE plan_resources (
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    plan_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    item_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    event_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    generated_title_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    generated_notes_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    task_edited_content_retained BOOLEAN NOT NULL DEFAULT FALSE,
    event_edited_content_retained BOOLEAN NOT NULL DEFAULT FALSE,
    notification_edited_content_retained INT NOT NULL DEFAULT 0,
    redacted_at DATETIME(6),
    PRIMARY KEY (owner_id, plan_id, item_id),
    UNIQUE KEY uk_plan_task (owner_id, task_id),
    UNIQUE KEY uk_plan_event (owner_id, event_id),
    CONSTRAINT fk_plan_resource_plan FOREIGN KEY (owner_id, plan_id) REFERENCES plan_drafts (owner_id, id),
    CONSTRAINT fk_plan_resource_task FOREIGN KEY (owner_id, task_id) REFERENCES learning_tasks (owner_id, id),
    CONSTRAINT fk_plan_resource_event FOREIGN KEY (owner_id, event_id) REFERENCES calendar_events (owner_id, id),
    CONSTRAINT ck_plan_retained_notices CHECK (notification_edited_content_retained >= 0)
);

ALTER TABLE calendar_events
    ADD reminder_one_hour BOOLEAN NOT NULL DEFAULT FALSE,
    ADD reminder_one_day BOOLEAN NOT NULL DEFAULT FALSE,
    ADD reminder_settings_version BIGINT NOT NULL DEFAULT 0,
    ADD CONSTRAINT ck_event_reminder_version CHECK (reminder_settings_version >= 0);

ALTER TABLE interview_reminders
    MODIFY interview_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin;

ALTER TABLE notifications
    MODIFY interview_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin;

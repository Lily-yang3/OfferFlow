CREATE TABLE learning_questions (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    question VARCHAR(2000) NOT NULL,
    original_answer MEDIUMTEXT NOT NULL,
    source VARCHAR(2000),
    application_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    interview_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    version BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_question_owner (owner_id, id),
    KEY ix_question_page (owner_id, created_at, id),
    CONSTRAINT fk_question_owner FOREIGN KEY (owner_id) REFERENCES users (id),
    CONSTRAINT fk_question_application FOREIGN KEY (owner_id, application_id) REFERENCES applications (owner_id, id),
    CONSTRAINT fk_question_interview FOREIGN KEY (owner_id, application_id, interview_id)
        REFERENCES interviews (owner_id, application_id, id),
    CONSTRAINT ck_question_interview CHECK (interview_id IS NULL OR application_id IS NOT NULL),
    CONSTRAINT ck_question_version CHECK (version >= 0)
);

CREATE TABLE learning_answer_revisions (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    question_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision BIGINT NOT NULL,
    answer MEDIUMTEXT NOT NULL,
    notes VARCHAR(2000),
    created_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_answer_revision (owner_id, question_id, revision),
    CONSTRAINT fk_answer_question FOREIGN KEY (owner_id, question_id) REFERENCES learning_questions (owner_id, id),
    CONSTRAINT ck_answer_revision CHECK (revision >= 1)
);

CREATE TABLE learning_tasks (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    title VARCHAR(160) NOT NULL,
    notes VARCHAR(2000),
    application_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    question_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'PENDING',
    version BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_task_owner (owner_id, id),
    KEY ix_task_page (owner_id, created_at, id),
    KEY ix_task_status (owner_id, status, created_at, id),
    CONSTRAINT fk_task_owner FOREIGN KEY (owner_id) REFERENCES users (id),
    CONSTRAINT fk_task_application FOREIGN KEY (owner_id, application_id) REFERENCES applications (owner_id, id),
    CONSTRAINT fk_task_question FOREIGN KEY (owner_id, question_id) REFERENCES learning_questions (owner_id, id),
    CONSTRAINT ck_task_status CHECK (status IN ('PENDING', 'IN_PROGRESS', 'COMPLETED', 'CANCELLED')),
    CONSTRAINT ck_task_version CHECK (version >= 0)
);

CREATE TABLE learning_task_completions (
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    task_version BIGINT NOT NULL,
    actual_minutes INT,
    notes VARCHAR(2000),
    completed_at DATETIME(6) NOT NULL,
    PRIMARY KEY (owner_id, task_id, task_version),
    CONSTRAINT fk_completion_task FOREIGN KEY (owner_id, task_id) REFERENCES learning_tasks (owner_id, id),
    CONSTRAINT ck_completion_version CHECK (task_version >= 1),
    CONSTRAINT ck_completion_minutes CHECK (actual_minutes IS NULL OR actual_minutes BETWEEN 1 AND 10080)
);

ALTER TABLE calendar_events
    ADD COLUMN learning_task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    ADD COLUMN scheduled_task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin
        GENERATED ALWAYS AS (CASE WHEN status = 'SCHEDULED' THEN learning_task_id ELSE NULL END) STORED,
    ADD UNIQUE KEY uk_scheduled_task (owner_id, scheduled_task_id),
    ADD CONSTRAINT fk_event_task FOREIGN KEY (owner_id, learning_task_id) REFERENCES learning_tasks (owner_id, id),
    ADD CONSTRAINT ck_event_task CHECK (learning_task_id IS NULL OR (kind = 'PREPARATION' AND interview_id IS NULL));

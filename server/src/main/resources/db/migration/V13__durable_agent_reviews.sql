CREATE TABLE agent_runs (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    application_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    interview_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    model_version VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    scenario VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    input_revision INT NOT NULL DEFAULT 0,
    execution_sequence INT NOT NULL DEFAULT 0,
    action_sequence INT NOT NULL DEFAULT 0,
    tool_calls INT NOT NULL DEFAULT 0,
    active_millis BIGINT NOT NULL DEFAULT 0,
    held_millis BIGINT NOT NULL DEFAULT 0,
    unknown_millis BIGINT NOT NULL DEFAULT 0,
    problem VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin,
    cancelled_at DATETIME(6),
    redacted_at DATETIME(6),
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_agent_owner (owner_id, id),
    KEY ix_agent_interview (owner_id, application_id, interview_id, created_at DESC, id DESC),
    CONSTRAINT fk_agent_interview FOREIGN KEY (owner_id, application_id, interview_id)
        REFERENCES interviews (owner_id, application_id, id),
    CONSTRAINT ck_agent_model CHECK (model_version = 'demo-agent-v1'),
    CONSTRAINT ck_agent_scenario CHECK (scenario IN (
        'SUCCESS', 'REPAIR_ONCE', 'INVALID_RESPONSE', 'TIMEOUT_UNKNOWN', 'LOOP_MODELS', 'LOOP_TOOLS', 'SLOW_SUCCESS')),
    CONSTRAINT ck_agent_versions CHECK (version >= 0 AND input_revision >= 0 AND execution_sequence >= 0),
    CONSTRAINT ck_agent_limits CHECK (tool_calls BETWEEN 0 AND 20 AND action_sequence BETWEEN 0 AND 28
        AND active_millis >= 0 AND held_millis >= 0 AND unknown_millis BETWEEN 0 AND active_millis
        AND active_millis + held_millis <= 180000)
);

CREATE TABLE agent_inputs (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    run_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision INT NOT NULL,
    content_json TEXT,
    content_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_agent_input_revision (owner_id, run_id, revision),
    UNIQUE KEY uk_agent_input_run (owner_id, run_id, id),
    CONSTRAINT fk_agent_input_run FOREIGN KEY (owner_id, run_id) REFERENCES agent_runs (owner_id, id),
    CONSTRAINT ck_agent_input_revision CHECK (revision > 0),
    CONSTRAINT ck_agent_input_json CHECK (content_json IS NULL OR JSON_VALID(content_json))
);

CREATE TABLE agent_sources (
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    run_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    input_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    asset_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    asset_version BIGINT NOT NULL,
    document_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    revision_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    required_source BOOLEAN NOT NULL,
    PRIMARY KEY (owner_id, input_id, asset_id),
    KEY ix_agent_source_asset (owner_id, asset_id, run_id),
    CONSTRAINT fk_agent_source_input FOREIGN KEY (owner_id, run_id, input_id) REFERENCES agent_inputs (owner_id, run_id, id),
    CONSTRAINT fk_agent_source_asset FOREIGN KEY (owner_id, asset_id) REFERENCES assets (owner_id, id),
    CONSTRAINT fk_agent_source_document FOREIGN KEY (owner_id, document_id, asset_id)
        REFERENCES evidence_documents (owner_id, id, asset_id),
    CONSTRAINT fk_agent_source_revision FOREIGN KEY (owner_id, revision_id, document_id)
        REFERENCES evidence_revisions (owner_id, id, document_id),
    CONSTRAINT ck_agent_source_revision CHECK ((document_id IS NULL AND revision_id IS NULL)
        OR (document_id IS NOT NULL AND revision_id IS NOT NULL)),
    CONSTRAINT ck_agent_source_version CHECK (asset_version >= 0)
);

CREATE TABLE agent_executions (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    run_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    input_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    sequence INT NOT NULL,
    job_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_agent_execution_sequence (owner_id, run_id, sequence),
    UNIQUE KEY uk_agent_execution_job (owner_id, job_id),
    UNIQUE KEY uk_agent_execution_run (owner_id, run_id, id),
    CONSTRAINT fk_agent_execution_input FOREIGN KEY (owner_id, run_id, input_id) REFERENCES agent_inputs (owner_id, run_id, id),
    CONSTRAINT fk_agent_execution_job FOREIGN KEY (owner_id, job_id) REFERENCES processing_jobs (owner_id, id),
    CONSTRAINT ck_agent_execution_sequence CHECK (sequence > 0)
);

ALTER TABLE usage_reservations
    MODIFY parse_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    ADD agent_run_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    ADD call_index INT NOT NULL DEFAULT 0,
    DROP INDEX uk_usage_execution,
    ADD UNIQUE KEY uk_usage_execution (owner_id, step_id, generation, call_index),
    ADD UNIQUE KEY uk_usage_agent_call (owner_id, agent_run_id, call_index),
    ADD CONSTRAINT fk_usage_agent FOREIGN KEY (owner_id, agent_run_id) REFERENCES agent_runs (owner_id, id),
    ADD CONSTRAINT ck_usage_subject CHECK (
        (parse_id IS NOT NULL AND agent_run_id IS NULL AND call_index = 0)
        OR (parse_id IS NULL AND agent_run_id IS NOT NULL AND call_index BETWEEN 1 AND 8));

CREATE TABLE usage_concurrency_scopes (
    scope_key VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    slot_limit INT NOT NULL,
    CONSTRAINT ck_usage_slot_limit CHECK (slot_limit > 0)
);

CREATE TABLE usage_execution_slots (
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    job_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    step_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    generation BIGINT NOT NULL,
    worker_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    runtime_token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY (owner_id, step_id, generation),
    CONSTRAINT fk_usage_slot_step FOREIGN KEY (owner_id, job_id, step_id) REFERENCES job_steps (owner_id, job_id, id),
    CONSTRAINT ck_usage_slot_generation CHECK (generation > 0)
);

CREATE TABLE usage_slot_recoveries (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    job_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    step_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    generation BIGINT NOT NULL,
    worker_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    job_version BIGINT NOT NULL,
    runtime_token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    process_id BIGINT NOT NULL,
    process_started_at VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    basis VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_usage_slot_recovery (owner_id, step_id, generation),
    CONSTRAINT fk_usage_recovery_step FOREIGN KEY (owner_id, job_id, step_id) REFERENCES job_steps (owner_id, job_id, id),
    CONSTRAINT ck_usage_recovery_basis CHECK (basis = 'LOCAL_OS_LOCK_AND_PROCESS_EXIT')
);

CREATE TABLE agent_actions (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    run_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    execution_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    input_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    sequence INT NOT NULL,
    kind VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    name VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    parent_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    tool_index INT,
    step_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    generation BIGINT NOT NULL,
    worker_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    reservation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    state VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_json TEXT,
    response_json MEDIUMTEXT,
    summary VARCHAR(500),
    problem VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin,
    allowance_millis BIGINT NOT NULL,
    elapsed_millis BIGINT,
    started_at DATETIME(6) NOT NULL,
    finished_at DATETIME(6),
    UNIQUE KEY uk_agent_action_sequence (owner_id, run_id, sequence),
    UNIQUE KEY uk_agent_action_run (owner_id, run_id, id),
    KEY ix_agent_action_input (owner_id, input_id, sequence),
    KEY ix_agent_action_parent (owner_id, parent_id, tool_index),
    CONSTRAINT fk_agent_action_run FOREIGN KEY (owner_id, run_id) REFERENCES agent_runs (owner_id, id),
    CONSTRAINT fk_agent_action_execution FOREIGN KEY (owner_id, run_id, execution_id)
        REFERENCES agent_executions (owner_id, run_id, id),
    CONSTRAINT fk_agent_action_input FOREIGN KEY (owner_id, run_id, input_id) REFERENCES agent_inputs (owner_id, run_id, id),
    CONSTRAINT fk_agent_action_parent FOREIGN KEY (owner_id, run_id, parent_id) REFERENCES agent_actions (owner_id, run_id, id),
    CONSTRAINT fk_agent_action_reservation FOREIGN KEY (reservation_id) REFERENCES usage_reservations (id),
    CONSTRAINT ck_agent_action_kind CHECK ((kind = 'MODEL' AND parent_id IS NULL AND tool_index IS NULL AND reservation_id IS NOT NULL)
        OR (kind = 'TOOL' AND parent_id IS NOT NULL AND tool_index BETWEEN 0 AND 4 AND reservation_id IS NULL)),
    CONSTRAINT ck_agent_action_state CHECK (state IN ('STARTED', 'COMPLETED', 'REJECTED', 'UNKNOWN')),
    CONSTRAINT ck_agent_action_json CHECK ((request_json IS NULL OR JSON_VALID(request_json))
        AND (response_json IS NULL OR JSON_VALID(response_json))),
    CONSTRAINT ck_agent_action_time CHECK (allowance_millis BETWEEN 1 AND 30000
        AND (elapsed_millis IS NULL OR elapsed_millis BETWEEN 0 AND allowance_millis)),
    CONSTRAINT ck_agent_action_sequence CHECK (sequence BETWEEN 1 AND 28 AND generation > 0)
);

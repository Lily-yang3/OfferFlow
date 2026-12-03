CREATE TABLE analysis_event_cursors (
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    run_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    sequence BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (owner_id, run_id),
    CONSTRAINT fk_analysis_cursor_run FOREIGN KEY (owner_id, run_id)
        REFERENCES agent_runs (owner_id, id) ON DELETE CASCADE,
    CONSTRAINT ck_analysis_cursor CHECK (sequence >= 0)
);

-- Existing runs have no reconstructed history. Their first post-migration change starts at one.
INSERT INTO analysis_event_cursors (owner_id, run_id) SELECT owner_id, id FROM agent_runs;

CREATE TABLE analysis_events (
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    run_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    sequence BIGINT NOT NULL,
    phase VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    run_version BIGINT NOT NULL,
    job_version BIGINT NOT NULL,
    execution_sequence INT NOT NULL,
    input_revision INT NOT NULL,
    action_sequence INT NOT NULL,
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (owner_id, run_id, sequence),
    CONSTRAINT fk_analysis_event_cursor FOREIGN KEY (owner_id, run_id)
        REFERENCES analysis_event_cursors (owner_id, run_id) ON DELETE CASCADE,
    CONSTRAINT ck_analysis_event_versions CHECK (sequence > 0 AND run_version >= 0 AND job_version >= 0
        AND execution_sequence > 0 AND input_revision > 0 AND action_sequence BETWEEN 0 AND 28),
    CONSTRAINT ck_analysis_event_phase CHECK (phase IN (
        'EXECUTION_QUEUED', 'RUN_CHANGED', 'RUN_CANCELLED', 'MODEL_STARTED', 'TOOL_STARTED',
        'MODEL_COMPLETED', 'TOOL_COMPLETED', 'MODEL_REJECTED', 'TOOL_REJECTED', 'ACTION_UNKNOWN',
        'PROBLEM_RECORDED', 'JOB_QUEUED', 'JOB_RUNNING', 'JOB_RETRY_WAIT', 'JOB_COMPLETED',
        'JOB_FAILED', 'JOB_CANCELLED', 'JOB_EXPIRED', 'DISPATCH_CHANGED', 'USAGE_CHANGED'))
);

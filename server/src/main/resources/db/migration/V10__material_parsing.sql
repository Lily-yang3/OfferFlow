CREATE TABLE material_parses (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    asset_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    root_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    previous_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    job_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source_version BIGINT NOT NULL,
    source_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    media_json TEXT NOT NULL,
    scenario VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    processor_version VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    quote_json TEXT NOT NULL,
    problem VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin,
    created_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_parse_owner_asset (owner_id, id, asset_id),
    UNIQUE KEY uk_parse_owner_job (owner_id, id, job_id),
    UNIQUE KEY uk_parse_job (owner_id, job_id),
    UNIQUE KEY uk_parse_successor (owner_id, previous_id),
    KEY ix_parse_asset (owner_id, asset_id, created_at DESC, id DESC),
    KEY ix_parse_root (owner_id, root_id),
    CONSTRAINT fk_parse_asset FOREIGN KEY (owner_id, asset_id) REFERENCES assets (owner_id, id),
    CONSTRAINT fk_parse_job FOREIGN KEY (owner_id, job_id) REFERENCES processing_jobs (owner_id, id),
    CONSTRAINT fk_parse_root FOREIGN KEY (owner_id, root_id, asset_id) REFERENCES material_parses (owner_id, id, asset_id),
    CONSTRAINT fk_parse_previous FOREIGN KEY (owner_id, previous_id, asset_id) REFERENCES material_parses (owner_id, id, asset_id),
    CONSTRAINT ck_parse_version CHECK (source_version >= 0),
    CONSTRAINT ck_parse_json CHECK (JSON_VALID(media_json) AND JSON_VALID(quote_json)),
    CONSTRAINT ck_parse_scenario CHECK (scenario IN ('SUCCESS', 'RATE_LIMIT_ONCE', 'TIMEOUT_UNKNOWN', 'INVALID_RESPONSE')),
    CONSTRAINT ck_parse_demo CHECK (processor_version = 'demo-v1'),
    CONSTRAINT ck_parse_lineage CHECK ((previous_id IS NULL AND root_id IS NULL)
        OR (previous_id IS NOT NULL AND previous_id <> id AND root_id IS NOT NULL AND root_id <> id)),
    CONSTRAINT ck_parse_problem CHECK (problem IS NULL OR problem IN (
        'RATE_LIMITED', 'TIMEOUT_UNKNOWN', 'INVALID_RESPONSE', 'MISSING_CHUNKS', 'BUDGET_EXCEEDED',
        'PRICE_UNKNOWN', 'SOURCE_UNAVAILABLE', 'DISPATCH_FAILED', 'EXECUTION_FAILED', 'INPUT_UNAVAILABLE'))
);

CREATE TABLE usage_budgets (
    budget_key VARCHAR(120) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    limit_micros BIGINT NOT NULL,
    held_micros BIGINT NOT NULL DEFAULT 0,
    settled_micros BIGINT NOT NULL DEFAULT 0,
    call_limit INT NOT NULL,
    calls INT NOT NULL DEFAULT 0,
    CONSTRAINT fk_usage_budget_owner FOREIGN KEY (owner_id) REFERENCES users (id),
    CONSTRAINT ck_usage_budget_amount CHECK (
        limit_micros >= 0 AND held_micros >= 0 AND settled_micros >= 0
        AND held_micros + settled_micros <= limit_micros),
    CONSTRAINT ck_usage_budget_calls CHECK (call_limit > 0 AND calls BETWEEN 0 AND call_limit)
);

CREATE TABLE usage_reservations (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    parse_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    job_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    step_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    generation BIGINT NOT NULL,
    worker_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    attempt INT NOT NULL,
    global_key VARCHAR(120) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    owner_key VARCHAR(120) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_key VARCHAR(120) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    currency VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    price_version VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    unit_price_micros BIGINT NOT NULL,
    maximum_units BIGINT NOT NULL,
    reserved_micros BIGINT NOT NULL,
    state VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    actual_units BIGINT,
    settled_micros BIGINT,
    problem VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin,
    created_at DATETIME(6) NOT NULL,
    settled_at DATETIME(6),
    UNIQUE KEY uk_usage_execution (owner_id, step_id, generation),
    KEY ix_usage_parse (owner_id, parse_id),
    CONSTRAINT fk_usage_parse FOREIGN KEY (owner_id, parse_id, job_id) REFERENCES material_parses (owner_id, id, job_id),
    CONSTRAINT fk_usage_step FOREIGN KEY (owner_id, job_id, step_id) REFERENCES job_steps (owner_id, job_id, id),
    CONSTRAINT fk_usage_global FOREIGN KEY (global_key) REFERENCES usage_budgets (budget_key),
    CONSTRAINT fk_usage_owner FOREIGN KEY (owner_key) REFERENCES usage_budgets (budget_key),
    CONSTRAINT fk_usage_request FOREIGN KEY (request_key) REFERENCES usage_budgets (budget_key),
    CONSTRAINT ck_usage_quote CHECK (
        currency = 'DEMO_CREDIT' AND price_version = 'demo-units-v1' AND unit_price_micros = 1000000
        AND maximum_units BETWEEN 1 AND 100 AND reserved_micros = unit_price_micros * maximum_units),
    CONSTRAINT ck_usage_execution CHECK (generation > 0 AND attempt BETWEEN 1 AND 5),
    CONSTRAINT ck_usage_settlement CHECK (
        (state IN ('RESERVED', 'UNKNOWN') AND actual_units IS NULL AND settled_micros IS NULL AND settled_at IS NULL)
        OR (state = 'SETTLED' AND actual_units IS NOT NULL AND actual_units BETWEEN 0 AND maximum_units
            AND settled_micros IS NOT NULL AND settled_micros = actual_units * unit_price_micros AND settled_at IS NOT NULL)),
    CONSTRAINT ck_usage_problem CHECK (problem IS NULL OR problem IN ('RATE_LIMITED', 'TIMEOUT_UNKNOWN', 'INVALID_RESPONSE', 'MISSING_CHUNKS'))
);

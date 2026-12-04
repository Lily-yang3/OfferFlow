ALTER TABLE material_parses
    DROP CHECK ck_parse_provider,
    DROP CHECK ck_parse_problem,
    ADD CONSTRAINT ck_parse_provider CHECK ((
        processor_version = 'demo-v1'
        OR (processor_version = 'openai-file-v1' AND scenario = 'SUCCESS'
            AND JSON_UNQUOTE(JSON_EXTRACT(quote_json, '$.currency')) = 'USD'
            AND JSON_UNQUOTE(JSON_EXTRACT(quote_json, '$.scope')) IN ('openai', 'openai-loopback'))
        OR (processor_version = 'dmxapi-audio-v1' AND scenario = 'SUCCESS'
            AND JSON_UNQUOTE(JSON_EXTRACT(quote_json, '$.currency')) = 'CNY'
            AND JSON_UNQUOTE(JSON_EXTRACT(quote_json, '$.scope')) IN ('dmxapi', 'dmxapi-loopback'))) IS TRUE),
    ADD CONSTRAINT ck_parse_problem CHECK (problem IS NULL OR problem IN (
        'RATE_LIMITED', 'TIMEOUT_UNKNOWN', 'INVALID_RESPONSE', 'MISSING_CHUNKS', 'BUDGET_EXCEEDED',
        'PRICE_UNKNOWN', 'SOURCE_UNAVAILABLE', 'DISPATCH_FAILED', 'EXECUTION_FAILED', 'INPUT_UNAVAILABLE',
        'PROVIDER_DISABLED', 'REFUSED', 'REJECTED', 'INPUT_TOO_LARGE', 'UNSUPPORTED_MEDIA', 'USAGE_UNAVAILABLE',
        'CREDENTIAL_UNAVAILABLE'));

ALTER TABLE usage_reservations
    DROP CHECK ck_usage_quote,
    DROP CHECK ck_usage_problem,
    ADD CONSTRAINT ck_usage_quote CHECK (
        ((currency = 'DEMO_CREDIT' AND price_version = 'demo-units-v1' AND unit_price_micros = 1000000
                AND maximum_units BETWEEN 1 AND 100)
            OR (currency = 'USD' AND price_version REGEXP '^openai-[0-9a-f]{40}$'
                AND unit_price_micros = 1 AND maximum_units BETWEEN 1 AND 1000000000000)
            OR (currency = 'CNY' AND price_version REGEXP '^dmxapi-[0-9a-f]{40}$'
                AND unit_price_micros = 1 AND maximum_units BETWEEN 1 AND 1000000000000))
        AND reserved_micros = unit_price_micros * maximum_units),
    ADD CONSTRAINT ck_usage_problem CHECK (problem IS NULL OR problem IN (
        'RATE_LIMITED', 'TIMEOUT_UNKNOWN', 'INVALID_RESPONSE', 'MISSING_CHUNKS', 'BUDGET_EXCEEDED',
        'PROVIDER_DISABLED', 'SOURCE_UNAVAILABLE', 'REFUSED', 'REJECTED', 'INPUT_TOO_LARGE', 'UNSUPPORTED_MEDIA',
        'USAGE_UNAVAILABLE', 'CREDENTIAL_UNAVAILABLE'));

ALTER TABLE evidence_revisions
    DROP CHECK ck_evidence_revision_origin,
    ADD CONSTRAINT ck_evidence_revision_origin CHECK (
        (simulated = TRUE AND processor_version = 'demo-v1')
        OR (simulated IN (FALSE, TRUE) AND processor_version IN ('openai-file-v1', 'dmxapi-audio-v1')));

ALTER TABLE agent_runs
    DROP CHECK ck_agent_model,
    ADD CONSTRAINT ck_agent_model CHECK ((
        (model_version = 'demo-agent-v1' AND quote_json IS NULL)
        OR (model_version = 'openai-review-v1' AND scenario = 'SUCCESS'
            AND quote_json IS NOT NULL AND JSON_VALID(quote_json)
            AND JSON_UNQUOTE(JSON_EXTRACT(quote_json, '$.currency')) = 'USD'
            AND JSON_UNQUOTE(JSON_EXTRACT(quote_json, '$.scope')) IN ('openai', 'openai-loopback'))
        OR (model_version = 'dmxapi-review-v1' AND scenario = 'SUCCESS'
            AND quote_json IS NOT NULL AND JSON_VALID(quote_json)
            AND JSON_UNQUOTE(JSON_EXTRACT(quote_json, '$.currency')) = 'CNY'
            AND JSON_UNQUOTE(JSON_EXTRACT(quote_json, '$.scope')) IN ('dmxapi', 'dmxapi-loopback'))) IS TRUE);

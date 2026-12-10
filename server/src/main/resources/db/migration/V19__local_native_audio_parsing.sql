ALTER TABLE material_parses
    DROP CHECK ck_parse_provider,
    ADD CONSTRAINT ck_parse_provider CHECK ((
        processor_version = 'demo-v1'
        OR (processor_version = 'openai-file-v1' AND scenario = 'SUCCESS'
            AND JSON_UNQUOTE(JSON_EXTRACT(quote_json, '$.currency')) = 'USD'
            AND JSON_UNQUOTE(JSON_EXTRACT(quote_json, '$.scope')) IN ('openai', 'openai-loopback'))
        OR (processor_version = 'dmxapi-audio-v1' AND scenario = 'SUCCESS'
            AND JSON_UNQUOTE(JSON_EXTRACT(quote_json, '$.currency')) = 'CNY'
            AND JSON_UNQUOTE(JSON_EXTRACT(quote_json, '$.scope')) IN ('dmxapi', 'dmxapi-loopback'))
        OR (processor_version = 'apple-speech-v1' AND scenario = 'SUCCESS'
            AND JSON_UNQUOTE(JSON_EXTRACT(quote_json, '$.currency')) = 'LOCAL_NO_FEE'
            AND JSON_UNQUOTE(JSON_EXTRACT(quote_json, '$.scope')) = 'apple-local-asr'
            AND JSON_EXTRACT(quote_json, '$.unit_price_micros') = 0
            AND JSON_EXTRACT(quote_json, '$.maximum_units') = 1)) IS TRUE);

ALTER TABLE usage_reservations
    DROP CHECK ck_usage_quote,
    ADD CONSTRAINT ck_usage_quote CHECK (
        ((currency = 'DEMO_CREDIT' AND price_version = 'demo-units-v1' AND unit_price_micros = 1000000
                AND maximum_units BETWEEN 1 AND 100)
            OR (currency = 'USD' AND price_version REGEXP '^openai-[0-9a-f]{40}$'
                AND unit_price_micros = 1 AND maximum_units BETWEEN 1 AND 1000000000000)
            OR (currency = 'CNY' AND price_version REGEXP '^dmxapi-[0-9a-f]{40}$'
                AND unit_price_micros = 1 AND maximum_units BETWEEN 1 AND 1000000000000)
            OR (currency = 'LOCAL_NO_FEE' AND price_version REGEXP '^local-[0-9a-f]{40}$'
                AND unit_price_micros = 0 AND maximum_units = 1 AND agent_run_id IS NULL))
        AND reserved_micros = unit_price_micros * maximum_units);

ALTER TABLE evidence_revisions
    DROP CHECK ck_evidence_revision_origin,
    ADD CONSTRAINT ck_evidence_revision_origin CHECK (
        (simulated = TRUE AND processor_version = 'demo-v1')
        OR (simulated IN (FALSE, TRUE) AND processor_version IN ('openai-file-v1', 'dmxapi-audio-v1'))
        OR (simulated = FALSE AND processor_version = 'apple-speech-v1'));

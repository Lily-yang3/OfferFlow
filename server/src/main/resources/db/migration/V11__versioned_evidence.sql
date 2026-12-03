CREATE TABLE evidence_documents (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    asset_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_evidence_document_asset (owner_id, asset_id),
    UNIQUE KEY uk_evidence_document_owner_asset (owner_id, id, asset_id),
    CONSTRAINT fk_evidence_document_asset FOREIGN KEY (owner_id, asset_id) REFERENCES assets (owner_id, id),
    CONSTRAINT ck_evidence_document_version CHECK (version >= 0)
);

CREATE TABLE evidence_revisions (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    document_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    asset_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    parse_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    version BIGINT NOT NULL,
    previous_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    source_version BIGINT NOT NULL,
    source_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    processor_version VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    simulated BOOLEAN NOT NULL,
    checkpoint_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    content_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    change_kind VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    reason VARCHAR(500) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_evidence_revision_version (owner_id, document_id, version),
    UNIQUE KEY uk_evidence_revision_document (owner_id, id, document_id),
    UNIQUE KEY uk_evidence_revision_source (owner_id, id, document_id, parse_id),
    UNIQUE KEY uk_evidence_revision_successor (owner_id, previous_id),
    KEY ix_evidence_revision_history (owner_id, document_id, created_at DESC, id DESC),
    CONSTRAINT fk_evidence_revision_document FOREIGN KEY (owner_id, document_id, asset_id)
        REFERENCES evidence_documents (owner_id, id, asset_id),
    CONSTRAINT fk_evidence_revision_parse FOREIGN KEY (owner_id, parse_id, asset_id)
        REFERENCES material_parses (owner_id, id, asset_id),
    CONSTRAINT fk_evidence_revision_previous FOREIGN KEY (owner_id, previous_id, document_id)
        REFERENCES evidence_revisions (owner_id, id, document_id),
    CONSTRAINT ck_evidence_revision_version CHECK (version > 0 AND source_version >= 0),
    CONSTRAINT ck_evidence_revision_lineage CHECK (
        (version = 1 AND previous_id IS NULL) OR (version > 1 AND previous_id IS NOT NULL AND previous_id <> id)),
    CONSTRAINT ck_evidence_revision_origin CHECK (simulated = TRUE AND processor_version = 'demo-v1'),
    CONSTRAINT ck_evidence_revision_change CHECK (change_kind IN ('PARSE_IMPORT', 'MANUAL_EDIT')),
    CONSTRAINT ck_evidence_revision_reason CHECK (CHAR_LENGTH(TRIM(reason)) BETWEEN 1 AND 500)
);

CREATE TABLE evidence_fragments (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    document_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    asset_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    parse_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    segment_id VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    position INT NOT NULL,
    start_millis BIGINT,
    end_millis BIGINT,
    page INT,
    UNIQUE KEY uk_evidence_fragment_segment (owner_id, document_id, parse_id, segment_id),
    UNIQUE KEY uk_evidence_fragment_position (owner_id, document_id, parse_id, position),
    UNIQUE KEY uk_evidence_fragment_source (owner_id, id, document_id, parse_id),
    CONSTRAINT fk_evidence_fragment_document FOREIGN KEY (owner_id, document_id, asset_id)
        REFERENCES evidence_documents (owner_id, id, asset_id),
    CONSTRAINT fk_evidence_fragment_parse FOREIGN KEY (owner_id, parse_id, asset_id)
        REFERENCES material_parses (owner_id, id, asset_id),
    CONSTRAINT ck_evidence_fragment_position CHECK (position BETWEEN 1 AND 100),
    CONSTRAINT ck_evidence_fragment_location CHECK (
        (start_millis IS NULL AND end_millis IS NULL)
        OR (start_millis IS NOT NULL AND end_millis IS NOT NULL AND start_millis >= 0 AND end_millis > start_millis)),
    CONSTRAINT ck_evidence_fragment_page CHECK (page IS NULL OR (page > 0 AND start_millis IS NULL))
);

CREATE TABLE evidence_bodies (
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    document_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    parse_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    evidence_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    content TEXT NOT NULL,
    unrecognized BOOLEAN NOT NULL,
    PRIMARY KEY (owner_id, revision_id, evidence_id),
    CONSTRAINT fk_evidence_body_revision FOREIGN KEY (owner_id, revision_id, document_id, parse_id)
        REFERENCES evidence_revisions (owner_id, id, document_id, parse_id),
    CONSTRAINT fk_evidence_body_fragment FOREIGN KEY (owner_id, evidence_id, document_id, parse_id)
        REFERENCES evidence_fragments (owner_id, id, document_id, parse_id),
    CONSTRAINT ck_evidence_body_content CHECK (
        (unrecognized = TRUE AND CHAR_LENGTH(content) = 0)
        OR (unrecognized = FALSE AND CHAR_LENGTH(TRIM(content)) BETWEEN 1 AND 2000))
);

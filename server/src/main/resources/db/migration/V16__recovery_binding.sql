CREATE TABLE recovery_binding (
    singleton_id TINYINT NOT NULL PRIMARY KEY,
    instance_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    journal_schema VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    applied_sequence BIGINT NOT NULL DEFAULT 0,
    generation BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT ck_recovery_singleton CHECK (singleton_id = 1),
    CONSTRAINT ck_recovery_sequence CHECK (applied_sequence >= 0 AND generation >= 0),
    CONSTRAINT ck_recovery_binding CHECK (
        (instance_id IS NULL AND journal_schema IS NULL AND applied_sequence = 0 AND generation = 0)
        OR (instance_id IS NOT NULL AND journal_schema IS NOT NULL)
    )
) ENGINE=InnoDB;

INSERT INTO recovery_binding (singleton_id) VALUES (1);

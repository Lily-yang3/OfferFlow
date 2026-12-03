CREATE TABLE recovery_instances (
    instance_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    database_name VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    format_version TINYINT NOT NULL DEFAULT 1,
    state ENUM('READY', 'BACKUP', 'RESTORING') NOT NULL,
    generation BIGINT NOT NULL DEFAULT 0,
    sequence_no BIGINT NOT NULL DEFAULT 0,
    operation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    backup_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    backup_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    restored_objects_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    updated_at DATETIME(6) NOT NULL,
    CONSTRAINT ck_recovery_format CHECK (format_version = 1),
    CONSTRAINT ck_recovery_clock CHECK (generation >= 0 AND sequence_no >= 0),
    CONSTRAINT ck_recovery_operation CHECK (
        (state = 'READY' AND operation_id IS NULL AND backup_id IS NULL AND backup_sha256 IS NULL AND restored_objects_sha256 IS NULL)
        OR (state = 'BACKUP' AND operation_id IS NOT NULL AND backup_id IS NULL AND backup_sha256 IS NULL AND restored_objects_sha256 IS NULL)
        OR (state = 'RESTORING' AND operation_id IS NOT NULL AND backup_id IS NOT NULL AND backup_sha256 IS NOT NULL)
    )
) ENGINE=InnoDB;

CREATE TABLE recovery_backups (
    instance_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    backup_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    sequence_no BIGINT NOT NULL,
    generation BIGINT NOT NULL,
    database_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    objects_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (instance_id, backup_id),
    CONSTRAINT fk_recovery_backup_instance FOREIGN KEY (instance_id) REFERENCES recovery_instances(instance_id),
    CONSTRAINT ck_recovery_backup_clock CHECK (sequence_no >= 0 AND generation >= 0)
) ENGINE=InnoDB;

CREATE TABLE recovery_deletions (
    instance_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    asset_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    sequence_no BIGINT NOT NULL,
    requested_at DATETIME(6) NOT NULL,
    PRIMARY KEY (instance_id, asset_id),
    UNIQUE KEY uq_recovery_sequence (instance_id, sequence_no),
    CONSTRAINT fk_recovery_instance FOREIGN KEY (instance_id) REFERENCES recovery_instances(instance_id),
    CONSTRAINT ck_recovery_deletion_sequence CHECK (sequence_no > 0)
) ENGINE=InnoDB;

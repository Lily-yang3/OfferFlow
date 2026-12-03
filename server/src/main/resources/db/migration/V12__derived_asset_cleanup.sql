ALTER TABLE assets
    ADD COLUMN derived_purged_at DATETIME(6),
    ADD CONSTRAINT ck_asset_derived_cleanup CHECK (derived_purged_at IS NULL OR delete_requested_at IS NOT NULL),
    ADD KEY ix_asset_derived_cleanup (derived_purged_at, delete_requested_at, id);

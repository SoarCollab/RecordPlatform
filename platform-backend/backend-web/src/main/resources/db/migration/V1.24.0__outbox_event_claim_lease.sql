ALTER TABLE `outbox_event`
    ADD COLUMN `claim_token` VARCHAR(64) DEFAULT NULL COMMENT 'Claim owner token for multi-instance exclusivity' AFTER `status`,
    ADD COLUMN `claimed_at`  DATETIME    DEFAULT NULL COMMENT 'Timestamp when event was claimed' AFTER `claim_token`,
    ADD COLUMN `lease_until` DATETIME    DEFAULT NULL COMMENT 'Lease expiration timestamp for crash recovery' AFTER `claimed_at`,
    ADD INDEX `idx_tenant_status_lease` (`tenant_id`, `status`, `lease_until`);

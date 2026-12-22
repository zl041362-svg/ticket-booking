-- Run once on a newly provisioned, isolated, already migrated local demo database.
-- Refuse registration on the shared integration port or a populated business database.
-- Batch execution without --force aborts on a failed check before the first DDL.
SET @m5_guard = JSON_EXTRACT(IF(
    REGEXP_LIKE(DATABASE(), '^m5demo[a-z0-9]{4,12}$', 'c')
    AND @@port BETWEEN 33570 AND 33599
    AND NOT EXISTS (SELECT 1 FROM ticket_orders)
    AND NOT EXISTS (SELECT 1 FROM accounts WHERE role='TOURIST')
    AND NOT EXISTS (SELECT 1 FROM flyway_schema_history WHERE success=0)
    AND (SELECT MAX(CAST(version AS UNSIGNED)) FROM flyway_schema_history) IN (18,19,20,21,22,23),
    'true', 'invalid demo database'), '$');

CREATE TABLE m5_demo_identity (
    purpose VARCHAR(32) PRIMARY KEY,
    server_uuid CHAR(36) NOT NULL,
    schema_name VARCHAR(32) NOT NULL,
    server_port INT NOT NULL,
    CHECK (purpose='M5_DEMO_ONLY')
);
INSERT INTO m5_demo_identity
SELECT 'M5_DEMO_ONLY', @@server_uuid, DATABASE(), @@port
WHERE DATABASE() REGEXP '^m5demo[a-z0-9]{4,12}$' AND @@port BETWEEN 33570 AND 33599
  AND NOT EXISTS (SELECT 1 FROM ticket_orders)
  AND NOT EXISTS (SELECT 1 FROM accounts WHERE role='TOURIST')
  AND EXISTS (SELECT 1 FROM flyway_schema_history WHERE version='18' AND success=1);

CREATE TABLE m5_demo_batches (
    batch VARCHAR(12) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    scenario VARCHAR(16) NOT NULL,
    anchor_at DATETIME NOT NULL,
    digest CHAR(64) NOT NULL,
    manifest JSON NOT NULL,
    created_utc DATETIME(6) NOT NULL
);

CREATE TABLE session_quota_events (
    id BIGINT NOT NULL AUTO_INCREMENT,
    session_id BIGINT NOT NULL,
    event_kind VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    occurred_at_utc DATETIME(6) NOT NULL,
    capacity INT NOT NULL,
    reserved_count INT NOT NULL,
    sold_count INT NOT NULL,
    command_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    actor_ref VARCHAR(64) NULL,
    reason VARCHAR(255) NULL,
    opening_session_id BIGINT GENERATED ALWAYS AS (
        CASE WHEN event_kind IN ('BASELINE', 'CREATED') THEN session_id END
    ) STORED,
    PRIMARY KEY (id),
    CONSTRAINT fk_quota_events_session FOREIGN KEY (session_id) REFERENCES visit_sessions (id),
    CONSTRAINT uk_quota_events_opening UNIQUE (opening_session_id),
    CONSTRAINT uk_quota_events_command UNIQUE (session_id, command_id),
    CONSTRAINT ck_quota_events_balance CHECK (
        capacity >= 0 AND reserved_count >= 0 AND sold_count >= 0
        AND capacity - reserved_count - sold_count >= 0
    ),
    CONSTRAINT ck_quota_events_kind CHECK (
        (event_kind IN ('BASELINE', 'CREATED') AND command_id IS NULL)
        OR (event_kind = 'CAPACITY_ADJUSTED' AND command_id IS NOT NULL
            AND actor_ref IS NOT NULL AND reason IS NOT NULL)
    ),
    INDEX ix_quota_events_as_of (session_id, occurred_at_utc, id)
) ENGINE = InnoDB DEFAULT CHARACTER SET = utf8mb4;

INSERT INTO session_quota_events (
    session_id, event_kind, occurred_at_utc, capacity, reserved_count, sold_count
)
SELECT id, 'BASELINE', UTC_TIMESTAMP(6), capacity, reserved_count, sold_count
FROM visit_sessions;

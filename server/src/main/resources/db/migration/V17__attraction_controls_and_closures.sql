CREATE TABLE attraction_controls (
    attraction_id BIGINT PRIMARY KEY,
    version BIGINT NOT NULL DEFAULT 0,
    FOREIGN KEY (attraction_id) REFERENCES attractions(id) ON DELETE CASCADE
) ENGINE=InnoDB;

-- Also covers direct inserts by legacy fixture loaders.
CREATE TRIGGER initialize_attraction_control AFTER INSERT ON attractions
FOR EACH ROW INSERT INTO attraction_controls(attraction_id) VALUES (NEW.id);

INSERT INTO attraction_controls(attraction_id)
SELECT a.id FROM attractions a LEFT JOIN attraction_controls c ON a.id=c.attraction_id
WHERE c.attraction_id IS NULL;

CREATE TABLE attraction_closures (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    attraction_id BIGINT NOT NULL,
    kind VARCHAR(24) NOT NULL,
    starts_at DATETIME(6) NOT NULL COMMENT '北京时间',
    ends_at DATETIME(6) NOT NULL COMMENT '北京时间',
    published_at_utc DATETIME(6) NOT NULL,
    reopened_at_utc DATETIME(6),
    reason VARCHAR(255) NOT NULL,
    notice VARCHAR(1024) NOT NULL,
    version BIGINT NOT NULL,
    FOREIGN KEY (attraction_id) REFERENCES attraction_controls(attraction_id),
    UNIQUE (attraction_id,version),
    INDEX ix_closure_window(attraction_id,ends_at,starts_at),
    CHECK (kind IN ('SALES_PAUSE','TEMPORARY_CLOSURE')),
    CHECK (starts_at < ends_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE closure_events (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    closure_id BIGINT NOT NULL,
    event_kind VARCHAR(16) NOT NULL,
    actor_ref VARCHAR(64) NOT NULL,
    request_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    occurred_at_utc DATETIME(6) NOT NULL,
    snapshot JSON NOT NULL,
    FOREIGN KEY (closure_id) REFERENCES attraction_closures(id),
    UNIQUE(actor_ref,request_id),
    UNIQUE(closure_id,event_kind),
    CHECK (event_kind IN ('PUBLISHED','REOPENED','ENDED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

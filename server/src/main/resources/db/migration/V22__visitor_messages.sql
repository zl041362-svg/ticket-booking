CREATE TABLE visitor_message_settings (
    singleton_id TINYINT PRIMARY KEY CHECK (singleton_id = 1),
    activated_at_utc DATETIME(6) NOT NULL
) ENGINE=InnoDB;

INSERT INTO visitor_message_settings VALUES (1, UTC_TIMESTAMP(6));

CREATE TABLE visitor_message_tasks (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    order_id BIGINT NOT NULL,
    message_type VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source_type VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source_key VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source_id BIGINT,
    event_at_utc DATETIME(6) NOT NULL,
    state VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at_utc DATETIME(6) NOT NULL,
    last_error VARCHAR(255),
    FOREIGN KEY (order_id) REFERENCES ticket_orders(id),
    UNIQUE (order_id, message_type, source_type, source_key),
    INDEX ix_visitor_task_due (state, next_attempt_at_utc, id),
    CHECK (source_key <> ''),
    CHECK (state IN ('PENDING','SENT','SKIPPED')),
    CHECK (attempts >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE visitor_messages (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    task_id BIGINT NOT NULL UNIQUE,
    account_id BIGINT NOT NULL,
    order_id BIGINT NOT NULL,
    message_type VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source_type VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source_key VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    title VARCHAR(120) NOT NULL,
    content VARCHAR(1500) NOT NULL,
    target VARCHAR(12) NOT NULL,
    created_at_utc DATETIME(6) NOT NULL,
    read_at_utc DATETIME(6),
    FOREIGN KEY (task_id) REFERENCES visitor_message_tasks(id),
    FOREIGN KEY (order_id, account_id) REFERENCES ticket_orders(id, account_id),
    UNIQUE (account_id, order_id, message_type, source_type, source_key),
    INDEX ix_visitor_message_page (account_id, created_at_utc DESC, id DESC),
    INDEX ix_visitor_message_unread (account_id, read_at_utc),
    CHECK (target IN ('ORDER','TICKET')),
    CHECK (source_key <> '')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE INDEX ix_order_transition_message ON order_state_transitions(event_kind, recorded_at_utc, id);

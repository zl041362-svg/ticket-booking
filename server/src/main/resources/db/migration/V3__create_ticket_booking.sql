CREATE TABLE accounts (
    id BIGINT NOT NULL AUTO_INCREMENT,
    username VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    password_hash VARCHAR(160) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    role VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_accounts_username UNIQUE (username),
    CONSTRAINT ck_accounts_role CHECK (role IN ('TOURIST', 'ADMIN'))
) ENGINE = InnoDB DEFAULT CHARACTER SET = utf8mb4;

CREATE TABLE account_sessions (
    token_hash BINARY(32) NOT NULL,
    account_id BIGINT NOT NULL,
    expires_at_utc DATETIME(6) NOT NULL,
    revoked_at_utc DATETIME(6) NULL,
    PRIMARY KEY (token_hash),
    CONSTRAINT fk_account_sessions_account FOREIGN KEY (account_id) REFERENCES accounts (id)
) ENGINE = InnoDB DEFAULT CHARACTER SET = utf8mb4;

CREATE TABLE session_ticket_types (
    id BIGINT NOT NULL AUTO_INCREMENT,
    session_id BIGINT NOT NULL,
    code VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    name VARCHAR(80) NOT NULL,
    unit_price_fen INT NOT NULL,
    refund_rule VARCHAR(255) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_session_ticket_types_code UNIQUE (session_id, code),
    CONSTRAINT fk_session_ticket_types_session FOREIGN KEY (session_id) REFERENCES visit_sessions (id),
    CONSTRAINT ck_session_ticket_types_price CHECK (unit_price_fen >= 0)
) ENGINE = InnoDB DEFAULT CHARACTER SET = utf8mb4;

CREATE TABLE ticket_orders (
    id BIGINT NOT NULL AUTO_INCREMENT,
    order_no VARCHAR(35) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    account_id BIGINT NOT NULL,
    request_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    session_id BIGINT NOT NULL,
    session_code VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    attraction_name VARCHAR(120) NOT NULL,
    ticket_type_code VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    ticket_type_name VARCHAR(80) NOT NULL,
    quantity INT NOT NULL,
    unit_price_fen INT NOT NULL,
    total_price_fen BIGINT NOT NULL,
    starts_at DATETIME(6) NOT NULL COMMENT '北京时间',
    ends_at DATETIME(6) NOT NULL COMMENT '北京时间',
    sales_cutoff_at DATETIME(6) NOT NULL COMMENT '北京时间',
    refund_rule VARCHAR(255) NOT NULL,
    created_at_utc DATETIME(6) NOT NULL,
    pay_deadline_at_utc DATETIME(6) NOT NULL,
    status VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_ticket_orders_number UNIQUE (order_no),
    CONSTRAINT uk_ticket_orders_request UNIQUE (account_id, request_id),
    CONSTRAINT uk_ticket_orders_session UNIQUE (id, session_id),
    CONSTRAINT fk_ticket_orders_account FOREIGN KEY (account_id) REFERENCES accounts (id),
    CONSTRAINT fk_ticket_orders_session FOREIGN KEY (session_id) REFERENCES visit_sessions (id),
    CONSTRAINT ck_ticket_orders_total CHECK (
        quantity > 0 AND unit_price_fen >= 0 AND total_price_fen <= 9007199254740991
        AND total_price_fen = quantity * CAST(unit_price_fen AS SIGNED)
    ),
    CONSTRAINT ck_ticket_orders_deadline CHECK (created_at_utc < pay_deadline_at_utc),
    INDEX ix_ticket_orders_deadline (status, pay_deadline_at_utc, id)
) ENGINE = InnoDB DEFAULT CHARACTER SET = utf8mb4;

ALTER TABLE session_quota_events
    DROP CHECK ck_quota_events_kind,
    ADD COLUMN order_id BIGINT NULL,
    ADD CONSTRAINT fk_quota_events_order_session FOREIGN KEY (order_id, session_id) REFERENCES ticket_orders (id, session_id),
    ADD CONSTRAINT uk_quota_events_reservation UNIQUE (order_id, event_kind),
    ADD CONSTRAINT ck_quota_events_kind CHECK (
        (event_kind IN ('BASELINE', 'CREATED') AND command_id IS NULL AND order_id IS NULL)
        OR (event_kind = 'CAPACITY_ADJUSTED' AND command_id IS NOT NULL AND order_id IS NULL
            AND actor_ref IS NOT NULL AND reason IS NOT NULL)
        OR (event_kind = 'ORDER_RESERVED' AND command_id IS NULL AND order_id IS NOT NULL
            AND actor_ref IS NOT NULL AND reason IS NOT NULL)
    );

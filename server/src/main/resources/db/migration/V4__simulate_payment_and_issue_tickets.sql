ALTER TABLE ticket_orders
    ADD CONSTRAINT uk_ticket_orders_owner UNIQUE (id, account_id);

CREATE TABLE mock_payments (
    id BIGINT NOT NULL AUTO_INCREMENT,
    order_id BIGINT NOT NULL,
    account_id BIGINT NOT NULL,
    request_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    payment_no VARCHAR(35) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    amount_fen BIGINT NOT NULL,
    paid_at_utc DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_mock_payments_order UNIQUE (order_id),
    CONSTRAINT uk_mock_payments_request UNIQUE (account_id, request_id),
    CONSTRAINT uk_mock_payments_number UNIQUE (payment_no),
    CONSTRAINT fk_mock_payments_order FOREIGN KEY (order_id, account_id) REFERENCES ticket_orders (id, account_id),
    CONSTRAINT ck_mock_payments_amount CHECK (amount_fen BETWEEN 0 AND 9007199254740991)
) ENGINE = InnoDB DEFAULT CHARACTER SET = utf8mb4;

CREATE TABLE electronic_tickets (
    id BIGINT NOT NULL AUTO_INCREMENT,
    order_id BIGINT NOT NULL,
    ordinal INT NOT NULL,
    ticket_code VARCHAR(35) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    status VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    issued_at_utc DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_electronic_tickets_ordinal UNIQUE (order_id, ordinal),
    CONSTRAINT uk_electronic_tickets_code UNIQUE (ticket_code),
    CONSTRAINT fk_electronic_tickets_order FOREIGN KEY (order_id) REFERENCES ticket_orders (id),
    CONSTRAINT ck_electronic_tickets_ordinal CHECK (ordinal > 0)
) ENGINE = InnoDB DEFAULT CHARACTER SET = utf8mb4;

CREATE TABLE electronic_ticket_events (
    id BIGINT NOT NULL AUTO_INCREMENT,
    ticket_id BIGINT NOT NULL,
    event_kind VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    occurred_at_utc DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_electronic_ticket_events_kind UNIQUE (ticket_id, event_kind),
    CONSTRAINT fk_electronic_ticket_events_ticket FOREIGN KEY (ticket_id) REFERENCES electronic_tickets (id)
) ENGINE = InnoDB DEFAULT CHARACTER SET = utf8mb4;

ALTER TABLE session_quota_events
    DROP CHECK ck_quota_events_kind,
    ADD CONSTRAINT ck_quota_events_kind CHECK (
        (event_kind IN ('BASELINE', 'CREATED') AND command_id IS NULL AND order_id IS NULL)
        OR (event_kind = 'CAPACITY_ADJUSTED' AND command_id IS NOT NULL AND order_id IS NULL
            AND actor_ref IS NOT NULL AND reason IS NOT NULL)
        OR (event_kind IN ('ORDER_RESERVED', 'ORDER_PAID') AND command_id IS NULL AND order_id IS NOT NULL
            AND actor_ref IS NOT NULL AND reason IS NOT NULL)
    );

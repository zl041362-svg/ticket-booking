ALTER TABLE ticket_orders
    ADD COLUMN close_reason VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN closed_at_utc DATETIME(6) NULL,
    ADD COLUMN close_request_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD CONSTRAINT uk_ticket_orders_close_request UNIQUE (account_id, close_request_id),
    ADD CONSTRAINT ck_ticket_orders_close_state CHECK (
        (status IN ('PENDING_PAYMENT', 'PAID') AND close_reason IS NULL AND closed_at_utc IS NULL AND close_request_id IS NULL)
        OR (status = 'CLOSED' AND close_reason = 'PAYMENT_TIMEOUT' AND closed_at_utc IS NOT NULL)
        OR (status = 'CLOSED' AND close_reason = 'CANCELLED_BY_TOURIST' AND closed_at_utc IS NOT NULL AND close_request_id IS NOT NULL)
    );

ALTER TABLE session_quota_events
    DROP CHECK ck_quota_events_kind,
    ADD CONSTRAINT ck_quota_events_kind CHECK (
        (event_kind IN ('BASELINE', 'CREATED') AND command_id IS NULL AND order_id IS NULL)
        OR (event_kind = 'CAPACITY_ADJUSTED' AND command_id IS NOT NULL AND order_id IS NULL
            AND actor_ref IS NOT NULL AND reason IS NOT NULL)
        OR (event_kind IN ('ORDER_RESERVED', 'ORDER_PAID', 'ORDER_CLOSED')
            AND command_id IS NULL AND order_id IS NOT NULL AND actor_ref IS NOT NULL AND reason IS NOT NULL)
    );

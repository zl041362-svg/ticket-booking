-- M2.2 订单退款状态与退款票额事件（V12）
-- MySQL DDL 非事务性：任一语句失败后本版本不会整体回滚，按失败位置人工处理。
-- 必须先加列再 DROP/ADD CHECK，新 CHECK 引用 refunded_at_utc。

ALTER TABLE ticket_orders
    ADD COLUMN refunded_at_utc DATETIME(6) NULL;

ALTER TABLE ticket_orders
    DROP CHECK ck_ticket_orders_close_state;

ALTER TABLE ticket_orders
    ADD CONSTRAINT ck_ticket_orders_close_state CHECK (
        (status IN ('PENDING_PAYMENT', 'PAID', 'REFUND_REVIEWING', 'REFUNDING')
            AND close_reason IS NULL AND closed_at_utc IS NULL AND close_request_id IS NULL)
        OR (status = 'CLOSED' AND close_reason = 'PAYMENT_TIMEOUT' AND closed_at_utc IS NOT NULL)
        OR (status = 'CLOSED' AND close_reason = 'CANCELLED_BY_TOURIST'
            AND closed_at_utc IS NOT NULL AND close_request_id IS NOT NULL)
        OR (status = 'REFUNDED' AND close_reason IS NULL AND closed_at_utc IS NULL
            AND close_request_id IS NULL)
    ),
    ADD CONSTRAINT ck_ticket_orders_refunded_at CHECK (
        (status = 'REFUNDED' AND refunded_at_utc IS NOT NULL)
        OR (status <> 'REFUNDED' AND refunded_at_utc IS NULL)
    );

ALTER TABLE session_quota_events
    DROP CHECK ck_quota_events_kind;

ALTER TABLE session_quota_events
    ADD CONSTRAINT ck_quota_events_kind CHECK (
        (event_kind IN ('BASELINE', 'CREATED') AND command_id IS NULL AND order_id IS NULL)
        OR (event_kind = 'CAPACITY_ADJUSTED' AND command_id IS NOT NULL AND order_id IS NULL
            AND actor_ref IS NOT NULL AND reason IS NOT NULL)
        OR (event_kind IN ('ORDER_RESERVED', 'ORDER_PAID', 'ORDER_CLOSED', 'ORDER_REFUNDED')
            AND command_id IS NULL AND order_id IS NOT NULL
            AND actor_ref IS NOT NULL AND reason IS NOT NULL)
    );

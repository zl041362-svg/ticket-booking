-- M3.1 订单状态逐次转换流水（V14）
-- 每个新订单的每次状态变更在本表留一行：原状态、目标状态、业务时刻、写入时刻、操作人、请求标识、来源单号。
-- 历史订单不补造：升级前的订单在本表为 0 行，读取方须按"无流水"处理（契约 §3.4）。
-- 核销（票级事实）不写本表；订单状态无新增值，既有 CHECK 一个都不动。
-- MySQL DDL 非事务性：本版本只有一条 CREATE TABLE，失败即整表不存在，没有中间态。

CREATE TABLE order_state_transitions (
    id BIGINT NOT NULL AUTO_INCREMENT,
    order_id BIGINT NOT NULL,
    seq_no INT NOT NULL,
    event_kind VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    from_status VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NULL,
    to_status VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    occurred_at_utc DATETIME(6) NOT NULL,
    recorded_at_utc DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    actor_ref VARCHAR(64) NOT NULL,
    request_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    source_ref VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    reason VARCHAR(255) NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_order_state_transitions_seq UNIQUE (order_id, seq_no),
    CONSTRAINT fk_order_state_transitions_order FOREIGN KEY (order_id) REFERENCES ticket_orders (id),
    CONSTRAINT ck_order_state_transitions_kind CHECK (event_kind IN ('ORDER_CREATED','PAYMENT_SUCCEEDED','ORDER_CANCELLED','ORDER_TIMEOUT_CLOSED','REFUND_REVIEW_STARTED','REFUND_APPROVED','REFUND_REJECTED','REFUND_SUCCEEDED','REFUND_FAILED_RESTORED')),
    CONSTRAINT ck_order_state_transitions_from CHECK (from_status IS NULL OR from_status IN ('PENDING_PAYMENT','PAID','CLOSED','REFUND_REVIEWING','REFUNDING','REFUNDED')),
    CONSTRAINT ck_order_state_transitions_to CHECK (to_status IN ('PENDING_PAYMENT','PAID','CLOSED','REFUND_REVIEWING','REFUNDING','REFUNDED')),
    CONSTRAINT ck_order_state_transitions_seq CHECK (seq_no > 0),
    INDEX ix_order_state_transitions_asof (order_id, occurred_at_utc, seq_no)
) ENGINE=InnoDB DEFAULT CHARACTER SET=utf8mb4;

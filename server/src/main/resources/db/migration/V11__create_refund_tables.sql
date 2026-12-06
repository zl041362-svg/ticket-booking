-- M2.2 退票申请与退款流水（V11）
-- refund_requests 保存申请、审核与执行进度；refund_transactions 只在退款成功时写入，一单至多一笔。
-- MySQL DDL 非事务性：任一语句失败后本版本不会整体回滚，按失败位置人工处理。

CREATE TABLE refund_requests (
    id BIGINT NOT NULL AUTO_INCREMENT,
    refund_no VARCHAR(35) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    order_id BIGINT NOT NULL,
    account_id BIGINT NOT NULL,
    request_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    status VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    attempt_no INT NOT NULL,
    applied_at_utc DATETIME(6) NOT NULL,
    apply_reason VARCHAR(255) NULL,
    reviewed_by_account_id BIGINT NULL,
    reviewed_at_utc DATETIME(6) NULL,
    review_request_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    review_reason VARCHAR(255) NULL,
    processing_state VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NULL,
    attempt_count INT NOT NULL DEFAULT 0,
    last_attempt_at_utc DATETIME(6) NULL,
    last_error_code VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NULL,
    open_order_id BIGINT GENERATED ALWAYS AS (
        CASE WHEN status IN ('PENDING_REVIEW', 'APPROVED') THEN order_id END
    ) STORED,
    PRIMARY KEY (id),
    CONSTRAINT uk_refund_requests_no UNIQUE (refund_no),
    CONSTRAINT uk_refund_requests_request UNIQUE (account_id, request_id),
    CONSTRAINT uk_refund_requests_attempt UNIQUE (order_id, attempt_no),
    CONSTRAINT uk_refund_requests_open UNIQUE (open_order_id),
    CONSTRAINT fk_refund_requests_order FOREIGN KEY (order_id) REFERENCES ticket_orders (id),
    CONSTRAINT fk_refund_requests_account FOREIGN KEY (account_id) REFERENCES accounts (id),
    CONSTRAINT fk_refund_requests_reviewer FOREIGN KEY (reviewed_by_account_id) REFERENCES accounts (id),
    CONSTRAINT ck_refund_requests_status CHECK (
        status IN ('PENDING_REVIEW', 'APPROVED', 'SUCCEEDED', 'FAILED', 'REJECTED')
    ),
    CONSTRAINT ck_refund_requests_processing CHECK (
        (status = 'PENDING_REVIEW' AND processing_state IS NULL)
        OR (status = 'APPROVED' AND processing_state = 'PENDING')
        OR (status = 'SUCCEEDED' AND processing_state = 'SETTLED')
        OR (status = 'FAILED' AND processing_state = 'FAILED')
        OR (status = 'REJECTED' AND processing_state IS NULL)
    ),
    CONSTRAINT ck_refund_requests_review CHECK (
        (status = 'PENDING_REVIEW' AND reviewed_by_account_id IS NULL
            AND reviewed_at_utc IS NULL AND review_request_id IS NULL)
        OR (status <> 'PENDING_REVIEW' AND reviewed_by_account_id IS NOT NULL
            AND reviewed_at_utc IS NOT NULL AND review_request_id IS NOT NULL)
    ),
    CONSTRAINT ck_refund_requests_attempt CHECK (attempt_no > 0 AND attempt_count >= 0),
    INDEX ix_refund_requests_queue (status, applied_at_utc, id),
    INDEX ix_refund_requests_order (order_id, attempt_no)
) ENGINE = InnoDB DEFAULT CHARACTER SET = utf8mb4;

CREATE TABLE refund_transactions (
    id BIGINT NOT NULL AUTO_INCREMENT,
    refund_no VARCHAR(35) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    order_id BIGINT NOT NULL,
    refund_request_id BIGINT NOT NULL,
    amount_fen BIGINT NOT NULL,
    ticket_count INT NOT NULL,
    refunded_at_utc DATETIME(6) NOT NULL,
    operator_account_id BIGINT NOT NULL,
    operator_username VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_refund_transactions_no UNIQUE (refund_no),
    CONSTRAINT uk_refund_transactions_order UNIQUE (order_id),
    CONSTRAINT uk_refund_transactions_request UNIQUE (refund_request_id),
    CONSTRAINT fk_refund_transactions_order FOREIGN KEY (order_id) REFERENCES ticket_orders (id),
    CONSTRAINT fk_refund_transactions_request FOREIGN KEY (refund_request_id) REFERENCES refund_requests (id),
    CONSTRAINT fk_refund_transactions_operator FOREIGN KEY (operator_account_id) REFERENCES accounts (id),
    CONSTRAINT ck_refund_transactions_amount CHECK (amount_fen >= 0 AND ticket_count > 0)
) ENGINE = InnoDB DEFAULT CHARACTER SET = utf8mb4;

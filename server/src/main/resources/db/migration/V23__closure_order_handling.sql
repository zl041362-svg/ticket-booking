CREATE TABLE closure_impacted_orders (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    closure_id BIGINT NOT NULL,
    order_id BIGINT NOT NULL,
    order_no VARCHAR(35) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    session_code VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    published_status VARCHAR(24) NOT NULL,
    published_quantity INT NOT NULL,
    published_used INT NOT NULL,
    published_unused INT NOT NULL,
    created_at_utc DATETIME(6) NOT NULL,
    state VARCHAR(16) NOT NULL DEFAULT 'QUEUED',
    assignee VARCHAR(80),
    opinion VARCHAR(255),
    version BIGINT NOT NULL DEFAULT 0,
    updated_at_utc DATETIME(6),
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at_utc DATETIME(6) NOT NULL,
    last_error VARCHAR(255),
    FOREIGN KEY (closure_id) REFERENCES attraction_closures(id),
    UNIQUE (closure_id, order_id),
    UNIQUE (closure_id, order_no),
    INDEX ix_closure_handling_due (state, next_attempt_at_utc, id),
    INDEX ix_closure_handling_page (closure_id, created_at_utc DESC, id DESC),
    CHECK (state IN ('QUEUED','PENDING','IN_PROGRESS','DONE','NO_ACTION')),
    CHECK (published_quantity > 0 AND published_used >= 0 AND published_unused >= 0
           AND published_used + published_unused <= published_quantity),
    CHECK (attempts >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- order_id and order_no are immutable committed snapshot references. The publication
-- transaction holds the attraction control lock, so a foreign-key check on a live
-- order row could reverse the established order -> attraction lock sequence.

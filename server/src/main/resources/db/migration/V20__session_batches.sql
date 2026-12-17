CREATE TABLE session_batches (
    id CHAR(32) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    admin_id BIGINT NOT NULL,
    attraction_id BIGINT NOT NULL,
    request_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    digest CHAR(64) NOT NULL,
    snapshot JSON NOT NULL,
    created_at TIMESTAMP(6) DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE (admin_id, request_id),
    FOREIGN KEY (admin_id) REFERENCES accounts(id),
    FOREIGN KEY (attraction_id) REFERENCES attractions(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE session_batch_items (
    batch_id CHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    item_no INT NOT NULL,
    status VARCHAR(12) NOT NULL,
    reason VARCHAR(64),
    session_code VARCHAR(32),
    updated_at TIMESTAMP(6) DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (batch_id, item_no),
    FOREIGN KEY (batch_id) REFERENCES session_batches(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

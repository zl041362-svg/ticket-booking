CREATE TABLE attractions (
    id BIGINT NOT NULL AUTO_INCREMENT,
    code VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    name VARCHAR(120) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_attractions_code UNIQUE (code)
) ENGINE = InnoDB DEFAULT CHARACTER SET = utf8mb4;

CREATE TABLE visit_sessions (
    id BIGINT NOT NULL AUTO_INCREMENT,
    code VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    attraction_id BIGINT NOT NULL,
    starts_at DATETIME(6) NOT NULL COMMENT '北京时间',
    ends_at DATETIME(6) NOT NULL COMMENT '北京时间',
    sales_cutoff_at DATETIME(6) NOT NULL COMMENT '北京时间',
    capacity INT NOT NULL,
    reserved_count INT NOT NULL DEFAULT 0,
    sold_count INT NOT NULL DEFAULT 0,
    available_count INT GENERATED ALWAYS AS (capacity - reserved_count - sold_count) STORED,
    PRIMARY KEY (id),
    CONSTRAINT uk_visit_sessions_code UNIQUE (code),
    CONSTRAINT uk_visit_sessions_slot UNIQUE (attraction_id, starts_at, ends_at),
    CONSTRAINT fk_visit_sessions_attraction FOREIGN KEY (attraction_id) REFERENCES attractions (id),
    CONSTRAINT ck_visit_sessions_window CHECK (sales_cutoff_at <= starts_at AND starts_at < ends_at),
    CONSTRAINT ck_visit_sessions_quota CHECK (
        capacity >= 0 AND reserved_count >= 0 AND sold_count >= 0 AND available_count >= 0
    )
) ENGINE = InnoDB DEFAULT CHARACTER SET = utf8mb4;

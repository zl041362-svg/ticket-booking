CREATE TABLE report_write_gate (
    id TINYINT NOT NULL PRIMARY KEY,
    CONSTRAINT ck_report_write_gate_singleton CHECK (id = 1)
) ENGINE=InnoDB;

INSERT INTO report_write_gate (id) VALUES (1);

CREATE TABLE report_closes (
    business_date DATE NOT NULL,
    attraction_id BIGINT NOT NULL,
    session_scope BIGINT NOT NULL,
    cutoff_exclusive_utc DATETIME(6) NOT NULL,
    computed_at_utc DATETIME(6) NOT NULL,
    confirmed_by BIGINT NOT NULL,
    result_json JSON NOT NULL,
    event_bounds_json JSON NOT NULL,
    PRIMARY KEY (business_date, attraction_id, session_scope),
    CONSTRAINT fk_report_closes_attraction FOREIGN KEY (attraction_id) REFERENCES attractions (id),
    CONSTRAINT fk_report_closes_account FOREIGN KEY (confirmed_by) REFERENCES accounts (id)
) ENGINE=InnoDB;

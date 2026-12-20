CREATE TABLE attraction_reference_points (
    attraction_id BIGINT PRIMARY KEY,
    longitude DECIMAL(9,6) NOT NULL,
    latitude DECIMAL(8,6) NOT NULL,
    coordinate_system VARCHAR(16) NOT NULL,
    source_label VARCHAR(255) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    version BIGINT NOT NULL,
    updated_by BIGINT NOT NULL,
    updated_at_utc DATETIME(6) NOT NULL,
    FOREIGN KEY (attraction_id) REFERENCES attractions(id),
    FOREIGN KEY (updated_by) REFERENCES accounts(id),
    CHECK (longitude BETWEEN -180 AND 180),
    CHECK (latitude BETWEEN -90 AND 90),
    CHECK (coordinate_system = 'GCJ-02')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

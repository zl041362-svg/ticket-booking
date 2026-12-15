CREATE TABLE attraction_images (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    attraction_id BIGINT NOT NULL,
    alt VARCHAR(120) NOT NULL,
    source_label VARCHAR(255) NOT NULL,
    license_label VARCHAR(255) NOT NULL,
    usage_kind ENUM('DEMO','PUBLIC') NOT NULL,
    status ENUM('WRITING','FAILED','DRAFT','PUBLISHED','WITHDRAWN') NOT NULL,
    sort_order TINYINT NULL,
    original_key VARCHAR(100) NOT NULL,
    thumbnail_key VARCHAR(100) NOT NULL,
    mime VARCHAR(32) NOT NULL,
    width_px INT NOT NULL,
    height_px INT NOT NULL,
    byte_size INT NOT NULL,
    uploaded_by BIGINT NOT NULL,
    created_at_utc DATETIME(6) NOT NULL,
    UNIQUE (attraction_id, id),
    UNIQUE (attraction_id, sort_order),
    FOREIGN KEY (attraction_id) REFERENCES attractions(id),
    FOREIGN KEY (uploaded_by) REFERENCES accounts(id),
    CHECK ((status='PUBLISHED' AND sort_order IS NOT NULL AND sort_order BETWEEN 1 AND 8)
        OR (status<>'PUBLISHED' AND sort_order IS NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE attraction_galleries (
    attraction_id BIGINT PRIMARY KEY,
    version BIGINT NOT NULL,
    cover_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    FOREIGN KEY (attraction_id) REFERENCES attractions(id),
    FOREIGN KEY (attraction_id,cover_id) REFERENCES attraction_images(attraction_id,id)
) ENGINE=InnoDB;

CREATE TABLE gallery_revisions (
    admin_id BIGINT NOT NULL,
    request_id VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    attraction_id BIGINT NOT NULL,
    version BIGINT NOT NULL,
    request_body JSON NOT NULL,
    response_body JSON NOT NULL,
    published_at_utc DATETIME(6) NOT NULL,
    PRIMARY KEY (admin_id,request_id),
    UNIQUE (attraction_id,version),
    FOREIGN KEY (admin_id) REFERENCES accounts(id),
    FOREIGN KEY (attraction_id) REFERENCES attractions(id)
) ENGINE=InnoDB;

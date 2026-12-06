ALTER TABLE attractions
    ADD COLUMN opening_hours VARCHAR(255) NOT NULL DEFAULT ''
        COMMENT '开放时间说明，展示用，非结构化排班';

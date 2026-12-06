-- M2.2 结构化退票策略（V10）
-- 只按票种/订单自身的历史 refund_rule 原文做字节级精确匹配，不读现价、不做模糊匹配。
-- MySQL DDL 非事务性：任一语句失败后本版本不会整体回滚，按失败位置人工处理。

ALTER TABLE session_ticket_types
    ADD COLUMN refund_policy_code VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin
        NOT NULL DEFAULT 'LEGACY_UNSPECIFIED'
        COMMENT '结构化退票策略；refund_rule 仅展示与迁移输入';

-- 只认两句种子原文（有句号 / 无句号），其余保持 LEGACY_UNSPECIFIED，不静默覆盖自定义历史政策
UPDATE session_ticket_types
SET refund_policy_code = 'FULL_REFUND_BEFORE_START'
WHERE BINARY refund_rule IN (
    '场次开始前且整单未核销，可申请整单退票。',
    '场次开始前且整单未核销，可申请整单退票'
);

-- 新票种默认可退（本语句之后插入的行）
ALTER TABLE session_ticket_types
    ALTER COLUMN refund_policy_code SET DEFAULT 'FULL_REFUND_BEFORE_START';

ALTER TABLE session_ticket_types
    ADD CONSTRAINT ck_session_ticket_types_refund_policy CHECK (
        refund_policy_code IN ('FULL_REFUND_BEFORE_START', 'NO_REFUND', 'LEGACY_UNSPECIFIED')
    );

ALTER TABLE ticket_orders
    ADD COLUMN refund_policy_code VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin
        NOT NULL DEFAULT 'LEGACY_UNSPECIFIED'
        COMMENT '成交时从票种快照；V10 之前按原文回填，未知保持 LEGACY';

UPDATE ticket_orders
SET refund_policy_code = 'FULL_REFUND_BEFORE_START'
WHERE BINARY refund_rule IN (
    '场次开始前且整单未核销，可申请整单退票。',
    '场次开始前且整单未核销，可申请整单退票'
);

ALTER TABLE ticket_orders
    ADD CONSTRAINT ck_ticket_orders_refund_policy CHECK (
        refund_policy_code IN ('FULL_REFUND_BEFORE_START', 'NO_REFUND', 'LEGACY_UNSPECIFIED')
    );

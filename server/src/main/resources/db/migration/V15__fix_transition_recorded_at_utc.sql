-- M3.1 修正（V15）：订单转换流水的写入时刻来源
-- 背景：V14 的 recorded_at_utc DEFAULT CURRENT_TIMESTAMP(6) 取会话时区（本机 SYSTEM = +08:00），
--       列名与契约声明为 UTC，实测写入值比 UTC_TIMESTAMP(6) 快 8 小时。
-- 处理：去掉默认值，改由写入语句显式 UTC_TIMESTAMP(6)，与 V13 ticket_redemptions.recorded_at_utc 同源。
-- 不改 V14、不回填既有行：V15 之前写入的 recorded_at_utc 保留原值，只作诊断，不参与任何业务日期判断。
-- 本版本只做一条表元数据变更，不改数据行；失败时默认值仍在，写入语句已显式给值，不影响业务时刻。
ALTER TABLE order_state_transitions
    ALTER COLUMN recorded_at_utc DROP DEFAULT;

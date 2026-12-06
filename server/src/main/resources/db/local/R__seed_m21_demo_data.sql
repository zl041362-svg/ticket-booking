INSERT INTO attractions (code, name, region, description, opening_hours, notice, refund_rule)
SELECT 'YUNXI', '云溪古镇', '福建省泉州市',
       '以明清街巷和溪畔码头为主题的虚构演示景区。',
       '09:00-18:00（17:30 停止入园）',
       '请按所选场次提前 15 分钟到达入口，出示电子票。',
       '场次开始前且整单未核销，可申请整单退票。'
WHERE NOT EXISTS (SELECT 1 FROM attractions WHERE code = 'YUNXI');

UPDATE attractions
SET opening_hours = '08:00-17:00'
WHERE code = 'QINGLAN' AND opening_hours = '';

INSERT INTO visit_sessions (code, attraction_id, starts_at, ends_at, sales_cutoff_at, capacity)
SELECT v.code, a.id, v.starts_at, v.ends_at, v.sales_cutoff, v.capacity
FROM (
    SELECT 'M21-QL-AM-001' AS code, 'QINGLAN' AS attraction, '2031-03-01 09:00:00' AS starts_at,
           '2031-03-01 10:00:00' AS ends_at, '2031-03-01 08:55:00' AS sales_cutoff, 8 AS capacity
    UNION ALL
    SELECT 'M21-QL-PM-002', 'QINGLAN', '2031-03-01 15:00:00', '2031-03-01 16:00:00', '2031-03-01 14:55:00', 4
    UNION ALL
    SELECT 'M21-YX-AM-001', 'YUNXI', '2031-03-01 10:00:00', '2031-03-01 11:00:00', '2031-03-01 09:55:00', 10
) v
JOIN attractions a ON a.code = v.attraction
WHERE NOT EXISTS (SELECT 1 FROM visit_sessions s WHERE s.code = v.code);

INSERT INTO session_ticket_types (session_id, code, name, unit_price_fen, refund_rule)
SELECT s.id, t.code, t.name, t.unit_price_fen, '场次开始前且整单未核销，可申请整单退票。'
FROM visit_sessions s
CROSS JOIN (
    SELECT 'ADULT' AS code, '普通票' AS name, 8000 AS unit_price_fen
    UNION ALL
    SELECT 'STUDENT', '学生票', 5000
) t
WHERE s.code IN ('M21-QL-AM-001', 'M21-QL-PM-002', 'M21-YX-AM-001')
  AND NOT EXISTS (
      SELECT 1 FROM session_ticket_types x WHERE x.session_id = s.id AND x.code = t.code
  );

INSERT INTO session_quota_events (session_id, event_kind, occurred_at_utc, capacity, reserved_count, sold_count)
SELECT s.id, 'CREATED', UTC_TIMESTAMP(6), s.capacity, s.reserved_count, s.sold_count
FROM visit_sessions s
WHERE s.code IN ('M21-QL-AM-001', 'M21-QL-PM-002', 'M21-YX-AM-001')
  AND NOT EXISTS (SELECT 1 FROM session_quota_events e WHERE e.opening_session_id = s.id);

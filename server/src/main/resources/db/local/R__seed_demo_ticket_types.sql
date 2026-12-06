INSERT INTO session_ticket_types (session_id, code, name, unit_price_fen, refund_rule)
SELECT s.id, v.code, v.name, v.unit_price_fen, '场次开始前且整单未核销，可申请整单退票'
FROM visit_sessions s
CROSS JOIN (
    SELECT 'ADULT' AS code, '普通票' AS name, 8000 AS unit_price_fen
    UNION ALL
    SELECT 'STUDENT', '学生票', 5000
) v
WHERE s.code = 'DEMO-AM-001'
  AND NOT EXISTS (
      SELECT 1 FROM session_ticket_types t WHERE t.session_id = s.id AND t.code = v.code
  );

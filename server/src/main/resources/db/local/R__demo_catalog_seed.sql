INSERT INTO attractions (code, name)
SELECT 'QINGLAN', '青岚山景区'
WHERE NOT EXISTS (SELECT 1 FROM attractions WHERE code = 'QINGLAN');

INSERT INTO visit_sessions (code, attraction_id, starts_at, ends_at, sales_cutoff_at, capacity)
SELECT 'DEMO-AM-001', id, '2030-01-01 10:00:00', '2030-01-01 11:00:00', '2030-01-01 09:55:00', 6
FROM attractions
WHERE code = 'QINGLAN'
  AND NOT EXISTS (SELECT 1 FROM visit_sessions WHERE code = 'DEMO-AM-001');

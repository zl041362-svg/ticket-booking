INSERT INTO attractions (code, name)
SELECT 'SUNSHINE', '阳光学院'
WHERE NOT EXISTS (SELECT 1 FROM attractions);

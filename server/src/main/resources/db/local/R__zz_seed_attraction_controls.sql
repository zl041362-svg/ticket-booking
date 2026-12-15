INSERT INTO attraction_controls(attraction_id)
SELECT a.id FROM attractions a LEFT JOIN attraction_controls c ON a.id=c.attraction_id
WHERE c.attraction_id IS NULL;

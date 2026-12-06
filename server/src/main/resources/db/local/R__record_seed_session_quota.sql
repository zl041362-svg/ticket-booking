INSERT INTO session_quota_events (
    session_id, event_kind, occurred_at_utc, capacity, reserved_count, sold_count
)
SELECT s.id, 'CREATED', UTC_TIMESTAMP(6), s.capacity, s.reserved_count, s.sold_count
FROM visit_sessions s
WHERE s.code = 'DEMO-AM-001'
  AND NOT EXISTS (
      SELECT 1 FROM session_quota_events e WHERE e.opening_session_id = s.id
  );

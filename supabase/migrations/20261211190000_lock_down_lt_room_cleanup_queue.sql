REVOKE ALL ON TABLE private.lt_room_cleanup_queue
FROM PUBLIC, anon, authenticated, service_role;

DROP POLICY IF EXISTS lt_cleanup_queue_server_only
ON private.lt_room_cleanup_queue;

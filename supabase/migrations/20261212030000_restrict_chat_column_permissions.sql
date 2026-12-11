REVOKE INSERT ON public.lt_messages
FROM PUBLIC, anon, authenticated;

GRANT INSERT (room_id, sender_id, message_type, body, storage_path, media_metadata)
ON public.lt_messages TO authenticated;

REVOKE INSERT, UPDATE ON public.lt_profiles
FROM PUBLIC, anon, authenticated;

GRANT INSERT (user_id, username, display_name),
UPDATE (user_id, username, display_name)
ON public.lt_profiles TO authenticated;

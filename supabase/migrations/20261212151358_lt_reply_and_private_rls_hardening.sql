CREATE FUNCTION private.lt_validate_reply_target()
RETURNS trigger
LANGUAGE plpgsql
SECURITY INVOKER
SET search_path = ''
AS $$
BEGIN
  IF NEW.reply_to_id IS NOT NULL AND NOT EXISTS (
    SELECT 1
    FROM public.lt_messages m
    WHERE m.id = NEW.reply_to_id
      AND m.room_id = NEW.room_id
      AND m.deleted_at IS NULL
  ) THEN
    RAISE EXCEPTION 'Reply target unavailable'
      USING ERRCODE = '23514';
  END IF;
  RETURN NEW;
END;
$$;

REVOKE ALL ON FUNCTION private.lt_validate_reply_target()
FROM PUBLIC, anon, authenticated;

CREATE TRIGGER lt_validate_reply_target
BEFORE INSERT ON public.lt_messages
FOR EACH ROW
EXECUTE FUNCTION private.lt_validate_reply_target();

ALTER TABLE private.lt_cleanup_lock
ENABLE ROW LEVEL SECURITY;

ALTER TABLE private.lt_media_cleanup_queue
ENABLE ROW LEVEL SECURITY;

ALTER TABLE private.lt_room_cleanup_files
ENABLE ROW LEVEL SECURITY;

ALTER TABLE public.lt_messages
ADD COLUMN reply_to_id uuid;

ALTER TABLE public.lt_messages
ADD CONSTRAINT lt_messages_room_message_unique
UNIQUE (room_id, id);

ALTER TABLE public.lt_messages
ADD CONSTRAINT lt_messages_reply_same_room_fk
FOREIGN KEY (room_id, reply_to_id)
REFERENCES public.lt_messages (room_id, id)
ON DELETE SET NULL (reply_to_id);

ALTER TABLE public.lt_messages
ADD CONSTRAINT lt_messages_reply_not_self
CHECK (reply_to_id IS DISTINCT FROM id);

CREATE INDEX lt_messages_reply_idx
ON public.lt_messages (room_id, reply_to_id)
WHERE reply_to_id IS NOT NULL;

GRANT SELECT (reply_to_id), INSERT (reply_to_id)
ON public.lt_messages TO authenticated;

NOTIFY pgrst, 'reload schema';

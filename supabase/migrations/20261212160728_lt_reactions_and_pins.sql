BEGIN;

CREATE TABLE public.lt_message_reactions (
    room_id uuid NOT NULL,
    message_id uuid NOT NULL,
    user_id uuid NOT NULL REFERENCES auth.users(id) ON DELETE CASCADE,
    emoji text NOT NULL CHECK (
        emoji IN ('❤️','😂','👍','🔥','😮','😢')
    ),
    PRIMARY KEY (message_id, user_id),
    FOREIGN KEY (room_id, message_id)
        REFERENCES public.lt_messages(room_id, id)
        ON DELETE CASCADE
);

CREATE INDEX lt_reactions_room_idx
ON public.lt_message_reactions(room_id);

CREATE TABLE public.lt_pinned_messages (
    room_id uuid PRIMARY KEY,
    message_id uuid NOT NULL,
    FOREIGN KEY (room_id, message_id)
        REFERENCES public.lt_messages(room_id, id)
        ON DELETE CASCADE
);

ALTER TABLE public.lt_message_reactions
ENABLE ROW LEVEL SECURITY;

ALTER TABLE public.lt_pinned_messages
ENABLE ROW LEVEL SECURITY;

REVOKE ALL ON public.lt_message_reactions
FROM PUBLIC, anon, authenticated;

REVOKE ALL ON public.lt_pinned_messages
FROM PUBLIC, anon, authenticated;

GRANT SELECT, INSERT, DELETE
ON public.lt_message_reactions TO authenticated;

GRANT UPDATE (emoji)
ON public.lt_message_reactions TO authenticated;

GRANT SELECT, INSERT, DELETE
ON public.lt_pinned_messages TO authenticated;

GRANT UPDATE (message_id)
ON public.lt_pinned_messages TO authenticated;

CREATE POLICY lt_reactions_read
ON public.lt_message_reactions
FOR SELECT TO authenticated
USING (
    EXISTS (
        SELECT 1 FROM public.lt_messages m
        WHERE m.id = message_id
        AND m.room_id = lt_message_reactions.room_id
    )
);

CREATE POLICY lt_reactions_insert
ON public.lt_message_reactions
FOR INSERT TO authenticated
WITH CHECK (
    user_id = (SELECT auth.uid())
    AND EXISTS (
        SELECT 1 FROM public.lt_messages m
        WHERE m.id = message_id
        AND m.room_id = lt_message_reactions.room_id
    )
);

CREATE POLICY lt_reactions_update
ON public.lt_message_reactions
FOR UPDATE TO authenticated
USING (
    user_id = (SELECT auth.uid())
    AND EXISTS (
        SELECT 1 FROM public.lt_messages m
        WHERE m.id = message_id
        AND m.room_id = lt_message_reactions.room_id
    )
)
WITH CHECK (
    user_id = (SELECT auth.uid())
    AND EXISTS (
        SELECT 1 FROM public.lt_messages m
        WHERE m.id = message_id
        AND m.room_id = lt_message_reactions.room_id
    )
);

CREATE POLICY lt_reactions_delete
ON public.lt_message_reactions
FOR DELETE TO authenticated
USING (
    user_id = (SELECT auth.uid())
    AND EXISTS (
        SELECT 1 FROM public.lt_messages m
        WHERE m.id = message_id
        AND m.room_id = lt_message_reactions.room_id
    )
);

CREATE POLICY lt_pins_read
ON public.lt_pinned_messages
FOR SELECT TO authenticated
USING (
    EXISTS (
        SELECT 1 FROM public.lt_messages m
        WHERE m.id = message_id
        AND m.room_id = lt_pinned_messages.room_id
    )
);

CREATE POLICY lt_pins_host
ON public.lt_pinned_messages
FOR ALL TO authenticated
USING (
    EXISTS (
        SELECT 1 FROM public.lt_rooms r
        WHERE r.id = lt_pinned_messages.room_id
        AND r.host_id = (SELECT auth.uid())
        AND r.status = 'active'
    )
)
WITH CHECK (
    EXISTS (
        SELECT 1 FROM public.lt_rooms r
        WHERE r.id = lt_pinned_messages.room_id
        AND r.host_id = (SELECT auth.uid())
        AND r.status = 'active'
    )
    AND EXISTS (
        SELECT 1 FROM public.lt_messages m
        WHERE m.id = message_id
        AND m.room_id = lt_pinned_messages.room_id
    )
);

CREATE FUNCTION private.lt_broadcast_metadata_changed()
RETURNS trigger
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
    target_room uuid;
BEGIN
    IF TG_OP = 'DELETE' THEN
        target_room := OLD.room_id;
    ELSE
        target_room := NEW.room_id;
    END IF;

    PERFORM realtime.send(
        '{}'::jsonb,
        'lt_metadata_changed',
        'lt-room:' || target_room::text,
        true
    );

    RETURN NULL;
END;
$$;

REVOKE ALL ON FUNCTION
private.lt_broadcast_metadata_changed()
FROM PUBLIC, anon, authenticated;

CREATE TRIGGER lt_reactions_changed
AFTER INSERT OR UPDATE OR DELETE
ON public.lt_message_reactions
FOR EACH ROW
EXECUTE FUNCTION private.lt_broadcast_metadata_changed();

CREATE TRIGGER lt_pins_changed
AFTER INSERT OR UPDATE OR DELETE
ON public.lt_pinned_messages
FOR EACH ROW
EXECUTE FUNCTION private.lt_broadcast_metadata_changed();

NOTIFY pgrst, 'reload schema';

COMMIT;

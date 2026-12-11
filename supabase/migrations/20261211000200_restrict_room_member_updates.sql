REVOKE UPDATE ON TABLE public.lt_room_members
FROM PUBLIC, anon, authenticated;

DROP POLICY IF EXISTS lt_members_update_self
ON public.lt_room_members;

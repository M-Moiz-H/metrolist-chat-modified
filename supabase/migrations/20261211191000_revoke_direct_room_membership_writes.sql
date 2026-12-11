REVOKE INSERT, UPDATE, DELETE ON TABLE public.lt_rooms
FROM PUBLIC, anon, authenticated;

REVOKE INSERT, UPDATE, DELETE ON TABLE public.lt_room_members
FROM PUBLIC, anon, authenticated;

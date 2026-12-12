create or replace function private.lt_abandoned_room_candidates()
returns table(room_id uuid)
language sql
stable
set search_path = ''
as $$
    select r.id
    from public.lt_rooms r
    where r.status = 'active'
    and exists (
        select 1
        from public.lt_room_members m
        where m.room_id = r.id
        and m.is_active
    )
    and not exists (
        select 1
        from public.lt_room_members m
        where m.room_id = r.id
        and m.is_active
        and (
            m.last_seen_at is null
            or m.last_seen_at >= now() - interval '30 minutes'
        )
    )
    order by r.id
    limit 100;
$$;

revoke all on function private.lt_abandoned_room_candidates()
from public, anon, authenticated, service_role;

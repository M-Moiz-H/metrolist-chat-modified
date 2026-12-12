create table private.lt_expiration_settings (
    singleton boolean primary key default true check(singleton),
    enabled boolean not null default false
);

alter table private.lt_expiration_settings
enable row level security;

revoke all on private.lt_expiration_settings
from public, anon, authenticated, service_role;

insert into private.lt_expiration_settings(singleton)
values(true);

create function private.lt_expire_abandoned_rooms()
returns integer
language plpgsql
set search_path=''
as $$
declare
    n integer;
begin
    if not exists (
        select 1
        from private.lt_expiration_settings
        where singleton and enabled
    ) then
        return 0;
    end if;

    lock table public.lt_rooms, public.lt_room_members
    in share row exclusive mode nowait;

    update public.lt_rooms r
    set status='cleanup_pending',
        cleanup_requested_at=now()
    where r.id in (
        select a.id
        from public.lt_rooms a
        where a.status='active'
        and exists (
            select 1
            from public.lt_room_members m
            where m.room_id=a.id
            and m.is_active
        )
        and not exists (
            select 1
            from public.lt_room_members m
            where m.room_id=a.id
            and m.is_active
            and (
                m.last_seen_at is null
                or m.last_seen_at >= now()-interval '60 minutes'
            )
        )
        order by a.id
        limit 10
    );

    get diagnostics n=row_count;
    return n;
end;
$$;

revoke all on function private.lt_expire_abandoned_rooms()
from public, anon, authenticated, service_role;

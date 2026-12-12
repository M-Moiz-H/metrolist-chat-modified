create extension if not exists pg_cron;

create table private.lt_cleanup_monitor (
    singleton boolean primary key default true check(singleton),
    checked_at timestamptz not null,
    candidate_rooms bigint not null,
    protected_members bigint not null
);

alter table private.lt_cleanup_monitor
enable row level security;

revoke all on private.lt_cleanup_monitor
from public, anon, authenticated, service_role;

create function private.lt_sample_cleanup_candidates()
returns void
language sql
set search_path = ''
as $$
    insert into private.lt_cleanup_monitor(
        singleton,
        checked_at,
        candidate_rooms,
        protected_members
    )
    select true, now(),
        (
            select count(*)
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
                    or m.last_seen_at >= now() - interval '60 minutes'
                )
            )
        ),
        (
            select count(*)
            from public.lt_room_members
            where is_active
            and last_seen_at is null
        )
    on conflict(singleton) do update
    set checked_at = excluded.checked_at,
        candidate_rooms = excluded.candidate_rooms,
        protected_members = excluded.protected_members;
$$;

revoke all on function private.lt_sample_cleanup_candidates()
from public, anon, authenticated, service_role;

select private.lt_sample_cleanup_candidates();

select cron.schedule(
    'lt-cleanup-monitor',
    '*/5 * * * *',
    'select private.lt_sample_cleanup_candidates();'
);

begin;

alter table public.lt_room_members
add column voice_generation uuid
not null default gen_random_uuid();

create table private.lt_voice_eviction_queue (
    room_id uuid not null,
    participant_identity text not null,
    requested_at timestamptz not null default now(),
    next_attempt_at timestamptz not null default now(),
    attempts integer not null default 0,
    primary key (room_id, participant_identity)
);

alter table private.lt_voice_eviction_queue
enable row level security;

revoke all on private.lt_voice_eviction_queue
from public, anon, authenticated, service_role;

create index lt_voice_eviction_due_idx
on private.lt_voice_eviction_queue(next_attempt_at);

create function private.lt_rotate_voice_generation()
returns trigger
language plpgsql
set search_path=''
as $$
begin
    if new.is_active and not old.is_active then
        new.voice_generation := gen_random_uuid();
    end if;
    return new;
end;
$$;

create trigger lt_rotate_voice_generation
before update of is_active
on public.lt_room_members
for each row
execute function private.lt_rotate_voice_generation();

create function private.lt_queue_voice_eviction()
returns trigger
language plpgsql
security definer
set search_path=''
as $$
begin
    if not old.is_active then
        return null;
    end if;

    if tg_op = 'UPDATE' then
        if new.is_active then
            return null;
        end if;
    end if;

    insert into private.lt_voice_eviction_queue (
        room_id,
        participant_identity
    )
    values (
        old.room_id,
        old.user_id::text || ':' ||
        old.voice_generation::text
    )
    on conflict do nothing;

    return null;
end;
$$;

create trigger lt_queue_voice_eviction
after update of is_active or delete
on public.lt_room_members
for each row
execute function private.lt_queue_voice_eviction();

revoke all on function
private.lt_rotate_voice_generation()
from public, anon, authenticated, service_role;

revoke all on function
private.lt_queue_voice_eviction()
from public, anon, authenticated, service_role;

grant select (voice_generation)
on public.lt_room_members
to authenticated;

commit;

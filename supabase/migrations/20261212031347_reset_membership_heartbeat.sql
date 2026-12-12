create or replace function private.lt_reset_membership_heartbeat()
returns trigger
language plpgsql
set search_path = ''
as $$
begin
  if new.is_active and (tg_op = 'INSERT' or not old.is_active) then
    new.last_seen_at := null;
  end if;
  return new;
end;
$$;

revoke all on function private.lt_reset_membership_heartbeat()
from public, anon, authenticated;

create trigger lt_reset_membership_heartbeat
before insert or update of is_active
on public.lt_room_members
for each row
execute function private.lt_reset_membership_heartbeat();

alter table public.lt_room_members
add column last_seen_at timestamptz;

create or replace function public.lt_room_heartbeat(p_room_id uuid)
returns boolean
language plpgsql
security definer
set search_path = ''
as $function$
begin
  if auth.uid() is null then
    return false;
  end if;

  update public.lt_room_members
  set last_seen_at = clock_timestamp()
  where room_id = p_room_id
    and user_id = auth.uid()
    and is_active = true;

  return found;
end;
$function$;

revoke all on function public.lt_room_heartbeat(uuid)
from public, anon, authenticated;

grant execute on function public.lt_room_heartbeat(uuid)
to authenticated;

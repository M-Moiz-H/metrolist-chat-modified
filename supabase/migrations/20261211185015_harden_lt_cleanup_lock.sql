create table private.lt_cleanup_lock (
  singleton boolean primary key default true check (singleton),
  lock_token uuid,
  lease_until timestamptz,
  last_started_at timestamptz
);

insert into private.lt_cleanup_lock (singleton)
values (true)
on conflict (singleton) do nothing;

revoke all on table private.lt_cleanup_lock
from public, anon, authenticated, service_role;

create or replace function public.lt_acquire_cleanup_lock(p_lock_token uuid)
returns boolean
language plpgsql
security definer
set search_path = ''
as $function$
begin
  if p_lock_token is null then
    return false;
  end if;

  update private.lt_cleanup_lock
  set lock_token = p_lock_token,
      lease_until = clock_timestamp() + interval '10 minutes',
      last_started_at = clock_timestamp()
  where singleton = true
    and (lease_until is null or lease_until <= clock_timestamp())
    and (
      last_started_at is null
      or last_started_at <= clock_timestamp() - interval '15 seconds'
    );

  return found;
end;
$function$;

create or replace function public.lt_release_cleanup_lock(p_lock_token uuid)
returns void
language sql
security definer
set search_path = ''
as $function$
  update private.lt_cleanup_lock
  set lock_token = null,
      lease_until = null
  where singleton = true
    and lock_token = p_lock_token;
$function$;

revoke all on function public.lt_acquire_cleanup_lock(uuid)
from public, anon, authenticated;
revoke all on function public.lt_release_cleanup_lock(uuid)
from public, anon, authenticated;

grant execute on function public.lt_acquire_cleanup_lock(uuid)
to service_role;
grant execute on function public.lt_release_cleanup_lock(uuid)
to service_role;

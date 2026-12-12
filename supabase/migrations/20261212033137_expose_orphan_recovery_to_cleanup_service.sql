create or replace function public.lt_recover_orphaned_media()
returns bigint
language sql
security definer
set search_path = ''
as $$
    select private.lt_queue_orphaned_media();
$$;

revoke all on function public.lt_recover_orphaned_media()
from public, anon, authenticated;

grant execute on function public.lt_recover_orphaned_media()
to service_role;

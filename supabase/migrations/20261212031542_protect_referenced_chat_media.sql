create or replace function public.lt_get_media_cleanup_batch()
returns table(id bigint, bucket_id text, storage_path text)
language sql
security definer
set search_path = ''
as $$
    select q.id, q.bucket_id, q.storage_path
    from private.lt_media_cleanup_queue q
    where q.bucket_id = 'lt-room-media'
    and not exists (
        select 1
        from public.lt_messages m
        where m.storage_path = q.storage_path
    )
    order by q.requested_at
    limit 1000;
$$;

revoke all on function public.lt_get_media_cleanup_batch()
from public, anon, authenticated;

grant execute on function public.lt_get_media_cleanup_batch()
to service_role;

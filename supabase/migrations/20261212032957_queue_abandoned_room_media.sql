create or replace function private.lt_queue_orphaned_media()
returns bigint
language plpgsql
set search_path = ''
as $$
declare
    queued bigint;
begin
    perform pg_catalog.pg_advisory_xact_lock(731942, 1);

    insert into private.lt_media_cleanup_queue(bucket_id, storage_path)
    select o.bucket_id, o.name
    from storage.objects o
    where o.bucket_id = 'lt-room-media'
    and o.created_at < now() - interval '24 hours'
    and not exists (
        select 1
        from public.lt_rooms r
        where r.id::text = split_part(o.name, '/', 1)
    )
    and not exists (
        select 1
        from public.lt_messages m
        where m.storage_path = o.name
    )
    and not exists (
        select 1
        from private.lt_media_cleanup_queue q
        where q.bucket_id = o.bucket_id
        and q.storage_path = o.name
    )
    order by o.created_at, o.name
    limit 500;

    get diagnostics queued = row_count;
    return queued;
end;
$$;

revoke all on function private.lt_queue_orphaned_media()
from public, anon, authenticated, service_role;

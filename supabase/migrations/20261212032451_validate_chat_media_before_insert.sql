create or replace function private.lt_validate_message_media()
returns trigger
language plpgsql
security definer
set search_path = ''
as $$
begin
    if new.storage_path is null then
        return new;
    end if;

    if exists (
        select 1
        from private.lt_media_cleanup_queue q
        where q.bucket_id = 'lt-room-media'
        and q.storage_path = new.storage_path
    ) then
        raise exception 'Media is pending deletion';
    end if;

    if not exists (
        select 1
        from storage.objects o
        where o.bucket_id = 'lt-room-media'
        and o.name = new.storage_path
    ) then
        raise exception 'Uploaded media does not exist';
    end if;

    return new;
end;
$$;

revoke all on function private.lt_validate_message_media()
from public, anon, authenticated, service_role;

create trigger lt_validate_message_media
before insert or update of storage_path
on public.lt_messages
for each row
execute function private.lt_validate_message_media();

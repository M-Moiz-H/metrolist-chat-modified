create function private.lt_can_delete_upload(p_path text)
returns boolean
language sql
stable
security definer
set search_path = ''
as $$
    select auth.uid() is not null
      and split_part(p_path, '/', 2) = auth.uid()::text
      and not exists (
          select 1
          from public.lt_messages
          where storage_path = p_path
      );
$$;

revoke all on function private.lt_can_delete_upload(text)
from public, anon, authenticated;

grant execute on function private.lt_can_delete_upload(text)
to authenticated;

alter policy lt_room_media_delete_by_uploader
on storage.objects
to authenticated
using (
    bucket_id = 'lt-room-media'
    and array_length(storage.foldername(name), 1) = 2
    and private.lt_can_delete_upload(name)
);

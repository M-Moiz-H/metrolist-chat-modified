alter table public.lt_messages
  add constraint lt_messages_storage_path_owner_check
  check (
    storage_path is null or (
      storage_path like room_id::text || '/' || sender_id::text || '/%'
      and array_length(string_to_array(storage_path, '/'), 1) = 3
      and split_part(storage_path, '/', 3) ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}[.][A-Za-z0-9]{1,10}$'
    )
  );

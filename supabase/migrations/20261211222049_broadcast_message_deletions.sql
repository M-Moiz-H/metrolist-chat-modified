create or replace function private.lt_broadcast_message_deleted()
returns trigger
language plpgsql
security definer
set search_path = ''
as $function$
begin
    perform realtime.send(
        '{}'::jsonb,
        'lt_message_deleted',
        'lt-room:' || old.room_id::text,
        true
    );
    return old;
end;
$function$;

revoke all on function private.lt_broadcast_message_deleted()
from public, anon, authenticated;

create trigger lt_broadcast_message_deleted
after delete on public.lt_messages
for each row
execute function private.lt_broadcast_message_deleted();

create function private.lt_can_read_profile(p_user_id uuid)
returns boolean
language sql
stable
security definer
set search_path = ''
as $$
    select auth.uid() is not null and (
        p_user_id = auth.uid()
        or exists (
            select 1
            from public.lt_room_members me
            join public.lt_room_members other
                on other.room_id = me.room_id
            where me.user_id = auth.uid()
              and me.is_active
              and other.user_id = p_user_id
              and other.is_active
        )
        or exists (
            select 1
            from public.lt_room_members me
            join public.lt_messages msg
                on msg.room_id = me.room_id
            where me.user_id = auth.uid()
              and me.is_active
              and msg.sender_id = p_user_id
              and msg.deleted_at is null
        )
    );
$$;

revoke all on function private.lt_can_read_profile(uuid)
from public, anon, authenticated;

grant execute on function private.lt_can_read_profile(uuid)
to authenticated;

alter policy lt_profiles_read_authenticated
on public.lt_profiles
to authenticated
using (private.lt_can_read_profile(user_id));

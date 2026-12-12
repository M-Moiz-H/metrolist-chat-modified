begin;

create function public.lt_get_voice_eviction_batch()
returns table (
    room_id uuid,
    participant_identity text
)
language sql
security definer
set search_path=''
as $$
    select q.room_id, q.participant_identity
    from private.lt_voice_eviction_queue q
    where q.next_attempt_at <= now()
    order by q.next_attempt_at, q.requested_at
    limit 20;
$$;

create function public.lt_record_voice_eviction_attempt(
    p_room_id uuid,
    p_identity text,
    p_success boolean
)
returns void
language plpgsql
security definer
set search_path=''
as $$
begin
    if p_success is true then
        delete from private.lt_voice_eviction_queue q
        where q.room_id = p_room_id
          and q.participant_identity = p_identity
          and q.requested_at <
              now() - interval '10 minutes';

        if found then
            return;
        end if;
    end if;

    update private.lt_voice_eviction_queue q
    set attempts = least(q.attempts + 1, 1000000),
        next_attempt_at = now() +
            case
                when p_success is true
                    then interval '30 seconds'
                else make_interval(
                    secs => least(
                        900,
                        15 * power(
                            2,
                            least(q.attempts, 6)
                        )::integer
                    )
                )
            end
    where q.room_id = p_room_id
      and q.participant_identity = p_identity;
end;
$$;

revoke all on function
public.lt_get_voice_eviction_batch()
from public, anon, authenticated, service_role;

revoke all on function
public.lt_record_voice_eviction_attempt(uuid,text,boolean)
from public, anon, authenticated, service_role;

grant execute on function
public.lt_get_voice_eviction_batch()
to service_role;

grant execute on function
public.lt_record_voice_eviction_attempt(uuid,text,boolean)
to service_role;

commit;

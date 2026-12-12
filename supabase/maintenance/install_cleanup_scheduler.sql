begin;

create extension if not exists pg_net;

-- Scheduler credential stays inside Vault.
do $$
begin
    if not exists (
        select 1 from vault.secrets
        where name = 'lt_cleanup_scheduler_token'
    ) then
        perform vault.create_secret(
            replace(gen_random_uuid()::text, '-', '') ||
            replace(gen_random_uuid()::text, '-', ''),
            'lt_cleanup_scheduler_token',
            'Internal Listen Together maintenance credential'
        );
    end if;
end;
$$;

create or replace function public.lt_verify_cleanup_scheduler(
    p_token text
)
returns boolean
language sql
security definer
set search_path = ''
as $$
    select coalesce(
        length(p_token) = 64
        and exists (
            select 1
            from vault.decrypted_secrets
            where name = 'lt_cleanup_scheduler_token'
              and decrypted_secret = p_token
        ),
        false
    );
$$;

revoke all on function
public.lt_verify_cleanup_scheduler(text)
from public, anon, authenticated, service_role;

grant execute on function
public.lt_verify_cleanup_scheduler(text)
to service_role;

create or replace function private.lt_dispatch_cleanup()
returns bigint
language plpgsql
set search_path = ''
as $$
declare
    v_token text;
    v_request bigint;
begin
    select decrypted_secret
    into strict v_token
    from vault.decrypted_secrets
    where name = 'lt_cleanup_scheduler_token';

    select net.http_post(
        url := 'https://lvcmtmuzavizbfimuthy.supabase.co/functions/v1/lt-room-cleanup',
        body := '{}'::jsonb,
        headers := jsonb_build_object(
            'Content-Type', 'application/json',
            'Authorization', 'Bearer ' || v_token
        ),
        timeout_milliseconds := 30000
    )
    into v_request;

    return v_request;
end;
$$;

revoke all on function private.lt_dispatch_cleanup()
from public, anon, authenticated, service_role;

-- Install only after the compatible Edge Function is deployed.
-- Expiration remains protected by its existing disabled switch.

commit;

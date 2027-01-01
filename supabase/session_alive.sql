-- Status: prepared and tested on a local database, NOT applied to the live one yet (waiting for the owner).
-- A login that was ended ("This wasn't me", a password change, sign out) stops working at the database at once.
-- Without this, the pass (JWT) a phone already holds keeps working until it runs out, up to an hour later.
-- It runs before every request to the database API and looks up one row by its primary key.
-- Requests without a login (visitors, the server functions' own key) are not looked at. If the check itself ever fails, the
-- request goes on as before: a fault here must never lock people out.
create or replace function public.nook_session_alive() returns void
language plpgsql stable security definer set search_path = '' as $$
declare sid text; gone boolean := false;
begin
  begin
    sid := nullif(current_setting('request.jwt.claims', true), '')::jsonb ->> 'session_id';
    if sid is null or sid = '' then return; end if;
    gone := not exists (select 1 from auth.sessions s where s.id = sid::uuid);
  exception when others then return;
  end;
  if gone then
    raise sqlstate 'PT401' using message = 'JWT session ended', hint = 'Sign in again';
  end if;
end $$;
revoke all on function public.nook_session_alive() from public;
grant execute on function public.nook_session_alive() to anon, authenticated, service_role;

alter role authenticator set pgrst.db_pre_request = 'public.nook_session_alive';
notify pgrst, 'reload config';

-- To turn it off again:
--   alter role authenticator reset pgrst.db_pre_request; notify pgrst, 'reload config';

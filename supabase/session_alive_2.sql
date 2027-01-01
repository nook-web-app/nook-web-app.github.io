-- Status: applied to the live database on 2027-01-01 and tested there (19 checks) with two throwaway accounts.
-- The same for chat photos and live messages, which do not pass through the database API (see session_alive.sql): the photo store asks the
-- access rules on every request, and the live connection asks them for every message with the login that listens.
-- Restrictive: these only ever take away, the rules that decide who may see what stay as they are. A fault in the check lets things go on.
begin;
create or replace function public.nook_login_ok() returns boolean
language plpgsql stable security definer set search_path = '' as $$
declare sid text;
begin
  sid := nullif(current_setting('request.jwt.claims', true), '')::jsonb ->> 'session_id';
  if sid is null or sid = '' then return true; end if;
  return exists (select 1 from auth.sessions s where s.id = sid::uuid);
exception when others then return true;
end $$;
revoke all on function public.nook_login_ok() from public;
grant execute on function public.nook_login_ok() to anon, authenticated, service_role;
drop policy if exists "ended logins see nothing" on public.messages;
create policy "ended logins see nothing" on public.messages as restrictive for select to authenticated using ((select public.nook_login_ok()));
drop policy if exists "ended logins see nothing" on public.notifications;
create policy "ended logins see nothing" on public.notifications as restrictive for select to authenticated using ((select public.nook_login_ok()));
drop policy if exists "ended logins do nothing" on storage.objects;
create policy "ended logins do nothing" on storage.objects as restrictive for all to authenticated using ((select public.nook_login_ok())) with check ((select public.nook_login_ok()));
commit;

-- To turn it off again:
--   drop policy "ended logins see nothing" on public.messages; drop policy "ended logins see nothing" on public.notifications;
--   drop policy "ended logins do nothing" on storage.objects;

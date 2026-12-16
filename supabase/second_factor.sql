-- applied by hand on the Mumbai project (2026-12-05): the second step of every sign in and of every change to the login
-- (password, email, a new passkey, "This wasn't me"). The step is the authenticator code when the account has one, else a code by email.
-- The email code is the login server's reauthentication code (GET /auth/v1/reauthenticate, sent with the "Reauthentication" template);
-- the login server keeps only sha224(email || code), which is checked here and then used up.

-- 5 wrong codes inside 15 minutes lock the check for that account (audit_fixes_9.sql)
create table if not exists public.nook_code_fails (
  user_id uuid primary key,
  fails int not null default 0,
  since timestamptz not null default now()
);
alter table public.nook_code_fails enable row level security;
revoke all on public.nook_code_fails from anon, authenticated, public;

create or replace function public.nook_code_check(p_user uuid, p_code text) returns text
language plpgsql security definer set search_path = auth, public as $$
declare u record;
begin
  if p_code is null or p_code !~ '^[0-9]{6,10}$' then return 'wrong'; end if;
  if exists (select 1 from public.nook_code_fails f where f.user_id = p_user and f.since > now() - interval '15 minutes' and f.fails >= 5) then
    return 'wrong';
  end if;
  select email, reauthentication_token, reauthentication_sent_at into u from auth.users where id = p_user;
  if not found or coalesce(u.reauthentication_token, '') = '' then return 'none'; end if;
  if u.reauthentication_sent_at is null or u.reauthentication_sent_at < now() - interval '15 minutes' then return 'expired'; end if;
  if u.reauthentication_token <> encode(sha224(convert_to(coalesce(u.email, '') || p_code, 'UTF8')), 'hex') then
    insert into public.nook_code_fails as f (user_id, fails, since) values (p_user, 1, now())
    on conflict (user_id) do update set
      fails = case when f.since > now() - interval '15 minutes' then f.fails + 1 else 1 end,
      since = case when f.since > now() - interval '15 minutes' then f.since else now() end;
    return 'wrong';
  end if;
  update auth.users set reauthentication_token = '' where id = p_user;
  delete from auth.one_time_tokens where user_id = p_user and token_type = 'reauthentication_token';
  delete from public.nook_code_fails where user_id = p_user;
  return 'ok';
end $$;
revoke execute on function public.nook_code_check(uuid, text) from public, anon, authenticated;
grant execute on function public.nook_code_check(uuid, text) to service_role;

-- a session that passed the second step a moment ago is not asked again for 10 minutes (one code for a password and an email change in a row)
create table if not exists public.nook_stepup (session_id uuid primary key, user_id uuid not null, until timestamptz not null);
alter table public.nook_stepup enable row level security;
revoke all on public.nook_stepup from anon, authenticated, public;

-- a login made from an email (a reset link, or the one-time link a passkey sign in uses) is only handed out when Nook asked for it just
-- before; asked for straight at the login server (around the authenticator and the password), the custom access token hook refuses it
create table if not exists public.nook_session_tickets (user_id uuid not null, kind text not null, expires_at timestamptz not null, primary key (user_id, kind));
alter table public.nook_session_tickets enable row level security;
revoke all on public.nook_session_tickets from anon, authenticated, public;
create or replace function public.nook_session_ticket(p_user uuid, p_kind text, p_secs int) returns void
language sql security definer set search_path = public as $$
  insert into public.nook_session_tickets (user_id, kind, expires_at) values (p_user, p_kind, now() + make_interval(secs => p_secs))
  on conflict (user_id, kind) do update set expires_at = excluded.expires_at $$;
revoke execute on function public.nook_session_ticket(uuid, text, int) from public, anon, authenticated;
grant execute on function public.nook_session_ticket(uuid, text, int) to service_role;

-- the login server names its email links "otp", "magiclink", "recovery" or "email" in ways that do not follow the kind of link, so any
-- ticket Nook granted just before counts: the reset email and the passkey sign in (totp, passkey), the signup confirmation and the email
-- change links (signin)
create or replace function public.nook_token_hook(event jsonb) returns jsonb
language plpgsql security definer set search_path = public as $$
declare m text := coalesce(event->>'authentication_method', '');
begin
  if m in ('otp', 'magiclink', 'recovery', 'email') and not exists (
    select 1 from public.nook_session_tickets t
    where t.user_id = (event->>'user_id')::uuid and t.expires_at > now()) then
    return jsonb_build_object('error', jsonb_build_object('http_code', 403, 'message', 'Sign in through the Nook app or website.'));
  end if;
  return jsonb_build_object('claims', event->'claims');
end $$;
grant usage on schema public to supabase_auth_admin;
grant execute on function public.nook_token_hook(jsonb) to supabase_auth_admin;
revoke execute on function public.nook_token_hook(jsonb) from public, anon, authenticated;

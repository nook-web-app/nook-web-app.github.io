-- applied by hand on the Mumbai project (2026-12-04): an email change only through the signin function, which holds back new devices
create table if not exists public.nook_email_tickets (user_id uuid primary key, new_email text not null, expires_at timestamptz not null);
alter table public.nook_email_tickets enable row level security;
revoke all on public.nook_email_tickets from anon, authenticated, public;
create or replace function public.nook_session_started(p_sid uuid) returns timestamptz
language sql security definer set search_path = auth, public stable as $$ select created_at from auth.sessions where id = p_sid $$;
revoke execute on function public.nook_session_started(uuid) from public, anon, authenticated;
grant execute on function public.nook_session_started(uuid) to service_role;
create or replace function public.nook_email_ticket(p_user uuid, p_email text) returns void
language sql security definer set search_path = public as $$
  insert into public.nook_email_tickets (user_id, new_email, expires_at) values (p_user, lower(p_email), now() + interval '10 minutes')
  on conflict (user_id) do update set new_email = excluded.new_email, expires_at = excluded.expires_at $$;
revoke execute on function public.nook_email_ticket(uuid, text) from public, anon, authenticated;
grant execute on function public.nook_email_ticket(uuid, text) to service_role;
create or replace function public.nook_email_change_guard() returns trigger
language plpgsql security definer set search_path = public as $$
begin
  if coalesce(new.email_change, '') <> '' and new.email_change is distinct from old.email_change then
    if not exists (select 1 from public.nook_email_tickets t where t.user_id = new.id and t.new_email = lower(new.email_change) and t.expires_at > now()) then
      raise exception 'email change must go through Nook' using errcode = '42501';
    end if;
    delete from public.nook_email_tickets where user_id = new.id;
  end if;
  return new;
end $$;
revoke execute on function public.nook_email_change_guard() from public, anon, authenticated;
drop trigger if exists nook_email_change_guard on auth.users;
create trigger nook_email_change_guard before update of email_change on auth.users for each row execute function public.nook_email_change_guard();

-- the same for the password: only a change Nook allowed just now (signin setpw, the old-password upgrade, totp recover) goes through
create table if not exists public.nook_pw_tickets (user_id uuid primary key, expires_at timestamptz not null);
alter table public.nook_pw_tickets enable row level security;
revoke all on public.nook_pw_tickets from anon, authenticated, public;
create or replace function public.nook_pw_ticket(p_user uuid) returns void
language sql security definer set search_path = public as $$
  insert into public.nook_pw_tickets (user_id, expires_at) values (p_user, now() + interval '2 minutes')
  on conflict (user_id) do update set expires_at = excluded.expires_at $$;
revoke execute on function public.nook_pw_ticket(uuid) from public, anon, authenticated;
grant execute on function public.nook_pw_ticket(uuid) to service_role;
create or replace function public.nook_pw_change_guard() returns trigger
language plpgsql security definer set search_path = public as $$
begin
  if new.encrypted_password is distinct from old.encrypted_password then
    if not exists (select 1 from public.nook_pw_tickets t where t.user_id = new.id and t.expires_at > now()) then
      raise exception 'password change must go through Nook' using errcode = '42501';
    end if;
    delete from public.nook_pw_tickets where user_id = new.id;
  end if;
  return new;
end $$;
revoke execute on function public.nook_pw_change_guard() from public, anon, authenticated;
drop trigger if exists nook_pw_change_guard on auth.users;
create trigger nook_pw_change_guard before update of encrypted_password on auth.users for each row execute function public.nook_pw_change_guard();

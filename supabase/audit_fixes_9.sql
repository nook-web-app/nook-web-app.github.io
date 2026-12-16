-- Audit fixes, part 9. Paste this whole file in the Supabase SQL editor and run it once. Safe to run again.
-- (Written 2026-12-16 from the read-only audit. Not applied to any database yet.)

-- 1. the post read policy is for signed-in people only (archive_posts.sql had widened it to anon)
do $$ begin
  if exists (select 1 from pg_policies where schemaname = 'public' and tablename = 'posts' and policyname = 'anyone can read posts') then
    alter policy "anyone can read posts" on public.posts to authenticated;
  end if;
end $$;

-- 2. maintenance functions are for the server only (the sweep deletes auth users)
do $$ begin
  if to_regprocedure('public.nook_clean_logs()') is not null then
    revoke all on function public.nook_clean_logs() from public, anon, authenticated;
    grant execute on function public.nook_clean_logs() to service_role;
  end if;
  if to_regprocedure('public.nook_sweep_archives()') is not null then
    revoke all on function public.nook_sweep_archives() from public, anon, authenticated;
    grant execute on function public.nook_sweep_archives() to service_role;
  end if;
end $$;

-- 3. the email code of the second step: 5 wrong codes inside 15 minutes lock the check for that account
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

-- 4. the email key (a keyed hash of any address) is for the server only, not for signed-in people
do $$ begin
  if to_regprocedure('public.nook_email_key(text)') is not null then
    revoke all on function public.nook_email_key(text) from public, anon, authenticated;
    grant execute on function public.nook_email_key(text) to service_role;
  end if;
end $$;

-- 5. post share and save counts only for posts the caller may read (not for any post id)
create or replace function public.post_share_save_stats(p_ids uuid[])
returns table (post_id uuid, shares integer, saves integer, i_shared boolean, i_saved boolean)
language sql stable security definer set search_path = public
as $$
  select i,
    (select count(*)::int from public.post_shares s where s.post_id = i),
    (select count(*)::int from public.post_saves v where v.post_id = i),
    exists (select 1 from public.post_shares s where s.post_id = i and s.user_id = auth.uid()),
    exists (select 1 from public.post_saves v where v.post_id = i and v.user_id = auth.uid())
  from unnest(p_ids[1:500]) as i
  where auth.uid() is not null
    and exists (select 1 from public.posts p where p.id = i
                and (p.user_id = auth.uid() or (p.archived_at is null and p.mod_status = 'safe')));
$$;
revoke all on function public.post_share_save_stats(uuid[]) from public, anon;
grant execute on function public.post_share_save_stats(uuid[]) to authenticated;

-- 6. two pure helpers: signed-in people and the server may call them, anonymous callers may not
do $$ begin
  if to_regprocedure('public.nook_media_ok(text,text,uuid)') is not null then
    revoke all on function public.nook_media_ok(text, text, uuid) from public, anon;
    grant execute on function public.nook_media_ok(text, text, uuid) to authenticated, service_role;
  end if;
  if to_regprocedure('public.nook_email_norm(text)') is not null then
    revoke all on function public.nook_email_norm(text) from public, anon;
    grant execute on function public.nook_email_norm(text) to authenticated, service_role;
  end if;
end $$;

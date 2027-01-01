-- Status: applied to the live database on 2027-01-01.
-- 1. delete_my_account() erased an account at once, without a code and without the 30 days; nothing used it. Deleting goes only through the
--    delete-account function now, which asks for the second step.
revoke all on function public.delete_my_account() from public, anon, authenticated;
-- 2. the picture link used in emails answers "hidden" for an account that is banned, held, deleted, or whose picture was not checked yet.
create or replace function public.nook_pfp_by_key(p_key text) returns text
language sql stable security definer set search_path to 'public', 'auth' as $$
  select case when a.avatar_mod = 'safe' and not a.deactivated and not a.age_hold and (u.banned_until is null or u.banned_until <= now())
      and not exists (select 1 from public.bans b where b.user_id = a.id) then a.avatar else 'hidden' end
  from auth.users u join public.accounts a on a.id = u.id
  where length(p_key) = 36 and u.raw_user_meta_data->>'pfp_key' = p_key limit 1 $$;
revoke all on function public.nook_pfp_by_key(text) from public, anon, authenticated;
-- 3. nook_code_check (emailed codes): 20 wrong codes in 15 minutes instead of 5. The strict count (5) is per place or login in the signin
--    function, so one stranger cannot use up the tries of the owner.
do $$ declare d text := pg_get_functiondef('public.nook_code_check(uuid,text)'::regprocedure);
begin execute replace(d, 'f.fails >= 5', 'f.fails >= 20'); end $$;

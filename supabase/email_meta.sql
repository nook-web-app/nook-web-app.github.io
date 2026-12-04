-- applied by hand on the Mumbai project (2026-12-04): the login keeps a copy of the name, username and a profile picture link,
-- so Supabase's emails can show who they are about (templates use .Data.name, .Data.username, .Data.pfp, .Data.initial)
create or replace function public.nook_sync_meta() returns trigger
language plpgsql security definer set search_path = public, auth, extensions as $$
declare k text; pic text;
begin
  select coalesce(nullif(raw_user_meta_data->>'pfp_key', ''), encode(extensions.gen_random_bytes(18), 'hex')) into k from auth.users where id = new.id;
  if k is null then return new; end if;
  pic := case when coalesce(new.avatar, '') <> '' then 'https://dekvjxjwjknfydswkihy.supabase.co/functions/v1/pfp?k=' || k || '&v=' || left(md5(new.avatar), 8) else '' end;
  update auth.users set raw_user_meta_data = coalesce(raw_user_meta_data, '{}'::jsonb) || jsonb_build_object(
    'pfp_key', k, 'pfp', pic, 'username', new.username, 'name', coalesce(nullif(new.display_name, ''), new.username),
    'initial', upper(left(coalesce(nullif(new.display_name, ''), new.username, '?'), 1)))
  where id = new.id;
  return new;
end $$;
revoke execute on function public.nook_sync_meta() from public, anon, authenticated;
drop trigger if exists nook_sync_meta on public.accounts;
create trigger nook_sync_meta after insert or update of username, display_name, avatar on public.accounts for each row execute function public.nook_sync_meta();
create or replace function public.nook_pfp_by_key(p_key text) returns text
language sql security definer set search_path = public, auth stable as $$
  select a.avatar from auth.users u join public.accounts a on a.id = u.id
  where length(p_key) = 36 and u.raw_user_meta_data->>'pfp_key' = p_key limit 1 $$;
revoke execute on function public.nook_pfp_by_key(text) from public, anon, authenticated;
grant execute on function public.nook_pfp_by_key(text) to service_role;
update public.accounts set username = username;

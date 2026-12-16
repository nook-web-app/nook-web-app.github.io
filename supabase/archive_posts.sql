-- Archive a post (2026-12-07): an archived post is only seen by its author (in "Archived" in settings); it leaves the feeds and the
-- profile for everyone. Applied by hand on the Mumbai database (no migration history there).
alter table public.posts add column if not exists archived_at timestamptz;
grant update (archived_at) on public.posts to authenticated;
drop policy "anyone can read posts" on public.posts;
create policy "anyone can read posts" on public.posts for select to authenticated using (
  (user_id = (select auth.uid()))
  or (archived_at is null and mod_status = 'safe'
      and not exists (select 1 from public.accounts a where a.id = posts.user_id and a.deactivated)
      and not exists (select 1 from public.blocks b where b.blocker_id = posts.user_id and b.blocked_id = (select auth.uid()))));
create or replace view public.posts_feed with (security_invoker = true) as
 select id, user_id, body, created_at, parent_id,
   case when pg_column_size(media_url) > 4000 then null::text else media_url end as media_url,
   (pg_column_size(media_url) > 4000) as media_inline, edited_at
 from public.posts where archived_at is null;
-- a new post is never archived; the time of an archive is the server's
create or replace function public.nook_posts_archive_guard() returns trigger language plpgsql as $$
begin
  if tg_op = 'INSERT' then new.archived_at := null;
  elsif auth.uid() is not null and new.archived_at is distinct from old.archived_at and new.archived_at is not null then new.archived_at := now();
  end if;
  return new;
end $$;
drop trigger if exists nook_posts_archive_guard on public.posts;
create trigger nook_posts_archive_guard before insert or update of archived_at on public.posts for each row execute function public.nook_posts_archive_guard();

-- Status: applied to the live database on 2027-01-01. The Mumbai database was copied without the access rules of the private live channels,
-- so every phone was refused there: no typing signs, and a deleted message only left the other screen at the next check.
-- Each person hears only their own two lines. Nobody sends on them directly: the live server lets only the owner open a line, so a typing
-- sign goes through nook_typing, which puts in the name of who really sent it and only serves a mutual follower who is not blocked.
begin;
drop policy if exists "tp receive own" on realtime.messages;
create policy "tp receive own" on realtime.messages for select to authenticated
  using (extension = 'broadcast' and realtime.topic() = 'tp-' || (select auth.uid())::text and (select public.nook_login_ok()));
drop policy if exists "dmdel receive own" on realtime.messages;
create policy "dmdel receive own" on realtime.messages for select to authenticated
  using (extension = 'broadcast' and realtime.topic() = 'dmdel-' || (select auth.uid())::text and (select public.nook_login_ok()));
drop policy if exists "tp send to mutual" on realtime.messages;
create or replace function public.nook_typing(p_to uuid, p_on boolean) returns void
language plpgsql volatile security definer set search_path = '' as $$
begin
  if p_to is null or not coalesce(public.nook_tp_send_ok('tp-' || p_to::text), false) then return; end if;
  perform realtime.send(jsonb_build_object('from', auth.uid(), 'on', coalesce(p_on, false)), 'typing', 'tp-' || p_to::text, true);
end $$;
revoke all on function public.nook_typing(uuid, boolean) from public, anon;
grant execute on function public.nook_typing(uuid, boolean) to authenticated;
commit;

-- Status: NOT applied yet. The Mumbai database was copied without the access rules of the private live channels, so every phone is refused
-- there: no typing signs, and a deleted message only goes from the other screen at the next check. These are the same rules as in
-- migrations 20261026017000, 20261026020000 and 20261027005000: each person hears only their own channels, and only a mutual follower who
-- is not blocked may send a typing sign.
begin;
drop policy if exists "tp receive own" on realtime.messages;
create policy "tp receive own" on realtime.messages for select to authenticated
  using (extension = 'broadcast' and realtime.topic() = 'tp-' || (select auth.uid())::text and (select public.nook_login_ok()));
drop policy if exists "dmdel receive own" on realtime.messages;
create policy "dmdel receive own" on realtime.messages for select to authenticated
  using (extension = 'broadcast' and realtime.topic() = 'dmdel-' || (select auth.uid())::text and (select public.nook_login_ok()));
drop policy if exists "tp send to mutual" on realtime.messages;
create policy "tp send to mutual" on realtime.messages for insert to authenticated
  with check (extension = 'broadcast' and public.nook_tp_send_ok(realtime.topic()) and (select public.nook_login_ok()));
commit;

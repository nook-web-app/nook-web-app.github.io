-- Status: applied to the live database on 2027-01-01.
-- The download of a banned account's data (ban-export): wrong passwords are counted per place (5) and for the account (40), so a stranger cannot
-- use up the tries of the person whose data it is. The password as typed (p_alt) only counts for accounts made before passwords were mixed with
-- the server secret; on a newer account a plain password was set around Nook's rules. Both are always compared, so the time tells nothing.
create or replace function public.nook_ban_check(p_email text, p_password text, p_alt text, p_place text)
returns table(uid uuid, locked_until timestamptz)
language plpgsql security definer set search_path to 'public', 'extensions' as $$
declare v_mail text := lower(btrim(coalesce(p_email, ''))); v_near text; v_wide text; v_id uuid; v_hash text; v_old boolean := false; v_until timestamptz; a boolean; b boolean;
begin
  if v_mail = '' or length(v_mail) > 254 or coalesce(p_password, '') = '' or length(p_password) > 200 then return query select null::uuid, null::timestamptz; return; end if;
  v_near := 'b:' || v_mail || '|' || left(coalesce(p_place, ''), 40); v_wide := 'bw:' || v_mail;
  v_until := public.nook_login_gate(v_near);
  if v_until is not null then return query select null::uuid, v_until; return; end if;
  v_until := public.nook_login_gate(v_wide, 40, 15, 360);
  if v_until is not null then return query select null::uuid, v_until; return; end if;
  select u.id, u.encrypted_password, u.created_at < '2026-11-15'::timestamptz into v_id, v_hash, v_old
    from auth.users u join public.ban_archive x on x.user_id = u.id where lower(u.email) = v_mail and x.expires_at > now() limit 1;
  if v_hash is null or v_hash = '' then v_hash := crypt('nook-dummy', gen_salt('bf', 10)); v_id := null; end if;
  a := crypt(p_password, v_hash) = v_hash;
  b := crypt(left(coalesce(p_alt, ''), 200), v_hash) = v_hash;
  if v_id is not null and (a or (b and v_old and length(p_alt) <= 200)) then
    perform public.nook_login_ok(v_near); perform public.nook_login_ok(v_wide);
    return query select v_id, null::timestamptz; return;
  end if;
  perform public.nook_login_fail(v_wide, 40, 15, 360);
  return query select null::uuid, f.locked_until from public.nook_login_fail(v_near) f;
end $$;
revoke all on function public.nook_ban_check(text, text, text, text) from public, anon, authenticated;
grant execute on function public.nook_ban_check(text, text, text, text) to service_role;
-- the older versions, used by nothing: nobody may call them any more
revoke all on function public.nook_ban_check(text, text) from public, anon, authenticated, service_role;
revoke all on function public.nook_ban_check(text, text, text) from public, anon, authenticated, service_role;
revoke all on function public.nook_ban_login(text, text) from public, anon, authenticated, service_role;

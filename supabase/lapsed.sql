-- applied by hand on the Mumbai project (2026-12-05): the idle account emails (see supabase/functions/lapsed).
-- stage: 30, 90, then 365 (yearly). login_at is the last sign in the email was based on; a later sign in restarts the count.
create table if not exists public.nook_lapse (user_id uuid primary key, stage int not null, sent_at timestamptz not null, login_at timestamptz not null);
alter table public.nook_lapse enable row level security;
revoke all on public.nook_lapse from anon, authenticated, public;

-- once a day, 09:17 UTC, with the same secret the other timers use
select cron.unschedule('nook-lapsed') where exists (select 1 from cron.job where jobname = 'nook-lapsed');
select cron.schedule('nook-lapsed', '17 9 * * *', $$select net.http_post(
  url := 'https://dekvjxjwjknfydswkihy.supabase.co/functions/v1/lapsed?forceFunctionRegion=ap-south-1',
  headers := jsonb_build_object('Content-Type', 'application/json', 'x-nook-secret', public.nook_purge_secret()),
  body := '{}'::jsonb)$$);

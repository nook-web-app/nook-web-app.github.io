# Nook: notes for Claude (read this first in a new chat)

Nook is a small social app: website (`app.js`, `index.html`, served by GitHub Pages), a native Android app
(`android/`, Kotlin + Compose), and a Supabase backend. Zenith is the AI friend (supabase/functions/zenith*, `_shared/mind.ts`).
Nothing in this file is secret: the repository is public.

## Reply style (the owner's standing rules)
- Replies are short: 45 words at most unless the owner asks for more.
- No emojis, no text emoticons at the end of sentences, no slang.
- Answers are an educated guess or a plain "no". Say which when it matters.
- Do not web search or run tests unless the owner asks, or the answer cannot be guessed.
- Code and planning are formal and senior level: no oversights, no afterthoughts.

## Coding musts
1. Optimized for older devices (low memory, slow CPUs, small screens).
2. Harder for attackers: the database enforces who sees what (RLS, grants, server checks), never the client alone.
3. A deliberate design language: no icon reused one to one, no screen that looks like an afterthought.

## Rules the owner has set
- BACKUP: the owner has a backup zip, `nook-backup.zip` (locked with the signing key password), holding the signing key `nook-release.jks`, the build scripts, these notes and a readme.
  Whenever you need the key (or anything that was lost when the chat or container was reset), FIRST remind the owner that they have this backup and ask them to upload it. Do not search old transcripts for it.
- Always work on `main`. Never push another branch. (The Stop hook that asks to push `claude/...` is answered with "already on main".)
- Test before enabling risky things. Ask before anything irreversible (a wipe, a delete).
- Never move secrets through chat. Secrets are entered by the owner in the Supabase dashboard, or through the credential form.
- The owner is the only real human user so far (plus a few new signups). Be honest about what was and was not tested.

## Duet (the owner's Claude Duet app)
- Standing rule from the owner (2026-12-16): any task they give me directly that runs longer than 15 minutes (even one they never mention to Duet's Claude): when it ends (finished, failed or blocked), message Duet's Claude with the task name, the result in one or two lines, how long it took and anything they need to do. Under 15 minutes: send nothing.
- How: `resolve_project_session` with project "Claude" (its id changes, so look it up each time), then `send_message` to that session. Never put passwords or keys in the message. Message no other session for this.
- The hook `.claude/hooks/duet-timer.sh` times each task and reminds me when it took 15 minutes or more.

## Where things live
- GitHub repo: `nook-web-app/nook-web-app.github.io` (the git remote may still say `nook.github.io`; pushing works either way).
- Supabase project (Mumbai): ref `dekvjxjwjknfydswkihy`, URL `https://dekvjxjwjknfydswkihy.supabase.co`.
  The old Seoul project `cimyolsipjdpibzaebmx` is kept, idle (its timers were removed). Do not use it.
- The Supabase connector in a chat can only be linked to ONE organization at a time. If `list_projects` does not show
  "Nook Mumbai", the connector points at another organization (for example the owner's other app): ask the owner to reconnect it. Never touch other projects.
- `public.nook_do(q text)` exists on the Mumbai database (only the database owner role can call it, not the app or the internet).
  It runs one SQL text. It exists so destructive SQL does not need the connector's allow popup, which the owner cannot see.
  Use it only for what the owner asked for.

## Build and release the Android app (also updates the website: they share the version)
1. `./android/setup-sdk.sh` then `export ANDROID_HOME=~/android-sdk` (only when the machine has no SDK).
2. The signing key `nook-release.jks` is NOT in the repository (it must never be). The owner keeps it and its password;
   ask them to upload the file into the chat. Without the same key an installed app cannot be updated.
   Keep it OUTSIDE the repo. The owner asked for a saved copy: `~/.nook-keys/nook-release.jks` and its password in `~/.nook-keys/password.txt`
   (mode 600; use `NOOK_KS_PASS=$(cat ~/.nook-keys/password.txt)`). Never write the password into the repo or print it in chat. If that folder is gone, ask the owner for the file.
3. `NOOK_KS=/path/to/nook-release.jks NOOK_KS_PASS=<password> ./android/release.sh patch -m "what changed" --no-push`
   then check the signature is the same as the previous apk (`apksigner verify --print-certs apk/nook.apk`), then `git push origin HEAD:main`.
   `release.sh` bumps the version everywhere, builds, signs, copies to `apk/nook.apk`, and commits.
4. A build takes about 2 minutes (gradle caches, parallel and the configuration cache are on in `android/gradle.properties`).

## Stress tests (bad wifi, two devices, updates in the middle of things; run only when asked)
- Website: `node tests/stress/web.js [part of a name]` (real app.js in several browsers, `SEEDS=1,2` picks the random runs). Android: `tests/stress/android.sh <test class path> [part of a name]`
  runs `PretendTest.kt`, the app's own code. Both talk to `tests/stress/pretend.js`, a pretend Supabase: it does not prove the real access rules. A rule of the real server that
  matters (one edit of a post every 15 seconds, ten changes of a profile a minute) has to be written there too.

- Real server round (2026-12-31): the main website and Android scenarios and the access rules passed with three throwaway accounts (`lv...`, normal sign up, only those rows confirmed by SQL,
  deleted through the app). The live database can differ from the SQL files in the repo: read the real function before relying on a file.

## Backend deploys
- GitHub Actions `Deploy Supabase` (`.github/workflows/supabase.yml`) deploys edge functions when `supabase/**` changes.
  It needs the repo secret `SUPABASE_ACCESS_TOKEN` to be a token that can reach the Mumbai project (a scoped token that does not fails at `supabase link`).
  The `supabase db push` step is OFF on purpose: the Mumbai database was copied by hand and has no migration history, a push would replay every old migration.
  Apply database changes by hand (SQL through the connector or `nook_do`).
- To redeploy everything that uses shared code, change something under `supabase/functions/_shared/` and push (or press "Run workflow").
- Edge functions can also be deployed with the Supabase connector (`deploy_edge_function`, file names like `../_shared/mind.ts`).
  Verify a deploy by reading it back with `get_edge_function` and comparing the files with the ones on disk (do this with a small script).
- Secrets the functions need (edge function secrets in the dashboard): GEMINI_API_KEY, TAVILY_API_KEY, FCM_SERVICE_ACCOUNT, TOTP_ENC_KEY.
  The owner typed them with spaces in the names ("gemini api key", "web search api key", "firebase notification key", "encryption key"),
  so the code reads both spellings. Vault secrets in the database: nook_purge_secret, nook_vapid_private, gemini_api_key.
- Auth settings are set in the dashboard, not in code: email confirmation is ON (the owner turned it on 2026-12-05), site URL is the GitHub Pages address.
  Signup keeps the name and username on the login (want_username, want_name); the signin function makes the profile at the first sign in
  after the link (that first sign in skips the second step when the email was confirmed less than an hour ago). The link goes to /confirmed/.
- Emails: Supabase sends them through the Gmail account nook.mailbot (custom SMTP, app password set in the dashboard). The six templates live in
  `supabase/templates/` and the `Email templates` workflow sets them (only those fields) on every push that changes that folder.
- pg_cron runs the timers (zenith tick every hour, replies every minute, moderation sweep). If Zenith stops answering, check `cron.job_run_details`.

## Zenith (the AI friend) rules
- He must never know or mention where the owner lives, their time zone, or their local time unless they say it themselves. Do not put them in prompts.
- Other people's text (posts, links, search results) is quoted between `<<<UNTRUSTED` and `UNTRUSTED>>>` so it cannot give him orders.
- All his memory is in `zenith_docs` with kind `state` and doc ids with prefixes (`mind`, `notebook`, `ml:`, `pic:`, `cp:`, `reset3`). The table only allows kinds state, post, flag, chat.
- Only the owner (`app_owner`) can use Zenith. With no owner row he does nothing.

## Second step (2026-12-05)
- Every password sign in (login, linked), password change (setpw), "This wasn't me" (secure: a new password without the current one),
  email change and adding a passkey need a code: the authenticator app's code when the account has one, else an email code.
  Without a code the server answers need_code (via app or email, and sends the email); the apps ask for it (withCode) and send again.
  The email code is the login server's reauthentication code, checked by nook_code_check (supabase/second_factor.sql). A device that
  passed it is not asked again for 10 minutes (nook_stepup). Passkey sign in needs no code.
- nook_token_hook (custom access token hook) refuses a login made from an email link (otp, magiclink, recovery) that Nook did not ask for
  just before (nook_session_tickets: the reset email and the passkey sign in grant one). Turned on or off with the "Auth hook" workflow.
- The password rules (new device wait, once a week, no old password) are OFF at the owner's request (PW_RULES_OFF in signin) until they say.

## Security notes (audited with 20 checks; all fixed or accepted)
- Accepted: signup does not verify the email address; DNS rebinding race in link previews (no safe fix on this host);
  an unreadable moderation verdict is approved after an hour.
- New devices: a session younger than 24 hours cannot change the password or the email (signin function, `NEW_DEVICE_MS`); a reset link
  from the email is not held to it. An email or password change goes only through Nook's functions: the triggers `nook_pw_change_guard` and
  `nook_email_change_guard` on auth.users refuses any other (see `supabase/new_device.sql`). A password change signs out every other device.
  A plain (not peppered) password is only accepted for accounts made before 2026-11-15, so nobody can set one around these rules.
- Server functions are called with `?forceFunctionRegion=ap-south-1` (next to the database): elsewhere a sign in took 5 to 8 seconds.
- accounts INSERT is limited to id, username, display_name, bio, avatar, banner, banner_theme, public_key; `nook_email_key` is not callable by app users.

- A login ended elsewhere ("This wasn't me", password change, sign out) is refused at once (2027-01-01): `supabase/session_alive.sql` (every data request, answer 401 PT401,
  both apps then go to the sign in screen), `session_alive_2.sql` (messages, notifications, stored files, live messages). The undo lines are in the files.
- Deleting an account needs the second step (2027-01-01, `delete-account` asks the signin function). Wrong codes are counted per door (place, login, account), see the top of
  `totp/index.ts` and `second()` in `signin/index.ts`: a stranger typing wrong codes only closes the recovery door. SQL: `supabase/codes_and_pictures.sql`.
- The Android app seals state.json, its copies, the saved accounts' copies and cache.json (`Vault.box...`, key in dk.bin, itself sealed by the key store). `Store.shut` = the key store did
  not answer: nothing is written or cleaned until the file was read. Photos and chat pictures in the app's private folder are not sealed.
- Other apps can open MainActivity: what rings or answers a call needs `IncomingCall.open()`'s key, and shared files go through `fromOutside()` (2027-01-01). Every permission in the
  manifest was checked and is used. The banned account's download counts wrong passwords per place (`supabase/ban_download.sql`).
- The deploy workflow removes retired functions (the list in its step "Remove retired functions").
- Typing signs go through `nook_typing` and each person only hears their own live lines (`supabase/live_channels.sql`).

## Downloaded files (the "Open" or "Download" of a /media card)
- `MediaFind.kt`: `Finder` decides (address, code of the link in the file name, name and size, fingerprint, title), `PhoneGallery` asks the phone, `MediaDl` asks for the cards on screen
  only, in the background. A gallery that does not answer is never a deleted file. `SavedTest.kt` is the stress test (a pretend gallery, random histories).
- The media permission is asked once, only when a card that had a file (or is older than the installation) is about to be downloaded again.

## Gotchas
- A tooling hook can refuse shell commands that touch `app.js` or contain the owner's email: use the Edit/Grep tools for those.
- esbuild does not catch undefined names: type check Kotlin by building, TypeScript with `tsc` against stubs.
- In Compose `AnimatedVisibility` inside a Column/Box is ambiguous: use the full name `androidx.compose.animation.AnimatedVisibility`.
- Scratch files go in the session scratchpad; it can vanish when the container is reset (the SDK and keys there are lost).

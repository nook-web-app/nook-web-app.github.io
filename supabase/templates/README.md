# Nook email templates

Only two emails are sent by Nook: changing the email address and resetting the password (from the two-step sign-in page).
Supabase sends them; they are set by hand in the dashboard (pushing them from here would overwrite other auth settings):
Supabase dashboard > Authentication > Emails > Templates. Paste the subject and the whole file as the body.

| Template in the dashboard | File | Subject |
|---|---|---|
| Change email address | change-email.html | Confirm your new Nook email |
| Reset password | reset-password.html | Reset your Nook password |

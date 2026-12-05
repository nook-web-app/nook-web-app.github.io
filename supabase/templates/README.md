# Nook email templates

Nook sends three emails with a link (confirming a new account, changing the email address, resetting the password), the code of the second step, and four alerts (password changed, email changed, a sign-in method added or removed). The email address itself only shows in the email change ones.
They are written by `make.py` (edit it, then run `python3 supabase/templates/make.py`) and set by the GitHub Actions workflow `Email templates` (.github/workflows/emails.yml) on every push that changes this folder;
it sends only these fields, so other auth settings stay. It needs custom SMTP (the free plan refuses templates with Supabase's own sender):
the project sends through the Gmail account nook.mailbot (an app password, entered in the dashboard).

| Template | File | Subject |
|---|---|---|
| Confirm signup | confirm-signup.html | Confirm your Nook email |
| Reauthentication (the code) | code.html | {{ .Token }} is your Nook code |
| Change email address | change-email.html | Confirm your Nook email change |
| Reset password | reset-password.html | Reset your Nook password |
| Password changed (alert) | password-changed.html | Your Nook password was changed |
| Email address changed (alert) | email-changed.html | Your Nook email was changed |
| Identity linked (alert) | signin-linked.html | A new sign in method was added to Nook |
| Identity unlinked (alert) | signin-removed.html | A sign in method was removed from Nook |

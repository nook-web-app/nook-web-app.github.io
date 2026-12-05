# Writes the six email templates of Nook (run: python3 supabase/templates/make.py). Each email is made to be understood at a glance:
# a title, one short line, one button. The look follows the app's dark theme (style.css): background #161e27, cards #1f2a37,
# text #f1f3f5, muted #8d9bae, buttons #1b75d6 (danger #d4264a), round pill buttons, the Inter font when the mail app has it.
import os

HERE = os.path.dirname(os.path.abspath(__file__))
LOGO = "https://nook-web-app.github.io/icon-192.png"
SECURE = "https://nook-web-app.github.io/secure/"
FONT = "Inter,-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,Helvetica,Arial,sans-serif"


def chip(text):
    # an email address or a name, in a small rounded box like the app's fields
    return (f'<span style="display:inline-block;padding:6px 12px;border-radius:10px;background:#161e27;color:#f1f3f5;'
            f'font-size:14px;font-weight:600;word-break:break-all">{text}</span>')


def arrow(a, b):
    return (f'{chip(a)}<div style="margin:6px 0;font-size:16px;line-height:1;color:#8d9bae">&#8595;</div>{chip(b)}')


# who the email is about: the profile picture (or the first letter, like the app), the name and @username, kept on the login by the
# nook_sync_meta trigger; left out for a login that has no Nook account yet
WHO = ('{{ if .Data.username }}<table role="presentation" cellpadding="0" cellspacing="0" border="0" align="center" style="margin:0 auto 20px"><tr>'
       '<td style="padding-right:12px;vertical-align:middle">{{ if .Data.pfp }}<img src="{{ .Data.pfp }}" width="44" height="44" alt="" style="display:block;width:44px;height:44px;border-radius:50%;border:0">'
       '{{ else }}<div style="width:44px;height:44px;border-radius:50%;background:#208bfe;color:#ffffff;font-size:20px;font-weight:700;line-height:44px;text-align:center">{{ .Data.initial }}</div>{{ end }}</td>'
       '<td style="vertical-align:middle;text-align:left"><div style="font-size:16px;font-weight:700;color:#f1f3f5;line-height:1.3">{{ .Data.name }}</div>'
       '<div style="font-size:13px;color:#8d9bae;line-height:1.4">@{{ .Data.username }}</div></td></tr></table>{{ end }}')


def code_box(token):
    # the code of the second step, big and spaced so it reads at a glance and copies with a long press
    return (f'<div style="display:inline-block;padding:14px 22px;border-radius:14px;background:#161e27;color:#f1f3f5;font-size:32px;'
            f'font-weight:700;letter-spacing:6px;font-family:ui-monospace,Menlo,Consolas,monospace">{token}</div>')


def page(title, detail, button, link, note, danger=False, link_fallback=True):
    color = "#d4264a" if danger else "#1b75d6"
    fallback = (f'<br><a href="{link}" style="color:#8d9bae;word-break:break-all;text-decoration:underline">Button not working? Use this link</a>'
                if link_fallback and button else "")
    detail_html = f'<div style="margin-top:16px">{detail}</div>' if detail else ""
    button_html = (f'<table role="presentation" cellpadding="0" cellspacing="0" border="0" align="center" style="margin:24px auto 0"><tr><td align="center" style="border-radius:999px;background:{color}"><a href="{link}" style="display:inline-block;padding:14px 40px;font-size:16px;font-weight:700;color:#ffffff;text-decoration:none;border-radius:999px">{button}</a></td></tr></table>'
                   if button else "")
    return f'''<!doctype html>
<html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><meta name="color-scheme" content="dark"><meta name="supported-color-schemes" content="dark"><title>{title}</title></head>
<body style="margin:0;padding:0;background:#161e27;font-family:{FONT}">
<table role="presentation" width="100%" cellpadding="0" cellspacing="0" border="0" style="background:#161e27"><tr><td align="center" style="padding:36px 16px">
<table role="presentation" width="100%" cellpadding="0" cellspacing="0" border="0" style="max-width:400px">
<tr><td align="center" style="padding:0 0 18px"><img src="{LOGO}" width="48" height="48" alt="Nook" style="display:block;border:0;border-radius:12px"></td></tr>
<tr><td align="center" style="background:#1f2a37;border-radius:22px;padding:30px 24px;text-align:center">
{WHO}
<div style="font-size:24px;line-height:1.25;font-weight:700;color:#f1f3f5">{title}</div>
{detail_html}
{button_html}
</td></tr>
<tr><td align="center" style="padding:18px 12px 0;font-size:13px;line-height:1.6;color:#8d9bae;text-align:center">{note}{fallback}</td></tr>
</table></td></tr></table></body></html>
'''


# the email address itself is only shown in the emails about changing it
EMAILS = {
    # the ones that ask for something: the button does it
    "confirm-signup.html": page("Confirm your email", None, "Confirm", "{{ .ConfirmationURL }}",
                                "Then go back to Nook to finish.<br>Not you? Ignore this."),
    # the second step of a sign in or of a change (password, email, passkey): the code, nothing to tap
    "code.html": page("Your code", code_box("{{ .Token }}"), None, None,
                      f'Type it in Nook. It works for 15 minutes.<br>Didn\'t ask for it? Someone knows your password.<br><a href="{SECURE}" style="color:#ff6b81;font-weight:700;text-decoration:underline">Change it now</a>',
                      link_fallback=False),
    # the idle account mail (supabase/functions/lapsed): sent through the sign in mail, so it has no link that signs in; the button opens
    # Nook, where the account is deleted with the password and a code, like any other change
    "lapsed.html": page("Still there?", None, "Delete my account", "https://nook-web-app.github.io/?go=delete",
                        "You have not signed in for a while.<br>Sign in to keep your account, or delete it. Deleting asks for your password and a code.<br>Nothing happens unless you do it.", danger=True, link_fallback=False),
    "change-email.html": page("Confirm new email", arrow("{{ .Email }}", "{{ .NewEmail }}"), "Confirm", "{{ .ConfirmationURL }}",
                              "Not you? Ignore this and change your password."),
    "reset-password.html": page("Reset password", None, "Reset password", "{{ .ConfirmationURL }}",
                                "Open it on the device where you asked.<br>Not you? Ignore this."),
    # the alerts: nothing to do when it was you; the red button opens the password screen when it was not
    "password-changed.html": page("Password changed", None, "Not me", SECURE,
                                  "Was it you? Then you're all set.", danger=True, link_fallback=False),
    "email-changed.html": page("Email changed", arrow("{{ .OldEmail }}", "{{ .Email }}"), "Not me", SECURE,
                               "Was it you? Then you're all set.<br>Locked out? Reply to this email.", danger=True, link_fallback=False),
    "signin-linked.html": page("Sign in method added", chip("{{ .Provider }}"), "Not me", SECURE,
                               "Was it you? Then you're all set.", danger=True, link_fallback=False),
    "signin-removed.html": page("Sign in method removed", chip("{{ .Provider }}"), "Not me", SECURE,
                                "Was it you? Then you're all set.", danger=True, link_fallback=False),
}

if __name__ == "__main__":
    for name, html in EMAILS.items():
        with open(os.path.join(HERE, name), "w") as f:
            f.write(html)
    print("wrote", len(EMAILS), "templates")

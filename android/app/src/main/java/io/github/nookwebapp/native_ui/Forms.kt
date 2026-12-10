package io.github.nookwebapp.native_ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// The small forms that open over everything (modal() in app.js): adding accounts, passwords, the authenticator,
// the message key, a nickname, deleting the account and the banned account's download.

// pwField(): a password box with Show / Hide
@Composable
fun PwField(value: String, onChange: (String) -> Unit, placeholder: String) {
    val c = LocalNook.current
    var show by remember { mutableStateOf(false) }
    Field(value, onChange, placeholder, border = true, password = !show, leading = if (Look.fresh) "lock" else null, trailing = { Box(Modifier.tap { show = !show }) { T(if (show) "Hide" else "Show", Fs.md, FontWeight.SemiBold, c.muted) } })
}

@Composable private fun Note(t: String) = T(t, Fs.md, color = LocalNook.current.muted, modifier = Modifier.padding(bottom = 6.dp))
@Composable private fun Msg(t: String) { if (t.isNotEmpty()) T(t, Fs.md, color = LocalNook.current.muted, align = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) }
@Composable private fun Gap() = Spacer(Modifier.height(12.dp))

// a form whose button runs some work: the button is off while it runs, and an answer is shown under the fields
@Composable
private fun Form(p: Panel, title: String, action: String, top: Boolean = false, onCancel: (() -> Unit)? = null, inline: Boolean = false, run: suspend () -> String?, body: @Composable ColumnScope.(String) -> Unit) {
    val app = LocalApp.current
    var busy by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf("") }
    val fire = { if (!busy) { busy = true; msg = ""; app.scope.launch { try { val r = run(); if (r == null) app.closePanel(p) else msg = r } finally { busy = false } } }; Unit }
    // inline: the button is placed by the form itself (FormAction), not under the last field
    Modal(title, action, enabled = !busy, top = top, onCancel = { onCancel?.invoke(); app.closePanel(p) }, onAction = fire, showAction = !inline) {
        CompositionLocalProvider(LocalFormRun provides FormRun(busy, fire)) { body(msg); Msg(msg) }
    }
}

private class FormRun(val busy: Boolean, val fire: () -> Unit)
private val LocalFormRun = compositionLocalOf { FormRun(false) {} }

// the sign in screen of an account added next to the open one (addAccountModal)
@Composable
fun AddAccountPanel(app: AppState, p: Panel) {
    var email by remember { mutableStateOf("") }
    var pw by remember { mutableStateOf("") }
    Form(p, "", "Sign in", inline = true, run = {
        val e = email.trim()
        if (e.isEmpty() || pw.isEmpty()) "Enter the email and password"
        else app.on.addAccount(e, pw)?.let { it } ?: run { app.say("Account added"); app.scope.launch { delay(350); app.on.openAccounts() }; null }
    }) {
        if (Look.fresh) {
            // the new look: the same mark and greeting as the sign in page
            Column(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 22.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                NookMark(56.dp)
                T("Add an account", 24.sp, FontWeight.Bold, align = TextAlign.Center, letterSpacing = (-0.4).sp, modifier = Modifier.padding(top = 16.dp))
                T("Sign in to keep it next to this one", color = LocalNook.current.muted, align = TextAlign.Center, modifier = Modifier.padding(top = 4.dp))
            }
            Field(email, { email = it }, "Email", leading = "mail"); Gap()
            PwField(pw, { pw = it }, "Password"); Gap()
        } else {
            T("Nook", Fs.x3, FontWeight.Bold, align = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 16.dp))
            T("Sign in to continue", color = LocalNook.current.muted, align = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp))
            Field(email, { email = it }, "Email", border = true); Gap()
            PwField(pw, { pw = it }, "Password"); Gap()
        }
        val form = LocalFormRun.current
        Pill("Sign in", Btn.Pri, enabled = !form.busy, modifier = Modifier.fillMaxWidth()) { form.fire() }
        Gap()
        if (Passkey.ok()) {
            var busy by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) { app.on.passkeyWarm() }
            Pill("Sign in with Fingerprint", Btn.Ghost, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                busy = true
                app.scope.launch {
                    val r = app.on.addAccountPasskey()
                    busy = false
                    if (r == null) { app.closePanel(p); app.say("Account added"); delay(350); app.on.openAccounts() } else if (r.isNotEmpty()) app.say(r)
                }
            }
            Gap()
        }
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { Box(Modifier.tap { app.panels.add(Panel.Recover(email.trim())) }.vpad(8.dp)) { T("Forgot password?", Fs.md, color = LocalNook.current.muted) } }
        Pill("Make an account", Btn.Ghost, modifier = Modifier.fillMaxWidth()) { app.closePanel(p); app.panels.add(Panel.NewAccount) }
    }
}

// newAccountModal(): a brand new account kept on this phone next to the open one; the open one stays open
@Composable
fun NewAccountPanel(app: AppState, p: Panel) {
    var dn by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var email by remember { mutableStateOf("") }
    var pw by remember { mutableStateOf("") }
    Form(p, "", "Create account", run = {
        val n = dn.trim(); val u = user.trim(); val e = email.trim()
        when {
            n.isEmpty() -> "Enter a display name"
            !Regex("^[A-Za-z0-9._]{1,15}$").matches(u) -> "Username: letters, numbers, dots or underscores, max 15"
            !EMAIL_RE.matches(e) -> "That email does not look right. Check for typos"
            pw.length < 8 -> "Password needs at least 8 characters"
            pwBytes(pw) > 72 -> "Password is too long (72 bytes at most)"
            else -> app.on.newAccount(n, u, e, pw)?.let { r -> if (r.isEmpty() || r.startsWith("Account created")) { app.say(r.ifEmpty { "Account created" }); app.scope.launch { delay(350); app.on.openAccounts() }; null } else r }
        }
    }) {
        T("Nook", Fs.x3, FontWeight.Bold, align = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 16.dp))
        T("Make your account", color = LocalNook.current.muted, align = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp))
        Hinted(dn, 15) { Field(dn, { if (it.length <= 15) dn = it }, "Display name", border = true) }; Gap()
        Hinted(user, 15, if (user.isNotEmpty() && !Regex("^[A-Za-z0-9._]*$").matches(user)) "Only letters, numbers, dots and underscores" else null) { Field(user, { if (it.length <= 15) user = it }, "Username", border = true) }; Gap()
        Field(email, { email = it }, "Email", border = true); Gap()
        Hinted(pw, 72, null, 8) { PwField(pw, { if (it.length <= 72) pw = it }, "Password") }
    }
}

@Composable
fun LinkedLoginPanel(app: AppState, p: Panel.LinkedLogin) {
    var pw by remember { mutableStateOf("") }
    Form(p, "@" + p.x.username, "Switch", run = { if (pw.isEmpty()) "Enter the password" else app.on.linkedLogin(p.x, pw) }) {
        PwField(pw, { pw = it }, "Password")
        if (Passkey.ok()) {
            var busy by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) { app.on.passkeyWarm() }
            Gap()
            Pill("Use Fingerprint", Btn.Ghost, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                busy = true
                app.scope.launch { val r = app.on.linkedLoginPasskey(p.x); busy = false; if (r == null) app.closePanel(p) else if (r.isNotEmpty()) app.say(r) }
            }
        }
    }
}

// newPasswordModal(): opened from the link in the reset email; the person is signed in just for this
@Composable
fun NewPasswordPanel(app: AppState, p: Panel) {
    var a by remember { mutableStateOf("") }
    var b by remember { mutableStateOf("") }
    Form(p, "New password", "Save", onCancel = { app.scope.launch { Cache.remove("reset-open"); Sb.signOut(); app.on.restart() } }, run = { app.on.setNewPassword(a, b) }) {
        Note("Choose a new password for your account.")
        PwField(a, { a = it }, "New password"); Gap(); PwField(b, { b = it }, "New password again")
    }
}

@Composable
fun RecoverPanel(app: AppState, p: Panel.Recover) {
    var ident by remember { mutableStateOf(p.prefill) }
    var code by remember { mutableStateOf("") }
    Form(p, "Reset password", "Send link", run = { app.on.sendReset(ident.trim(), code) }) {
        Note("We will email you a link to choose a new password. If you turned on an authenticator app, type its code too.")
        Field(ident, { ident = it }, "Email or username", border = true); Gap()
        Field(code, { code = it.take(7) }, "Authenticator code (only if you use one)", border = true)
        Box(Modifier.fillMaxWidth().padding(top = 8.dp), contentAlignment = Alignment.Center) { Box(Modifier.tap { app.closePanel(p); app.panels.add(Panel.RecoverCode(ident.trim())) }.vpad(8.dp)) { T("Use my authenticator code instead", Fs.md, color = LocalNook.current.muted) } }
    }
}

@Composable
fun RecoverCodePanel(app: AppState, p: Panel.RecoverCode) {
    var ident by remember { mutableStateOf(p.prefill) }
    var code by remember { mutableStateOf("") }
    var a by remember { mutableStateOf("") }
    var b by remember { mutableStateOf("") }
    Form(p, "Authenticator code", "Reset", run = { app.on.recoverWithCode(ident.trim(), code, a, b) }) {
        Note("Type the 6 digit code from your authenticator app.")
        Field(ident, { ident = it }, "Email or username", border = true); Gap()
        Field(code, { code = it.take(7) }, "6 digit code", border = true); Gap()
        PwField(a, { a = it }, "New password"); Gap(); PwField(b, { b = it }, "New password again")
    }
}

// two short screens, one field each: the current password first, then the new password (or the new email)
@Composable
fun ChangePasswordPanel(app: AppState, p: Panel) {
    IgnoreCoveredTouches()
    var step by remember { mutableStateOf(0) }
    var cur by remember { mutableStateOf("") }
    var nw by remember { mutableStateOf("") }
    Form(p, "Change password", if (step == 0) "Next" else "Save", run = {
        if (step == 0) {
            if (cur.isEmpty()) return@Form "Type your current password"
            app.on.verifyPassword(cur)?.let { return@Form it }
            step = 1; ""
        } else app.on.changePassword(cur, nw, nw)
    }) {
        if (step == 0) { Note("Type your current password to start."); PwField(cur, { cur = it }, "Current password") }
        else { Note("Choose a new password. Use 8 or more characters. It must be one you never used before."); PwField(nw, { nw = it }, "New password") }
    }
}

@Composable
fun ChangeEmailPanel(app: AppState, p: Panel) {
    IgnoreCoveredTouches()
    var step by remember { mutableStateOf(0) }
    var cur by remember { mutableStateOf("") }
    var e by remember { mutableStateOf("") }
    Form(p, "Change email", if (step == 0) "Next" else "Send link", run = {
        if (step == 0) {
            if (cur.isEmpty()) return@Form "Type your current password"
            app.on.verifyPassword(cur)?.let { return@Form it }
            step = 1; ""
        } else app.on.changeEmail(cur, e, verified = true)
    }) {
        if (step == 0) { Note("Type your current password to start."); PwField(cur, { cur = it }, "Current password") }
        else { Note("Type the new email. We send a link there, and the email changes when you open it."); Field(e, { e = it }, "New email", border = true) }
    }
}

// askCode() of app.js: the code of the second step. A wrong code keeps the panel open; closing it answers null
@Composable
fun CodePanel(app: AppState, p: Panel.Code) {
    val viaApp = p.info.optString("via") == "app"
    var code by remember { mutableStateOf("") }
    var lead by remember { mutableStateOf(codeLead(p.info)) }
    var note by remember { mutableStateOf(if (!viaApp && p.info.has("sent") && !p.info.optBoolean("sent")) "A code was sent less than a minute ago. Use that one, or wait a moment and tap Send a new code" else "") }
    var sending by remember { mutableStateOf(false) }
    DisposableEffect(Unit) { onDispose { if (!p.done.isCompleted) p.done.complete(null) } }
    Form(p, "Is it you?", "Continue", onCancel = { p.done.complete(null) }, run = {
        val cc = code.replace(Regex("\\s+"), "")
        if (!Regex("^\\d{6,10}$").matches(cc)) return@Form if (viaApp) "Type the 6 digit code from the app" else "Type the code from the email"
        note = ""
        val r = p.send(cc)
        val b = r.body
        when (b.optString("error")) {
            "wrong_code" -> "That code is wrong." + b.optInt("left").let { if (it > 0) " $it" + (if (it == 1) " try" else " tries") + " left before a wait" else "" }
            "code_expired" -> "That code ran out or was already used. Tap Send a new code"
            "need_code" -> { lead = codeLead(b); "" }
            "locked" -> lockedMsg(b.optStr("until"))
            else -> { p.done.complete(r); null }
        }
    }) {
        Note(lead)
        Field(code, { code = it.filter { ch -> ch.isDigit() || ch == ' ' }.take(11) }, if (viaApp) "6 digit code" else "Code from the email", border = true)
        if (note.isNotEmpty()) Msg(note)
        if (!viaApp) Box(Modifier.fillMaxWidth().padding(top = 8.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.tap {
                if (!sending) { sending = true; app.scope.launch {
                    try {
                        val r = p.resend(); val b = r.body
                        note = if (b.optString("error") == "need_code") (if (b.has("sent") && !b.optBoolean("sent")) "Wait a minute, then tap Send a new code again" else "New code sent. Check your email") else if (r.ok) "" else failText(r, "Couldn't send a new code, try again")
                    } finally { sending = false }
                } }
            }.vpad(8.dp)) { T("Send a new code", Fs.md, color = LocalNook.current.muted) }
        }
    }
}

// secureModal(): "This wasn't me" in an alert email, on a device that is still signed in
@Composable
fun SecurePanel(app: AppState, p: Panel) {
    IgnoreCoveredTouches()
    var a by remember { mutableStateOf("") }
    var b by remember { mutableStateOf("") }
    Form(p, "Lock your account", "Save", run = { app.on.securePassword(a, b) }) {
        Note("Choose a new password. Every other device gets signed out.")
        PwField(a, { a = it }, "New password"); Gap(); PwField(b, { b = it }, "New password again")
    }
}

// confirmWait(): after signing up, the link in the email confirms it; the panel signs in when the link opens the app (or the button is
// tapped), and checks quietly every 20 seconds for 10 minutes
@Composable
fun CheckEmailPanel(app: AppState, p: Panel.CheckEmail) {
    var note by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var gone by remember { mutableStateOf(false) }
    val tryIn: suspend (Boolean) -> Unit = tryIn@{ byHand ->
        if (busy || gone) return@tryIn
        busy = true
        try {
            val body = org.json.JSONObject().put("email", p.email).put("password", p.pw)
            val r = Sb.fn("signin", body)
            when (r.body.optString("error")) {
                "not_confirmed" -> if (byHand) note = "Not confirmed yet. Tap the link in the email first"
                // the rest runs on the app's scope: closing this panel ends the panel's own work
                "need_code" -> { gone = true; app.closePanel(p); app.scope.launch { val r2 = app.on.withCode("signin", body); if (r2 != null) app.on.signedIn(r2, p.email, p.pw, fresh = true)?.let { if (it.isNotEmpty()) app.say(it) } } }
                else -> if (r.ok) { gone = true; app.closePanel(p); app.scope.launch { app.on.signedIn(r, p.email, p.pw, fresh = true)?.let { if (it.isNotEmpty()) app.say(it) } } } else if (byHand) note = signinMsg(r)
            }
        } finally { busy = false }
    }
    LaunchedEffect(app.confirmedAt) { if (app.confirmedAt > 0) tryIn(false) }
    LaunchedEffect(Unit) { repeat(30) { delay(20_000); tryIn(false) } }
    Modal("Check your email", "I confirmed it", enabled = !busy, onCancel = { gone = true; app.closePanel(p) }, onAction = { app.scope.launch { tryIn(true) } }) {
        Note("We sent a link to " + p.email + ". Tap it to confirm, then come back here.")
        Msg(note)
        Box(Modifier.fillMaxWidth().padding(top = 8.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.tap {
                app.scope.launch {
                    val r = Sb.fn("signin", org.json.JSONObject().put("action", "signup").put("email", p.email).put("password", p.pw).put("username", p.user).put("display_name", p.name))
                    note = if (r.ok) "Sent again. Check your email (and the spam folder)" else if (r.status == 429) "Too many emails. Wait a few minutes and try again" else failText(r, "Couldn't send it again. Try again later")
                }
            }.vpad(8.dp)) { T("Send the email again", Fs.md, color = LocalNook.current.muted) }
        }
    }
}

// authenticatorSetup(): first the password, then the key is shown (and opens the authenticator app), then the code
@Composable
fun TotpSetupPanel(app: AppState, p: Panel) {
    val c = LocalNook.current
    val uri = LocalUriHandler.current
    var pw by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf<Pair<String, String>?>(null) }
    Form(p, "Authenticator app", if (secret == null) "Continue" else "Turn on", run = {
        val sct = secret
        if (sct == null) {
            if (pw.isEmpty()) return@Form "Type your password"
            val r = Sb.fn("totp", org.json.JSONObject().put("action", "begin").put("password", pw))
            if (!r.ok) return@Form failText(r, "Couldn't start the setup.")
            secret = r.body.optString("uri") to r.body.optString("secret")
            "Then type the 6 digit code it shows"
        } else {
            val cc = code.replace(Regex("\\s+"), "")
            if (!Regex("^\\d{6}$").matches(cc)) return@Form "Type the 6 digit code from the app"
            val r = Sb.fn("totp", org.json.JSONObject().put("action", "enable").put("code", cc))
            if (!r.ok) failText(r, "That code did not work") else { totpOn = true; app.say("Authenticator is on"); null }
        }
    }) {
        val sct = secret
        if (sct == null) { Note("Type your password to start."); PwField(pw, { pw = it }, "Your password") }
        else {
            Pill("Add Nook to the app", Btn.Pri, modifier = Modifier.fillMaxWidth()) { runCatching { uri.openUri(sct.first) } }
            Note("If that does not open the app, add it by hand with this key. Tap the key to copy it.")
            Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(Rad.s)).background(c.bg2).tap { app.clipboard(sct.second) }.padding(14.dp), contentAlignment = Alignment.Center) { T(sct.second, Fs.lg, FontWeight.Bold) }
            Gap()
            Fld("Then type the 6 digit code it shows") { Field(code, { code = it.take(7) }, "6 digit code") }
        }
    }
}

@Composable
fun TotpOffPanel(app: AppState, p: Panel) {
    var code by remember { mutableStateOf("") }
    Form(p, "Turn off authenticator", "Turn off", run = {
        val cc = code.replace(Regex("\\s+"), "")
        if (!Regex("^\\d{6}$").matches(cc)) return@Form "Type the 6 digit code from the app"
        val r = Sb.fn("totp", org.json.JSONObject().put("action", "disable").put("code", cc))
        if (!r.ok) failText(r, "That code did not work") else { totpOn = false; app.say("Authenticator is off"); null }
    }) { Note("Type the 6 digit code from your authenticator app. Without it you can not reset a forgotten password."); Field(code, { code = it.take(7) }, "6 digit code", border = true) }
}

// waitForApprovalModal(): this phone shows twenty digits; the other phone shows the same and approves
@Composable
fun WaitApprovalPanel(app: AppState, p: Panel) {
    var code by remember { mutableStateOf("...") }
    var msg by remember { mutableStateOf("") }
    var stop by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { app.on.waitForApproval({ code = it }, { msg = it }) { stop } }
    Modal("Approve on your other phone", "Done", onCancel = { stop = true; app.closePanel(p); app.on.unlockSheet() }, onAction = { stop = true; app.closePanel(p) }) {
        Note("On your other phone tap Approve. The code must match.")
        CodeBox(code)
        Msg(msg)
    }
}

@Composable
private fun CodeBox(t: String) = T(t, Fs.x2, FontWeight.Bold, align = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp))

// approveLinkModal(): a new phone of this account asks for the messages; approve only if the code matches
@Composable
fun ApproveLinkPanel(app: AppState, p: Panel.ApproveLink) {
    Form(p, "New phone", "Approve", onCancel = { app.on.denyLink(p.id) }, run = { app.on.approveLink(p.id, p.pub) }) {
        Note("A new phone wants your messages. Approve only if the code matches.")
        CodeBox(Crypto.linkCode(p.pub))
    }
}

@Composable
fun RestoreKeysPanel(app: AppState, p: Panel.RestoreKeys) {
    var pw by remember { mutableStateOf("") }
    Form(p, if (p.login) "Login password" else "Recovery password", "Unlock", run = { app.on.restoreKeys(p.login, pw) }) {
        Note(if (p.login) "Type your login password." else "Type your recovery password.")
        PwField(pw, { pw = it }, if (p.login) "Login password" else "Recovery password")
    }
}

@Composable
fun BackupSetupPanel(app: AppState, p: Panel.BackupSetup) {
    var a by remember { mutableStateOf("") }
    var b by remember { mutableStateOf("") }
    Form(p, if (p.changing) "New recovery password" else "Message key backup", "Save", run = { app.on.backupSetup(a, b, p.changing) }) {
        Note("A password only you know. Nook never sees it. Write it down, nobody can recover it.")
        PwField(a, { a = it }, "Recovery password"); Gap(); PwField(b, { b = it }, "Type it again")
    }
}

@Composable
fun StartSavingPanel(app: AppState, p: Panel) {
    var pw by remember { mutableStateOf("") }
    Form(p, "Save my key", "Save", run = { app.on.startSaving(pw) }) {
        Note("A new phone opens your messages when you sign in. Less private than a recovery password.")
        PwField(pw, { pw = it }, "Your login password")
    }
}

@Composable
fun NicknamePanel(app: AppState, p: Panel.Nickname) {
    var v by remember { mutableStateOf(app.on.nickOf(p.other)) }
    Form(p, "Nickname", "Save", run = { if (app.on.saveNickname(p.other, v)) null else "" }) {
        Fld("Only you can see this") { Field(v, { if (it.length <= 30) v = it }, p.name.ifEmpty { "Nickname" }) }
        Note("Leave it empty to remove the nickname.")
    }
}

// confirmLogin(): deleting the account asks for its email and password first
@Composable
fun DeleteAccountPanel(app: AppState, p: Panel) {
    IgnoreCoveredTouches()
    var email by remember { mutableStateOf("") }
    var pw by remember { mutableStateOf("") }
    // after the password is right, a sheet offers the data download; the data is saved, then the next tap deletes
    var saved by remember { mutableStateOf(false) }
    var checked by remember { mutableStateOf("") }
    Form(p, "", "Delete", run = {
        if (checked != email.trim() + "\u0000" + pw) {
            app.on.checkDeleteLogin(email, pw)?.let { return@Form it }
            checked = email.trim() + "\u0000" + pw
        }
        if (saved) return@Form app.on.deleteAccount()
        app.open(listOf(
            SheetItem("Download my data first", "copy") { saved = true; app.backup() },
            SheetItem("Delete without downloading", "trash", danger = true) { app.scope.launch { app.on.deleteAccount()?.let { app.say(it) } } },
            SheetItem("Cancel", cancel = true),
        ), "Want a copy of your data first?")
        ""
    }) {
        T("Delete account", Fs.x3, FontWeight.Bold, align = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 16.dp))
        T("You can sign in again within 30 days to get it back. After that it is gone for good.", color = LocalNook.current.muted, align = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp))
        Field(email, { email = it }, "Email", border = true); Gap(); PwField(pw, { pw = it }, "Password")
    }
}

// bannedDownload(): the banned account's email and password bring its data as a zip
@Composable
fun BanDownloadPanel(app: AppState, p: Panel) {
    var email by remember { mutableStateOf(app.banEmail) }
    var pw by remember { mutableStateOf("") }
    var say by remember { mutableStateOf("") }
    Form(p, "Download my data", "Download", run = {
        val e = email.trim()
        if (e.isEmpty() || pw.isEmpty()) return@Form "Fill in your email and password"
        say = "Checking..."
        val f = app.on.banExport(e, pw) { say = it }
        if (f == null) say else { app.shareFile(f, "application/zip"); null }
    }) {
        Note("Type the email and password of the banned account. You get a zip with your posts, photos, profile and chats.")
        Field(email, { email = it }, "Email", border = true); Gap(); PwField(pw, { pw = it }, "Password")
        if (say.isNotEmpty()) T(say, Fs.md, color = LocalNook.current.muted, align = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
    }
}

// zenEdit(): the owner changes how Zenith looks: his picture and banner style
@Composable
fun ZenEditPanel(app: AppState, p: Panel) {
    val c = LocalNook.current
    var pfp by remember { mutableStateOf(app.store.zen.optStr("pfp")) }
    var banner by remember { mutableStateOf(app.store.zen.optStr("bnr")) }
    var blurred by remember { mutableStateOf(app.store.zen.optString("bn") == "avatar") }
    val pick = rememberPicker(1) { got -> got.firstOrNull()?.let { src -> app.panels.add(Panel.Crop(src, true, 320, 320, "Crop picture") { out -> if (out != null) pfp = out }) } }
    val bannerPick = rememberPicker(1) { got -> got.firstOrNull()?.let { src -> app.panels.add(Panel.Crop(src, false, 1000, 330, "Crop banner") { out -> if (out != null) { banner = out; blurred = false } }) } }
    Modal("Edit Zenith", "Save", top = true, onCancel = { app.closePanel(p) }, onAction = { app.on.saveZen(pfp, banner, blurred); app.closePanel(p) }) {
        Box(Modifier.fillMaxWidth().aspectRatio(1000f / 330f).clip(RoundedCornerShape(Rad.m))) {
            BannerPic(banner, pfp, if (blurred) "avatar" else "default")
            PickBtn(Modifier.align(Alignment.BottomEnd).padding(8.dp)) {
                if (banner == null) bannerPick.gallery()
                else app.open(listOf(SheetItem("Choose a photo", "image") { bannerPick.gallery() }, SheetItem("Remove banner", "trash", danger = true) { banner = null; if (pfp == null) blurred = false }, SheetItem("Cancel", cancel = true)), "Banner")
            }
        }
        Box(Modifier.padding(start = 12.dp).layoutOffsetUp(44.dp).width(88.dp)) {
            Box(Modifier.size(88.dp).clip(androidx.compose.foundation.shape.CircleShape).background(c.bg).padding(4.dp)) {
                if (pfp != null) RoundPic(pfp, 80.dp, androidx.compose.ui.graphics.SolidColor(LocalNook.current.bg2)) {} else ZenAv(80.dp)
            }
            PickBtn(Modifier.align(Alignment.BottomEnd).offset(x = 6.dp, y = (-2).dp), icon = 16.dp) {
                if (pfp == null) pick.gallery()
                else app.open(listOf(SheetItem("Choose a photo", "image") { pick.gallery() }, SheetItem("Remove picture", "trash", danger = true) { pfp = null; if (banner == null) blurred = false }, SheetItem("Cancel", cancel = true)), "Picture")
            }
        }
        Fld("Banner style") { Seg(listOf(if (banner != null) "Custom" else "Default", "Blurred photo"), if (blurred) 1 else 0, if (Look.fresh) Modifier.padding(bottom = 4.dp) else Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 14.dp)) { if (it == 1 && pfp == null && banner == null) app.say("Pick a picture first") else blurred = it == 1 } }
    }
}

// Download my data: the password first, and the authenticator code when the account has one (the data is the whole account)
@Composable
fun BackupPanel(app: AppState, p: Panel) {
    var pw by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var needCode by remember { mutableStateOf<Boolean?>(totpOn) }
    LaunchedEffect(Unit) {
        if (needCode == null) { val r = Sb.fn("totp", org.json.JSONObject().put("action", "status")); needCode = if (r.ok) r.body.optBoolean("enabled") else null }
    }
    Form(p, "Download my data", "Download", run = {
        if (pw.isEmpty()) return@Form "Type your password"
        val cc = code.replace(Regex("\\s+"), "")
        if (needCode == true && !Regex("^\\d{6}$").matches(cc)) return@Form "Type the 6 digit code from your authenticator app"
        app.on.verifyPassword(pw)?.let { return@Form it }
        if (needCode == true) {
            val r = Sb.fn("totp", org.json.JSONObject().put("action", "confirm").put("code", cc))
            if (!r.ok) return@Form failText(r, "That code did not work")
        }
        app.backup()
        null
    }) {
        Note("Type your password to confirm it is you." + if (needCode == true) " This account has an authenticator, so also type the 6 digit code from the app." else "")
        PwField(pw, { pw = it }, "Password")
        if (needCode == true) { Gap(); Field(code, { code = it.take(7) }, "6 digit code", border = true) }
    }
}

// deactivating asks for the login password first, or the fingerprint when this account has one saved
@Composable
fun DeactivatePanel(app: AppState, p: Panel) {
    IgnoreCoveredTouches()
    var pw by remember { mutableStateOf("") }
    var keys by remember { mutableStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { keys = if (Passkey.ok()) app.on.passkeys()?.size ?: 0 else 0 }
    Form(p, "Deactivate account", "Deactivate", run = {
        if (pw.isEmpty()) return@Form "Type your password"
        app.on.verifyPassword(pw)?.let { return@Form it }
        app.on.deactivate()
    }) {
        Note("Your account is hidden until you sign in again. Type your password to confirm it is you.")
        PwField(pw, { pw = it }, "Password")
        if (keys > 0) {
            Gap()
            Pill("Use my fingerprint instead", Btn.Ghost, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                busy = true
                app.scope.launch {
                    val (ss, err) = app.on.passkeySession()
                    // the fingerprint has to belong to the account that is open
                    val msg = when {
                        ss == null -> err
                        jwtSub(ss.first) != app.on.uid -> "That fingerprint is for another account"
                        else -> app.on.deactivate()
                    }
                    busy = false
                    if (!msg.isNullOrEmpty()) app.say(msg)
                }
            }
        }
    }
}

package io.github.nookwebapp.native_ui

import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

// What must not be readable from the phone's files (the logins of the saved accounts, the message key): sealed with
// AES-GCM under a key that lives in the phone's key store and can never be taken out of it, like rtSeal() in app.js.
object Vault {
    private const val ALIAS = "nook-vault"
    @Volatile private var cached: SecretKey? = null
    // The key store answers late or with an error now and then (right after the phone starts, or while the system is busy). That is never taken for
    // "there is no key": a key that exists is only read (and asked for again a moment later), and a new one is made only when the alias is not there at
    // all. A failed answer is not remembered, so the next call asks again; replacing the key would make every sealed file (the message key) unreadable.
    private val key: SecretKey?
        get() {
            cached?.let { return it }
            repeat(3) { i ->
                val k = runCatching {
                    val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                    if (ks.containsAlias(ALIAS)) ks.getKey(ALIAS, null) as SecretKey
                    else KeyGenerator.getInstance(android.security.keystore.KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                        init(android.security.keystore.KeyGenParameterSpec.Builder(ALIAS, android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
                            .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                            .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                            .setKeySize(256).build())
                        generateKey()
                    }
                }.getOrNull()
                if (k != null) { cached = k; return k }
                if (i < 2) Thread.sleep(120L * (i + 1))
            }
            return null
        }

    // only the unit tests on a computer (no Android key store there) switch this on
    @Volatile var plainForTests = false

    fun seal(plain: ByteArray): ByteArray {
        val k = key ?: if (plainForTests) return byteArrayOf(0) + plain else throw IllegalStateException("no key store")
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, k) }
        return byteArrayOf(1) + c.iv + c.doFinal(plain)
    }

    fun open(b: ByteArray): ByteArray? = runCatching {
        when (b[0].toInt()) {
            // files written before the key store was required; they are sealed again at their next write
            0 -> b.copyOfRange(1, b.size)
            1 -> {
                val k = key ?: return null
                val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, b, 1, 12)) }
                c.doFinal(b, 13, b.size - 13)
            }
            else -> null
        }
    }.getOrNull()

    fun write(f: File, text: String?) {
        if (text == null) { f.delete(); return }
        val tmp = File(f.parentFile, f.name + ".tmp")
        // without a key store nothing is written, never the plain text
        val sealed = runCatching { seal(text.toByteArray()) }.getOrNull() ?: return
        tmp.writeBytes(sealed)
        tmp.renameTo(f)
    }

    // ---- the box: everything else the app saves (posts, notes, drafts, lists, chats, the cache) ----
    // These files are large and written often, and the key store is slow with large data, so they are sealed with a key of their own, which is
    // itself sealed by the key store (dk.bin). A file starts with 2; anything else is a plain file from an older version and is still read.
    private var boxDir: File? = null
    private var boxKey: SecretKey? = null

    @Synchronized private fun boxKey(dir: File): SecretKey? {
        boxKey?.let { if (boxDir == dir) return it }
        val f = File(dir, "dk.bin")
        var raw: ByteArray? = null
        if (f.exists()) {
            try {
                val b = f.readBytes()
                raw = if (b[0].toInt() == 0) b.copyOfRange(1, b.size) else {
                    val k = key ?: return null
                    Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, b, 1, 12)); doFinal(b, 13, b.size - 13) }
                }
            } catch (e: javax.crypto.AEADBadTagException) {
                // the key store really has another key now: what was sealed before cannot be read by anybody, so a new box starts
                raw = null
            } catch (e: Exception) { return null } // the key store did not answer: that is not "no key", it is asked again later
        }
        if (raw == null || raw.size != 32) {
            raw = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
            val sealed = runCatching { seal(raw) }.getOrNull() ?: return null
            val tmp = File(dir, "dk.bin.tmp")
            // on the disk for certain before anything is sealed with it
            val ok = runCatching { java.io.FileOutputStream(tmp).use { o -> o.write(sealed); o.fd.sync() }; tmp.renameTo(f) }.getOrDefault(false)
            if (!ok) return null
        }
        return javax.crypto.spec.SecretKeySpec(raw, "AES").also { boxKey = it; boxDir = dir }
    }

    fun boxReady(dir: File): Boolean = boxKey(dir) != null
    fun isBoxed(f: File): Boolean = runCatching { f.inputStream().use { it.read() } == 2 }.getOrDefault(false)

    // the file is replaced in one step, so a crash never leaves half of it; false when nothing was written (never the plain text instead)
    fun boxWrite(dir: File, f: File, text: String, tmpName: String = f.name + ".tmp"): Boolean = runCatching {
        val k = boxKey(dir) ?: return false
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, k) }
        val body = c.doFinal(text.toByteArray())
        val tmp = File(f.parentFile, tmpName)
        tmp.outputStream().use { o -> o.write(2); o.write(c.iv); o.write(body) }
        tmp.renameTo(f).also { if (!it) tmp.delete() }
    }.getOrDefault(false)

    // null when the file is not there, is damaged, or its key cannot be had now (boxReady tells which)
    fun boxRead(dir: File, f: File): String? = runCatching {
        val b = f.readBytes()
        if (b.isEmpty() || b[0].toInt() != 2) return String(b)
        val k = boxKey(dir) ?: return null
        String(Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, b, 1, 12)); doFinal(b, 13, b.size - 13) })
    }.getOrNull()

    fun read(f: File): String? = if (!f.exists()) null else runCatching { f.readBytes() }.getOrNull()?.let { open(it) }?.let { String(it) }
}

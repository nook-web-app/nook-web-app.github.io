package io.github.nookwebapp.native_ui

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

// The sealed files of the app (Vault.box...): nothing readable on the phone, and no case in which a slow or changed key store loses more than it must.
class BoxTest {
    private val dir = java.nio.file.Files.createTempDirectory("box").toFile()
    private val state = File(dir, "state.json")
    // stands in for the phone's key store: null = it does not answer
    private fun store(k: SecretKey?) { field("cached", k); field("boxKey", null) }
    private fun field(n: String, v: Any?) = Vault::class.java.getDeclaredField(n).run { isAccessible = true; set(Vault, v) }
    private fun key(n: Int) = SecretKeySpec(ByteArray(32) { n.toByte() }, "AES")
    private fun with(text: String) = Store(dir).also { it.posts.add(LPost("p1", text, 1L, emptyList(), null)) }
    private fun texts() = Store(dir).also { it.load() }.posts.map { it.text }

    @Before fun start() { Vault.plainForTests = false; store(key(1)) }

    @Test fun nothingReadableIsWritten() {
        with("my secret words").save()
        assertTrue(dir.listFiles()!!.none { String(it.readBytes(), Charsets.ISO_8859_1).contains("secret") })
        assertEquals(listOf("my secret words"), texts()); store(key(1)); assertEquals("also after a restart", listOf("my secret words"), texts())
    }
    @Test fun aPlainFileOfAnOlderVersionIsSealed() {
        state.writeText(with("old words").toJson().toString()); File(dir, "state.json.bak").writeText("{\"old words\":1}"); File(dir, "state.json.bad").writeText("old words")
        val snap = File(File(dir, "snaps").apply { mkdirs() }, "u.json").apply { writeText("{\"a\":\"old words\"}") }
        assertEquals(listOf("old words"), texts())
        assertTrue(dir.walk().filter { it.isFile }.none { String(it.readBytes(), Charsets.ISO_8859_1).contains("old words") })
        assertEquals("{\"a\":\"old words\"}", Vault.boxRead(dir, snap)); assertEquals(listOf("old words"), texts())
    }
    @Test fun aKeyStoreThatDoesNotAnswerLosesNothing() {
        with("keep me").save(); val before = state.readBytes(); store(null)
        val s = Store(dir).also { it.load() }; assertTrue(s.shut); assertTrue(s.posts.isEmpty()); s.save(); assertFalse(s.write("{}"))
        assertArrayEquals("the file is not touched", before, state.readBytes())
        store(key(1)); s.load(); assertFalse(s.shut); assertEquals(listOf("keep me"), s.posts.map { it.text })
    }
    @Test fun anOlderPlainFileStaysWhenTheKeyStoreDoesNotAnswer() { state.writeText(with("still here").toJson().toString()); store(null); assertEquals(listOf("still here"), texts()); store(key(1)); assertEquals(listOf("still here"), texts()); assertTrue(Vault.isBoxed(state)) }
    @Test fun aReplacedKeyStartsANewBox() { with("gone").save(); store(key(2)); val s = Store(dir).also { it.load() }; assertFalse(s.shut); assertTrue(s.posts.isEmpty()); with("new").save(); assertEquals(listOf("new"), texts()) }
    @Test fun aDamagedFileFallsBackToTheLastGoodOne() {
        with("good").save(); texts(); state.writeBytes(state.readBytes().also { it[40] = (it[40] + 1).toByte() })
        assertEquals(listOf("good"), texts()); assertTrue(File(dir, "state.json.bad").exists())
    }
    @Test fun wipingStartsAgain() { with("x").save(); store(null); val s = Store(dir).also { it.load() }; store(key(1)); s.wipe(); assertFalse(s.shut); assertTrue(texts().isEmpty()) }
    @Test fun aLargeFileIsQuick() { val t = "words ".repeat(700_000); val n = System.nanoTime(); assertTrue(Vault.boxWrite(dir, state, t)); assertEquals(t, Vault.boxRead(dir, state)); println("4 MB sealed and opened in " + (System.nanoTime() - n) / 1_000_000 + " ms") }
}

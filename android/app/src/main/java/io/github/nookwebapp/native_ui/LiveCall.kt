package io.github.nookwebapp.native_ui

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

// The voice of a call with Zenith: Gemini Live, spoken to directly from the phone. The Nook server makes a one use token (the key never
// reaches the phone) and the configuration (his voice, his instructions, the search tool); the microphone goes out as 16 kHz sound, his voice
// comes back as 24 kHz sound. The models are tried in order, a drop in the middle (the 15 minute limit of a connection) is picked up again with
// the saved handle of the conversation, and a search he asks for is done by the server (Tavily) and handed back.
class LiveEngine(private val app: AppState, private val s: CallSession, hold: Boolean = false) {
    private val main = Handler(Looper.getMainLooper())
    private fun ui(f: () -> Unit) { main.post(f) }

    @Volatile private var stopped = false
    // a call that is ringing: the connection is made and he has said hello (the sound waits in the queue), the microphone and the speaker start at Answer
    @Volatile private var holding = hold
    // true from the moment the model said it is ready until the connection ends
    @Volatile private var open = false
    @Volatile private var ws: WebSocket? = null
    private var modelIdx = 0
    private var modelName = ""
    // the plain configuration (no list of languages for the captions), tried when a connection was refused before it started
    private var simple = false
    @Volatile private var spoke = false
    private var models = 1
    private var resume: String? = null
    private var drops = 0
    // he says hello first, once: the person calling is not made to start the talk
    private var greeted = false

    private var rec: AudioRecord? = null
    private var track: AudioTrack? = null
    private var micThread: Thread? = null
    private var playThread: Thread? = null
    private val out = LinkedBlockingQueue<ByteArray>()
    private var audioOn = false
    // the sound effects (echo, noise, gain) of the microphone: released when the microphone thread ends
    private val effects = ArrayList<android.media.audiofx.AudioEffect>()
    private var oldMode = AudioManager.MODE_NORMAL
    private val am: AudioManager? get() = app.ctx?.getSystemService(AudioManager::class.java)

    // a turn of the captions that was finished: the next words of the same person start a new line
    private var closed = true
    // when the sound that was handed to the speaker will have been played: while it plays the microphone is not sent (on the speaker his own voice
    // would come back through it, be taken for the person talking, and stop him every two seconds)
    @Volatile private var playUntil = 0L
    // a quiet call is kept alive: after a while of nobody speaking he brings something up himself (twice in a row at most, so a person who left is not talked at)
    @Volatile private var lastActivity = System.currentTimeMillis()
    @Volatile private var nudges = 0
    @Volatile private var useOther = false
    private var quietLoop = false
    @Volatile private var hanging = false
    // captions of the person written on the phone while they talk
    private var caps: LocalCaptions? = null
    @Volatile private var greetAt = 0L
    @Volatile private var greetDone = false
    // the phone decides when the person starts and stops talking (the service's own detection is off): activityStart goes out with the first words, activityEnd after a short silence
    @Volatile private var manual = false
    @Volatile private var gen = 0

    fun start() { app.scope.launch(Dispatchers.IO) { connect() } }

    fun stop() {
        if (stopped) return
        stopped = true
        open = false
        runCatching { ws?.close(1000, "bye") }
        ws = null
        caps?.stop(); caps = null
        out.clear()
        // the threads see `stopped` and release the sound devices themselves; the audio mode goes back at once
        runCatching { micThread?.interrupt() }
        restoreAudio()
    }

    // the speaker button and the mute button call this
    fun route() { if (audioOn) setRoute() }

    private fun fail(why: String) {
        if (stopped) return
        ui { app.say(why); app.endCall(false) }
    }

    private suspend fun connect() {
        if (stopped) return
        // a token and configuration that were fetched ahead of time (when the chat was opened, or when the phone started to ring) save the first step
        val warm = if (resume == null && modelIdx == 0 && !simple) CallWarm.take() else null
        val r = if (warm != null) Fn(true, 200, warm) else Sb.fn("zenith", JSONObject().put("action", "live").put("model", modelIdx).put("resume", resume ?: "").put("simple", simple).put("vad", !simple), timeoutS = 20)
        if (stopped) return
        models = r.body.optInt("models", models)
        modelName = r.body.optString("model")
        val tok = r.body.optString("token")
        val setup = r.body.optJSONObject("setup")
        if (!r.ok || !r.body.optBoolean("ok") || tok.isEmpty() || setup == null) {
            Log.w("nook", "live token failed " + r.status + " " + r.body.optString("why"))
            // another model; when none is left the call cannot start
            if (!open && modelIdx < models - 1) { modelIdx++; connect() } else fail(if (r.body.optString("why") == "blocked") "Zenith didn't pick up" else if (r.status == 0) "No connection. Try the call again" else "The call could not start" + r.body.optString("why").takeIf { it.isNotEmpty() }?.let { " (" + it.take(120) + ")" }.orEmpty())
            return
        }
        manual = setup.optJSONObject("realtimeInputConfig")?.optJSONObject("automaticActivityDetection")?.optBoolean("disabled") == true
        gen++
        val client = Sb.http.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).pingInterval(20, TimeUnit.SECONDS).build()
        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContentConstrained?access_token=" + URLEncoder.encode(tok, "UTF-8")
        open = false
        val sock = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { webSocket.send(JSONObject().put("setup", setup).toString()) }
            override fun onMessage(webSocket: WebSocket, text: String) = onText(webSocket, text)
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = onText(webSocket, bytes.utf8())
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { dropped(webSocket, code, reason) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { dropped(webSocket, response?.code ?: -1, t.message ?: "") }
        })
        ws = sock
        // a stop that came while the socket was being made closes it here
        if (stopped) runCatching { sock.close(1000, "bye") }
    }

    // the connection ended: before it started the next model is tried, in the middle of the call the conversation is picked up again
    private fun dropped(w: WebSocket, code: Int, why: String) {
        if (stopped || w !== ws) return
        Log.w("nook", "live closed $code $why")
        if (!open) {
            // the same model once more with the plain configuration, then the next model
            if (!simple) { simple = true; app.scope.launch(Dispatchers.IO) { connect() } }
            else if (modelIdx < models - 1) { modelIdx++; app.scope.launch(Dispatchers.IO) { connect() } }
            else fail("The call could not connect. Try again later")
            return
        }
        open = false
        if (resume != null && drops < 6) {
            drops++
            ui { s.phase = CallPhase.Reconnecting }
            app.scope.launch(Dispatchers.IO) { connect() }
        } else fail("The call dropped")
    }

    private fun onText(w: WebSocket, text: String) {
        if (stopped || w !== ws) return
        val j = runCatching { JSONObject(text) }.getOrNull() ?: return
        if (j.has("setupComplete")) { ready(); return }
        j.optJSONObject("sessionResumptionUpdate")?.let { u ->
            val h = u.optString("newHandle")
            if (h.isNotEmpty() && u.optBoolean("resumable", true)) resume = h
        }
        if (j.has("goAway")) { runCatching { w.close(1000, "go away") }; return }
        j.optJSONObject("toolCall")?.let { tool(it) }
        val sc = j.optJSONObject("serverContent") ?: return
        sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
            for (i in 0 until parts.length()) {
                val d = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                if (d.optString("mimeType").startsWith("audio/")) speak(d.optString("data"))
            }
        }
        sc.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let { nudges = 0; lastActivity = System.currentTimeMillis(); if (caps?.working != true) caption("You", it) }
        sc.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let { caption("Zenith", it) }
        if (sc.optBoolean("interrupted")) { flush(); ui { s.phase = CallPhase.Listening }; closed = true }
        if (sc.optBoolean("turnComplete")) { greetDone = true; lastActivity = System.currentTimeMillis(); closed = true; ui { if (s.phase == CallPhase.Speaking || s.phase == CallPhase.Thinking) s.phase = CallPhase.Listening } }
    }

    private fun ready() {
        open = true
        if (!holding) startAudio()
        if (!greeted) {
            greeted = true
            hello(false)
            // when nothing was heard after a few seconds the other way of sending a text turn is tried (the models differ in which one they take)
            app.scope.launch(Dispatchers.IO) {
                kotlinx.coroutines.delay(4000)
                if (!stopped && open && !spoke) hello(true)
            }
        }
        if (!holding) ui { s.phase = CallPhase.Listening; s.live() }
        if (!quietLoop) {
            quietLoop = true
            app.scope.launch(Dispatchers.IO) {
                while (!stopped) {
                    kotlinx.coroutines.delay(2500)
                    val now = System.currentTimeMillis()
                    if (open && !holding && !s.muted && nudges < 2 && now - lastActivity > 16_000 && now > playUntil + 2000) {
                        nudges++
                        lastActivity = now
                        sendText("(The call has gone quiet for a while. Say something to keep it going like a relaxed friend would: bring up a topic of your own or ask them something small. Do not mention this note.)")
                    }
                }
            }
        }
    }

    // Answer: the call that was prepared while it rang goes live, and what he already said is played at once
    fun answer() {
        if (!holding) return
        holding = false
        // the sound that is waiting in the queue takes time to play: the microphone waits for it on the speaker
        playUntil = System.currentTimeMillis() + out.sumOf { it.size } / 2 * 1000L / 24000
        if (open) {
            startAudio()
            ui { s.phase = if (spoke) CallPhase.Speaking else CallPhase.Listening; s.live() }
        }
    }

    // he speaks first. The newer models take a text turn as realtime input, the 2.5 ones as a turn of the conversation; `other` is the second try
    private fun hello(other: Boolean) {
        val why = s.reason
        val base = if (why == null) "The call just connected. You speak first: say a quick casual hey, like a friend picking up the phone, nothing more, then wait."
        else "You called your friend and they just picked up. Say a quick casual hey and say why you called: " + (why.ifBlank { "no real reason, you just felt like talking" }) + ". Keep it short, like a real friend would, then wait."
        // what they talked about before is in his memory on the server (it goes into the call when the token is made)
        val text = base
        if (other) useOther = true
        else greetAt = System.currentTimeMillis()
        sendText(text)
        ui { if (s.phase == CallPhase.Listening) s.phase = CallPhase.Thinking }
    }

    // a text turn for the model: the newer models take it as realtime input, the 2.5 ones as a turn of the conversation
    private fun sendText(text: String) {
        val asTurn = modelName.contains("2.5") != useOther
        val msg = if (asTurn) JSONObject().put("clientContent", JSONObject().put("turns", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", text))))).put("turnComplete", true))
        else JSONObject().put("realtimeInput", JSONObject().put("text", text))
        ws?.send(msg.toString())
    }

    // the words of the call, in the captions: chunks of the same person join into one line until a turn ends
    private fun caption(who: String, text: String) {
        if (hanging) return
        // a guess in another alphabet (the noise of a microphone read as another language) is not shown
        if (text.any { it.isLetter() && Character.UnicodeScript.of(it.code) != Character.UnicodeScript.LATIN }) return
        val fresh = closed
        closed = false
        // a filler like "uhhh" is often written down as "a": a lone "a" that starts a line of yours is a filler
        var t = text
        if (who == "You") {
            if (fresh && Regex("^\\s*[Aa]h*[.,…]*\\s*$").matches(t)) t = "uhh"
            t = t.replace(Regex("\\b[Aa]{2,}h*\\b"), "uhh")
        }
        ui { s.say(who, t, fresh) }
    }

    private fun speak(b64: String) {
        if (b64.isEmpty() || hanging) return
        val pcm = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull() ?: return
        spoke = true
        lastActivity = System.currentTimeMillis()
        out.offer(pcm)
        val now = System.currentTimeMillis()
        playUntil = maxOf(playUntil, now) + pcm.size / 2 * 1000L / 24000
        if (!holding) ui { if (s.phase != CallPhase.Speaking) s.phase = CallPhase.Speaking }
    }

    private fun flush() {
        out.clear()
        playUntil = 0
        val t = track ?: return
        runCatching { t.pause(); t.flush(); t.play() }
    }

    // the model asked for a search: the server does it and the words found go back
    private fun tool(tc: JSONObject) {
        val calls = tc.optJSONArray("functionCalls") ?: return
        for (i in 0 until calls.length()) {
            val fc = calls.optJSONObject(i) ?: continue
            val id = fc.optString("id"); val name = fc.optString("name")
            if (name == "end_call") { hangUp(id, name); continue }
            val q = fc.optJSONObject("args")?.optString("query").orEmpty()
            ui { s.phase = CallPhase.Searching }
            app.scope.launch(Dispatchers.IO) {
                val r = if (name == "search" && q.isNotBlank()) Sb.fn("zenith", JSONObject().put("action", "search").put("query", q), timeoutS = 25) else null
                val text = r?.body?.optString("text")?.takeIf { it.isNotEmpty() } ?: "Searching is not possible right now. Tell the user you could not look it up."
                val resp = JSONObject().put("toolResponse", JSONObject().put("functionResponses", JSONArray().put(
                    JSONObject().put("id", id).put("name", name).put("response", JSONObject().put("result", text)))))
                if (!stopped) ws?.send(resp.toString())
                ui { if (s.phase == CallPhase.Searching) s.phase = CallPhase.Thinking }
            }
        }
    }

    // he hung up: the tool is answered, and the call ends when his goodbye has been played (a goodbye that comes after the tool is waited for too)
    private fun hangUp(id: String, name: String) {
        val resp = JSONObject().put("toolResponse", JSONObject().put("functionResponses", JSONArray().put(
            JSONObject().put("id", id).put("name", name).put("response", JSONObject().put("result", "The call is over. Say nothing more.")))))
        // whatever the model still says after hanging up is not played or written down (it used to add a stiff line like "this conversation has concluded")
        hanging = true
        ws?.send(resp.toString())
        app.scope.launch(Dispatchers.IO) {
            val start = System.currentTimeMillis()
            // at least a moment for a goodbye that is still coming, at most ten seconds, and never while sound is still playing
            while (!stopped && System.currentTimeMillis() - start < 10_000) {
                kotlinx.coroutines.delay(200)
                val now = System.currentTimeMillis()
                if (now - start > 1500 && now > playUntil + 600) break
            }
            if (!stopped) ui { app.endCall() }
        }
    }

    // ---- sound ----

    private fun startAudio() {
        if (caps == null) app.ctx?.let { c -> caps = LocalCaptions(c.applicationContext) { t, fin -> if (!hanging) ui { s.userLive(t, fin) } }.also { it.start() } }
        if (audioOn || stopped) return
        if (app.ctx == null) return
        runCatching {
            val a = am
            if (a != null) { oldMode = a.mode; a.mode = AudioManager.MODE_IN_COMMUNICATION }
            audioOn = true
            setRoute()

            val inRate = 16000
            val minIn = AudioRecord.getMinBufferSize(inRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val r = AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(inRate).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                .setBufferSizeInBytes(maxOf(minIn, 3200 * 4)).build()
            // echo and noise removal, so he does not hear himself from the speaker
            if (AcousticEchoCanceler.isAvailable()) runCatching { AcousticEchoCanceler.create(r.audioSessionId)?.let { effects.add(it); it.enabled = true } }
            if (NoiseSuppressor.isAvailable()) runCatching { NoiseSuppressor.create(r.audioSessionId)?.let { effects.add(it); it.enabled = true } }
            if (android.media.audiofx.AutomaticGainControl.isAvailable()) runCatching { android.media.audiofx.AutomaticGainControl.create(r.audioSessionId)?.let { effects.add(it); it.enabled = true } }
            rec = r

            val outRate = 24000
            val minOut = AudioTrack.getMinBufferSize(outRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val t = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(outRate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(maxOf(minOut, outRate * 2)).setTransferMode(AudioTrack.MODE_STREAM).build()
            track = t

            playThread = Thread {
                runCatching { t.play() }
                // a short head start before each stretch of speech is played, so the small gaps of the network never reach the ear
                var idle = true
                while (!stopped) {
                    val b = runCatching { out.poll(200, TimeUnit.MILLISECONDS) }.getOrNull()
                    if (b == null) { idle = true; continue }
                    if (idle) {
                        idle = false
                        val first = ArrayList<ByteArray>(); first.add(b)
                        var bytes = b.size
                        val until = System.currentTimeMillis() + 350
                        while (bytes < 17_000 && System.currentTimeMillis() < until && !stopped) {
                            val n = runCatching { out.poll(60, TimeUnit.MILLISECONDS) }.getOrNull() ?: continue
                            first.add(n); bytes += n.size
                        }
                        for (x in first) runCatching { t.write(x, 0, x.size) }
                    } else runCatching { t.write(b, 0, b.size) }
                }
                runCatching { t.stop() }; runCatching { t.release() }
            }.apply { name = "nook-call-out"; isDaemon = true; start() }

            micThread = Thread {
                val buf = ByteArray(3200)
                // a quiet voice is lifted before it goes to the model (it hears and writes down a soft voice badly): up to 6 times louder, never for silence
                var gain = 1.0
                // the detection of speech on the phone: a frame is 100 ms; talking starts after 200 ms of sound clearly above the room's noise, and ends after 0.9 s without
                var active = false; var speechMs = 0; var quietMs = 0; var talkMs = 0; var floor = 150.0; var myGen = gen
                val pre = java.util.ArrayDeque<ByteArray>()
                val raw = fun(m: String) { ws?.send(m) }
                val endTalk = { if (active) { raw("{\"realtimeInput\":{\"activityEnd\":{}}}"); active = false }; speechMs = 0; quietMs = 0; pre.clear() }
                runCatching { r.startRecording() }
                while (!stopped) {
                    val n = runCatching { r.read(buf, 0, buf.size) }.getOrDefault(-1)
                    if (n <= 0) { if (n < 0) break else continue }
                    // a new connection starts without a turn that was open on the old one
                    if (myGen != gen) { myGen = gen; active = false; speechMs = 0; quietMs = 0; pre.clear() }
                    if (s.muted || !open) { if (manual) endTalk(); continue }
                    // the first words of the call are his: the microphone waits until he has finished saying hey, so nothing cuts him off
                    if (!greetDone && greeted && System.currentTimeMillis() - greetAt < 9000) continue
                    var sum = 0.0
                    var k = 0
                    while (k + 1 < n) { val v = ((buf[k + 1].toInt() shl 8) or (buf[k].toInt() and 0xFF)).toShort().toInt(); sum += v.toDouble() * v; k += 2 }
                    val rms = Math.sqrt(sum / maxOf(1, n / 2))
                    gain = gain * 0.8 + (if (rms > 220) (2800.0 / rms).coerceIn(1.0, 6.0) else 1.0) * 0.2
                    if (gain > 1.05) {
                        k = 0
                        while (k + 1 < n) {
                            val v = ((buf[k + 1].toInt() shl 8) or (buf[k].toInt() and 0xFF)).toShort().toInt()
                            val o = (v * gain).toInt().coerceIn(-32768, 32767)
                            buf[k] = (o and 0xFF).toByte(); buf[k + 1] = (o shr 8).toByte()
                            k += 2
                        }
                    }
                    // on the speaker the microphone waits while he talks (and a moment after); on the earpiece or a headset he can be interrupted
                    if (s.speaker && System.currentTimeMillis() < playUntil + 450) { if (manual) endTalk(); continue }
                    fun frame(b: ByteArray, len: Int) {
                        ws?.send("{\"realtimeInput\":{\"audio\":{\"data\":\"" + Base64.encodeToString(b, 0, len, Base64.NO_WRAP) + "\",\"mimeType\":\"audio/pcm;rate=16000\"}}}")
                        caps?.feed(b, len)
                    }
                    if (!manual) { frame(buf, n); continue }
                    val ms = n / 32
                    val loud = rms > (if (active) 0.6 else 1.0) * maxOf(380.0, floor * 3.0)
                    if (!active) {
                        // what the room sounds like when nobody talks (so a noisy room does not count as talking)
                        if (!loud) floor = floor * 0.95 + minOf(rms, 1500.0) * 0.05
                        pre.addLast(buf.copyOf(n)); while (pre.size > 3) pre.removeFirst()
                        speechMs = if (loud) speechMs + ms else 0
                        if (speechMs >= 200) {
                            raw("{\"realtimeInput\":{\"activityStart\":{}}}")
                            active = true; quietMs = 0; talkMs = 0
                            for (f in pre) frame(f, f.size)
                            pre.clear()
                        }
                    } else {
                        frame(buf, n)
                        talkMs += ms
                        quietMs = if (loud) 0 else quietMs + ms
                        if (quietMs >= 900 || talkMs > 45_000) endTalk()
                    }
                }
                runCatching { r.stop() }; runCatching { r.release() }
                effects.forEach { runCatching { it.release() } }; effects.clear()
            }.apply { name = "nook-call-in"; isDaemon = true; start() }
        }.onFailure { Log.w("nook", "call audio failed", it); fail("The microphone could not start") }
    }

    // speaker or earpiece
    private fun setRoute() {
        val a = am ?: return
        val speaker = s.speaker
        runCatching {
            if (Build.VERSION.SDK_INT >= 31) {
                val want = if (speaker) AudioDeviceInfo.TYPE_BUILTIN_SPEAKER else AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                a.availableCommunicationDevices.firstOrNull { it.type == want }?.let { a.setCommunicationDevice(it) }
            } else {
                @Suppress("DEPRECATION") a.isSpeakerphoneOn = speaker
            }
        }
    }

    private fun restoreAudio() {
        if (!audioOn) return
        audioOn = false
        val a = am ?: return
        runCatching { if (Build.VERSION.SDK_INT >= 31) a.clearCommunicationDevice() else @Suppress("DEPRECATION") { a.isSpeakerphoneOn = false } }
        runCatching { a.mode = oldMode }
    }
}

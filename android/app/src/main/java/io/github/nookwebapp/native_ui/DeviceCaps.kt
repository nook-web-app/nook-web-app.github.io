package io.github.nookwebapp.native_ui

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build

// What this phone can play: for each kind of video (H.264, H.265, VP9, AV1) the sizes and frame rates its decoders take.
// It is read once and kept; it is read again only on another phone or after a system update (the build fingerprint changes),
// so a link never waits for it. /media downloads the best file of a link that this phone plays, never one it cannot.
object DeviceCaps {
    // sizes as long side x short side, smallest first, and the frame rates checked at each
    private val SIZES = listOf(854 to 480, 1280 to 720, 1920 to 1080, 2560 to 1440, 3840 to 2160, 5120 to 2880, 7680 to 4320)
    private val RATES = listOf(30, 60, 120)
    private val MIMES = linkedMapOf("avc" to "video/avc", "hevc" to "video/hevc", "vp9" to "video/x-vnd.on2.vp9", "av1" to "video/av01")
    // per codec: one flag per size and rate (true: this phone plays it)
    @Volatile private var table: Map<String, BooleanArray>? = null

    fun init(ctx: Context) {
        if (table != null) return
        val p = ctx.getSharedPreferences("caps", 0)
        val key = Build.FINGERPRINT + "|" + Build.MODEL + "|1"
        if (p.getString("key", null) == key) parse(p.getString("table", null))?.let { table = it; return }
        val t = runCatching { read() }.getOrNull() ?: return
        table = t
        p.edit().putString("key", key).putString("table", write(t)).apply()
    }

    // for tests
    internal fun use(t: Map<String, BooleanArray>?) { table = t }

    private fun read(): Map<String, BooleanArray> {
        val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder }
        val out = LinkedHashMap<String, BooleanArray>()
        for ((name, mime) in MIMES) {
            val all = infos.filter { i -> i.supportedTypes.any { it.equals(mime, true) } }
            val hw = all.filter(::hardware)
            // a codec with no chip of its own is decoded by the processor: only up to 1080p at 30 then, more stutters
            val soft = hw.isEmpty()
            val use = if (soft) all else hw
            val flags = BooleanArray(SIZES.size * RATES.size)
            for ((si, s) in SIZES.withIndex()) for ((ri, r) in RATES.withIndex()) {
                if (soft && (s.second > 1080 || r > 30)) continue
                flags[si * RATES.size + ri] = use.any { plays(it, mime, s.first, s.second, r) }
            }
            out[name] = flags
        }
        return out
    }

    private fun hardware(i: MediaCodecInfo): Boolean =
        if (Build.VERSION.SDK_INT >= 29) i.isHardwareAccelerated && !i.isSoftwareOnly
        else !i.name.startsWith("OMX.google.", true) && !i.name.startsWith("c2.android.", true) && !i.name.contains(".sw.", true)

    // the performance points a phone declares are what its chip really keeps up with; without them, the limits of the codec's level
    // (a portrait video is the same size turned, as players check it)
    private fun plays(i: MediaCodecInfo, mime: String, w: Int, h: Int, fps: Int): Boolean = runCatching {
        val vc = i.getCapabilitiesForType(mime).videoCapabilities ?: return false
        if (Build.VERSION.SDK_INT >= 29) {
            val pts = vc.supportedPerformancePoints
            if (!pts.isNullOrEmpty()) {
                val want = MediaCodecInfo.VideoCapabilities.PerformancePoint(w, h, fps)
                return pts.any { it.covers(want) }
            }
        }
        vc.areSizeAndRateSupported(w, h, fps.toDouble()) || vc.areSizeAndRateSupported(h, w, fps.toDouble())
    }.getOrDefault(false)

    private fun write(t: Map<String, BooleanArray>) = t.entries.joinToString(";") { (k, v) -> k + ":" + v.joinToString("") { if (it) "1" else "0" } }
    private fun parse(s: String?): Map<String, BooleanArray>? = runCatching {
        if (s.isNullOrEmpty()) return null
        s.split(';').associate { e -> val (k, v) = e.split(':'); k to BooleanArray(v.length) { v[it] == '1' } }
            .takeIf { m -> m.values.all { it.size == SIZES.size * RATES.size } }
    }.getOrNull()

    // the codec a site names (avc1.640028, vp09.00.40.08, hev1..., av01...) as one of ours
    fun family(codec: String?): String = codec.orEmpty().lowercase().let { c ->
        when {
            c.startsWith("hev") || c.startsWith("hvc") || c.contains("265") -> "hevc"
            c.startsWith("vp9") || c.startsWith("vp09") -> "vp9"
            c.startsWith("av01") || c == "av1" -> "av1"
            else -> "avc"
        }
    }

    // whether a video of this codec, size and frame rate plays on this phone (a size or rate that is not known counts as fine).
    // Before the phone was read (or in a test): the old limits, up to 1440p at 60 and 4K at 30.
    fun ok(codec: String, w: Int, h: Int, fps: Int): Boolean {
        if (w <= 0 && h <= 0) return true
        val long = maxOf(w, h); val short = if (w > 0 && h > 0) minOf(w, h) else long * 9 / 16
        val f = when { fps <= 31 -> 30; fps <= 61 -> 60; else -> 120 }
        val t = table?.get(codec) ?: return if (short <= 1440) f <= 60 else short <= 2160 && f <= 30
        val si = SIZES.indexOfFirst { it.first >= long && it.second >= short }.takeIf { it >= 0 } ?: return false
        return t[si * RATES.size + RATES.indexOf(f)]
    }

    // the biggest video this phone plays, in words ("4K at 30"), null before the phone was read
    fun best(): String? {
        val t = table ?: return null
        for (si in SIZES.indices.reversed()) {
            val r = RATES.indices.reversed().firstOrNull { ri -> t.values.any { it[si * RATES.size + ri] } } ?: continue
            val name = when (SIZES[si].second) { 4320 -> "8K"; 2880 -> "5K"; 2160 -> "4K"; 1440 -> "2K"; else -> SIZES[si].second.toString() + "p" }
            return "$name at ${RATES[r]}"
        }
        return null
    }
}

package io.github.nookwebapp.native_ui

import org.jcodec.api.FrameGrab
import org.jcodec.common.io.NIOUtils
import org.jcodec.common.model.ColorSpace
import org.jcodec.common.model.Picture
import org.jcodec.scale.ColorUtil
import java.io.File

// The pictures of a short H.264 clip (what X calls a gif), read in plain Java: frames are ARGB arrays at the clip's own size, with the
// number of pictures a second the clip really has (a gif shows at most 50, so a faster clip keeps every second or third picture).
// No phone decoder is used, so it works the same everywhere. Only a clip too big for this phone's memory is made smaller.
object ClipFrames {
    class Out(val frames: List<IntArray>, val w: Int, val h: Int, val fps: Int)

    // how many pixels of frames this phone's memory holds at once (a third of what the app may use; at least 30 million)
    fun budget(): Double = maxOf(30_000_000.0, Runtime.getRuntime().maxMemory() * 0.33 / 4)

    // the frame rate a gif can show of a clip with this one: the step between kept pictures and the rate after it
    fun gifRate(native: Double): Pair<Int, Int> {
        val n = if (native > 0) native else 12.0
        val step = maxOf(1, Math.ceil(n / 50.0 - 1e-6).toInt())
        return step to Math.round(n / step).toInt().coerceIn(1, 50)
    }

    fun read(file: File, maxW: Int = 8192, maxFrames: Int = 3000): Out {
        val ch = NIOUtils.readableChannel(file)
        try {
            val grab = FrameGrab.createFrameGrab(ch)
            val tr = grab.videoTrack.meta
            val native = if (tr.totalDuration > 0) tr.totalFrames / tr.totalDuration else 0.0
            val (step, fps) = gifRate(native)
            // a clip with B-frames hands its pictures out in the order they are stored, not the order they are shown: each one keeps its time
            val frames = ArrayList<IntArray>(); val times = ArrayList<Double>()
            var w = 0; var h = 0
            val total = (tr.totalFrames / step).coerceAtLeast(1)
            val budget = budget()
            var read = 0
            var rgbPic: Picture? = null
            while (frames.size < maxFrames && read < maxFrames * step) {
                val meta = grab.nativeFrameWithMetadata ?: break
                read++
                val pic = meta.picture ?: break
                // a clip faster than a gif shows: only the pictures on the gif's own beat are kept (by their time, so the order does not matter)
                if (step > 1 && native > 0 && Math.round(meta.timestamp * native) % step != 0L) continue
                // one picture is made once and reused for every frame of the same size
                val rgb = rgbPic?.takeIf { it.width == pic.width && it.height == pic.height } ?: Picture.create(pic.width, pic.height, ColorSpace.RGB).also { rgbPic = it }
                ColorUtil.getTransform(pic.color, ColorSpace.RGB).transform(pic, rgb)
                val sw = pic.width; val sh = pic.height
                val fit = if (w == 0) minOf(1.0, Math.sqrt(budget / (total.toDouble() * pic.croppedWidth * pic.croppedHeight))) else 1.0
                val dw = if (w == 0) minOf(maxW, (pic.croppedWidth * fit).toInt().coerceAtLeast(16)) else w; val dh = (pic.croppedHeight * (dw.toFloat() / pic.croppedWidth)).toInt().coerceAtLeast(1)
                if (w == 0) { w = dw; h = dh }
                val d = rgb.getPlaneData(0)
                // the picture may have a cropped edge: only its visible part is used
                val cw = pic.croppedWidth; val ch2 = pic.croppedHeight
                val px = IntArray(w * h)
                for (y in 0 until h) {
                    val sy = minOf(ch2 - 1, (y * ch2.toFloat() / h).toInt())
                    for (x in 0 until w) {
                        val sx = minOf(cw - 1, (x * cw.toFloat() / w).toInt())
                        val o = (sy * sw + sx) * 3
                        px[y * w + x] = (0xFF shl 24) or (((d[o].toInt() + 128) and 255) shl 16) or (((d[o + 1].toInt() + 128) and 255) shl 8) or ((d[o + 2].toInt() + 128) and 255)
                    }
                }
                frames.add(px); times.add(meta.timestamp)
            }
            if (frames.size < 2) throw MediaGrab.Fail("the clip has " + frames.size + " picture")
            val order = frames.indices.sortedBy { times[it] }
            val shown = order.map { frames[it] }
            return Out(shown, w, h, fps)
        } finally { runCatching { ch.close() } }
    }
}

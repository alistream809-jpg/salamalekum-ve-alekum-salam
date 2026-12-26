package com.lenscam.app

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.*
import android.view.HapticFeedbackConstants
import android.view.View
import java.util.Locale
import kotlin.math.ln

/** Curved zoom wheel; the current value stays at the top. */
class ZoomDial(context: Context) : View(context) {
    private var min = 1f
    private var max = 10f
    private var value = 1f
    private var lastTick = 0
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density

    fun set(v: Float, lo: Float, hi: Float) {
        min = lo; max = hi; value = v
        val tick = (ln(v) * 12).toInt()
        if (tick != lastTick && isShown) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        lastTick = tick
        invalidate()
    }

    private fun angle(v: Float) = (ln(v) - ln(value)) * 48f

    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        val radius = width * .72f
        val cy = radius + 6 * density
        paint.style = Paint.Style.FILL
        paint.color = Color.argb(165, 0, 0, 0)
        c.drawCircle(cx, cy, radius, paint)

        paint.strokeWidth = 1.5f * density
        var v = min
        while (v <= max * 1.001f) {
            val a = angle(v)
            if (a > -50 && a < 50) {
                c.save()
                c.rotate(a, cx, cy)
                paint.color = Color.argb(150, 255, 255, 255)
                c.drawLine(cx, cy - radius + 6 * density, cx, cy - radius + 14 * density, paint)
                c.restore()
            }
            v *= 1.08f
        }
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = 13 * density
        for (mark in listOf(min, 1f, 2f, 3f, 5f, 10f, max).distinct()) {
            if (mark < min || mark > max) continue
            val a = angle(mark)
            if (a < -50 || a > 50 || kotlin.math.abs(a) < 9) continue
            c.save()
            c.rotate(a, cx, cy)
            paint.color = Color.WHITE
            c.drawText(format(mark), cx, cy - radius + 34 * density, paint)
            c.restore()
        }
        paint.color = ACCENT
        paint.strokeWidth = 2.5f * density
        c.drawLine(cx, cy - radius, cx, cy - radius + 18 * density, paint)
        paint.textSize = 16 * density
        paint.isFakeBoldText = true
        c.drawText(format(value) + "×", cx, cy - radius + 38 * density, paint)
        paint.isFakeBoldText = false
    }

    private fun format(f: Float) = String.format(Locale.US, "%.1f", f).removeSuffix(".0")
}

/** Colour looks applied after capture. */
object Looks {
    val names = listOf("Orijinal", "Parlak", "Sıcak", "Serin", "Güçlü", "Siyah-Beyaz", "Gümüş", "Nostalji", "Soluk")

    private fun saturation(s: Float) = ColorMatrix().apply { setSaturation(s) }

    private fun tone(contrast: Float, r: Float = 0f, g: Float = 0f, b: Float = 0f): ColorMatrix {
        val t = 128f * (1 - contrast)
        return ColorMatrix(floatArrayOf(
            contrast, 0f, 0f, 0f, t + r,
            0f, contrast, 0f, 0f, t + g,
            0f, 0f, contrast, 0f, t + b,
            0f, 0f, 0f, 1f, 0f
        ))
    }

    /** strength 0..1, light/contrast/color -1..1 */
    fun matrix(index: Int, strength: Float, light: Float, contrast: Float, color: Float): ColorMatrix {
        val look = when (index) {
            1 -> saturation(1.35f).apply { postConcat(tone(1.08f, 6f, 6f, 6f)) }
            2 -> tone(1.03f, 18f, 6f, -14f)
            3 -> tone(1.03f, -14f, 0f, 20f)
            4 -> saturation(.85f).apply { postConcat(tone(1.35f)) }
            5 -> saturation(0f)
            6 -> saturation(0f).apply { postConcat(tone(1.15f, 14f, 14f, 16f)) }
            7 -> saturation(.35f).apply { postConcat(tone(.95f, 26f, 10f, -12f)) }
            8 -> saturation(.75f).apply { postConcat(tone(.82f, 12f, 12f, 12f)) }
            else -> ColorMatrix()
        }
        val identity = ColorMatrix().array
        val source = look.array
        val result = ColorMatrix(FloatArray(20) { identity[it] + (source[it] - identity[it]) * strength })
        result.postConcat(saturation(1 + color))
        result.postConcat(tone(1 + contrast * .5f, light * 60, light * 60, light * 60))
        return result
    }
}

/** "4000×3000 · 12 MP · 4K ✓" read from real pixel counts. */
fun sizeText(width: Int, height: Int): String {
    val mp = Math.round(width.toLong() * height / 1_000_000.0)
    val is4k = maxOf(width, height) >= 3840 && minOf(width, height) >= 2160
    return "$width×$height · $mp MP" + if (is4k) " · 4K ✓" else ""
}

/** Live Photo fallback: builds a clip from preview frames (time in ms, JPEG). No audio. */
object FrameClip {
    fun encode(frames: List<Pair<Long, ByteArray>>, file: java.io.File): Boolean {
        if (frames.size < 3) return false
        var codec: android.media.MediaCodec? = null
        var muxer: android.media.MediaMuxer? = null
        var surface: android.view.Surface? = null
        return try {
            val first = BitmapFactory.decodeByteArray(frames[0].second, 0, frames[0].second.size)
            val width = first.width / 16 * 16
            val height = first.height / 16 * 16
            val format = android.media.MediaFormat.createVideoFormat("video/avc", width, height)
            format.setInteger(android.media.MediaFormat.KEY_COLOR_FORMAT,
                android.media.MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            format.setInteger(android.media.MediaFormat.KEY_BIT_RATE, 6_000_000)
            format.setInteger(android.media.MediaFormat.KEY_FRAME_RATE, 15)
            format.setInteger(android.media.MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            val c = android.media.MediaCodec.createEncoderByType("video/avc")
            codec = c
            c.configure(format, null, null, android.media.MediaCodec.CONFIGURE_FLAG_ENCODE)
            val s = c.createInputSurface()
            surface = s
            c.start()
            val m = android.media.MediaMuxer(file.path, android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m
            var track = -1
            var written = 0
            val info = android.media.MediaCodec.BufferInfo()

            fun drain(end: Boolean) {
                var waits = 0
                while (true) {
                    val index = c.dequeueOutputBuffer(info, 10_000)
                    if (index == android.media.MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        track = m.addTrack(c.outputFormat)
                        m.start()
                    } else if (index >= 0) {
                        val config = info.flags and android.media.MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (!config && info.size > 0 && track >= 0 && written < frames.size) {
                            info.presentationTimeUs = (frames[written].first - frames[0].first) * 1000
                            written++
                            m.writeSampleData(track, c.getOutputBuffer(index)!!, info)
                        }
                        c.releaseOutputBuffer(index, false)
                        if (info.flags and android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                    } else if (!end || ++waits > 200) return
                }
            }

            for ((_, jpeg) in frames) {
                val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                val canvas = s.lockHardwareCanvas()
                canvas.drawBitmap(bitmap, null, Rect(0, 0, width, height), null)
                s.unlockCanvasAndPost(canvas)
                drain(false)
            }
            c.signalEndOfInputStream()
            drain(true)
            m.stop()
            written > 0
        } catch (e: Exception) {
            false
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { muxer?.release() }
            surface?.release()
        }
    }
}

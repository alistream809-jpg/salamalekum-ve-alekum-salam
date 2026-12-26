package com.lenscam.app

import android.content.ContentValues
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.Rect
import android.media.*
import android.net.Uri
import android.provider.MediaStore
import java.io.File
import java.nio.ByteBuffer

object Media {
    const val FOLDER = "DCIM/LensCam/"

    fun values(name: String, mime: String) = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
        put(MediaStore.MediaColumns.MIME_TYPE, mime)
        put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER)
    }

    fun collection(video: Boolean): Uri =
        if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        else MediaStore.Images.Media.EXTERNAL_CONTENT_URI

    fun save(context: Context, file: File, name: String, video: Boolean): Uri? {
        val resolver = context.contentResolver
        val uri = resolver.insert(collection(video), values(name, if (video) "video/mp4" else "image/jpeg"))
            ?: return null
        return try {
            resolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
            uri
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            null
        }
    }

    /** Newest first; pairs of uri and isVideo. */
    fun list(context: Context): List<Pair<Uri, Boolean>> {
        val out = mutableListOf<Triple<Uri, Boolean, Long>>()
        for (video in listOf(false, true)) {
            context.contentResolver.query(
                collection(video),
                arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATE_ADDED),
                "${MediaStore.MediaColumns.RELATIVE_PATH}=?", arrayOf(FOLDER), null
            )?.use { c ->
                while (c.moveToNext()) {
                    val uri = Uri.withAppendedPath(collection(video), c.getLong(0).toString())
                    out.add(Triple(uri, video, c.getLong(1)))
                }
            }
        }
        return out.sortedByDescending { it.third }.map { it.first to it.second }
    }

    /**
     * Copies a clip without re-encoding. Keeps the part from the last key frame before [fromUs].
     * [speed] rescales timestamps (0.5 = half speed). Audio is dropped when speed is not 1.
     */
    fun remux(src: File, dst: File, fromUs: Long = 0, speed: Double = 1.0): Boolean {
        val ex = MediaExtractor()
        var muxer: MediaMuxer? = null
        return try {
            ex.setDataSource(src.path)
            val m = MediaMuxer(dst.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m
            val tracks = HashMap<Int, Int>()
            var bufferSize = 4 * 1024 * 1024
            var videoIndex = -1
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) videoIndex = i
                else if (speed != 1.0 || !mime.startsWith("audio/")) continue
                tracks[i] = m.addTrack(f)
                if (f.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE))
                    bufferSize = maxOf(bufferSize, f.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
            }
            val meta = MediaMetadataRetriever()
            meta.setDataSource(src.path)
            val rotation = meta.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toInt() ?: 0
            meta.release()
            m.setOrientationHint(rotation)
            m.start()

            ex.selectTrack(videoIndex)
            ex.seekTo(fromUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val start = maxOf(ex.sampleTime, 0L)
            ex.unselectTrack(videoIndex)

            val buffer = ByteBuffer.allocate(bufferSize)
            val info = MediaCodec.BufferInfo()
            for ((source, target) in tracks) {
                ex.selectTrack(source)
                ex.seekTo(start, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                while (true) {
                    val size = ex.readSampleData(buffer, 0)
                    if (size < 0) break
                    val time = ex.sampleTime - start
                    if (time >= 0) {
                        val flags = if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0)
                            MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        info.set(0, size, (time / speed).toLong(), flags)
                        m.writeSampleData(target, buffer, info)
                    }
                    ex.advance()
                }
                ex.unselectTrack(source)
            }
            m.stop()
            true
        } catch (e: Exception) {
            false
        } finally {
            ex.release()
            runCatching { muxer?.release() }
        }
    }

    fun durationUs(file: File): Long {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(file.path)
            (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L) * 1000
        } catch (e: Exception) { 0L } finally { r.release() }
    }

    /** Reads what was really recorded, so the app never claims more than the file holds. */
    fun describe(context: Context, uri: Uri): String {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(context, uri, null)
            var text = ""
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") != true) continue
                ex.selectTrack(i)
                var frames = 0
                var first = -1L
                var last = 0L
                while (frames < 120 && ex.sampleTime >= 0) {
                    if (first < 0) first = ex.sampleTime
                    last = maxOf(last, ex.sampleTime)
                    frames++
                    ex.advance()
                }
                val fps = if (last > first) Math.round((frames - 1) * 1e6 / (last - first)) else 0
                text = "${f.getInteger(MediaFormat.KEY_WIDTH)}×${f.getInteger(MediaFormat.KEY_HEIGHT)}, $fps fps"
                break
            }
            text
        } catch (e: Exception) { "" } finally { ex.release() }
    }

    /** Google Motion Photo: a JPEG with XMP metadata and the MP4 appended at the end. */
    fun motionPhoto(jpeg: File, clip: File, out: File) {
        val image = jpeg.readBytes()
        val video = clip.readBytes()
        val xmp = """<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"><rdf:Description rdf:about="" xmlns:GCamera="http://ns.google.com/photos/1.0/camera/" xmlns:Container="http://ns.google.com/photos/1.0/container/" xmlns:Item="http://ns.google.com/photos/1.0/container/item/" GCamera:MotionPhoto="1" GCamera:MotionPhotoVersion="1" GCamera:MotionPhotoPresentationTimestampUs="1500000" GCamera:MicroVideo="1" GCamera:MicroVideoVersion="1" GCamera:MicroVideoOffset="${video.size}"><Container:Directory><rdf:Seq><rdf:li rdf:parseType="Resource"><Container:Item Item:Mime="image/jpeg" Item:Semantic="Primary" Item:Length="0" Item:Padding="0"/></rdf:li><rdf:li rdf:parseType="Resource"><Container:Item Item:Mime="video/mp4" Item:Semantic="MotionPhoto" Item:Length="${video.size}" Item:Padding="0"/></rdf:li></rdf:Seq></Container:Directory></rdf:Description></rdf:RDF></x:xmpmeta>"""
        val payload = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray() + xmp.toByteArray()
        // Insert after the existing APP0/APP1 (EXIF) segments.
        var pos = 2
        while (pos + 4 < image.size && image[pos] == 0xFF.toByte() &&
            (image[pos + 1] == 0xE0.toByte() || image[pos + 1] == 0xE1.toByte())
        ) {
            pos += 2 + ((image[pos + 2].toInt() and 255) shl 8) + (image[pos + 3].toInt() and 255)
        }
        val length = payload.size + 2
        out.outputStream().use {
            it.write(image, 0, pos)
            it.write(byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (length shr 8).toByte(), length.toByte()))
            it.write(payload)
            it.write(image, pos, image.size - pos)
            it.write(video)
        }
    }

    /** Returns the video inside a motion photo, or null. */
    fun extractMotion(context: Context, uri: Uri): File? {
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
        for (i in bytes.size - 8 downTo 4) {
            if (bytes[i] == 'f'.code.toByte() && bytes[i + 1] == 't'.code.toByte() &&
                bytes[i + 2] == 'y'.code.toByte() && bytes[i + 3] == 'p'.code.toByte()
            ) {
                val file = File(context.cacheDir, "motion_view.mp4")
                file.outputStream().use { it.write(bytes, i - 4, bytes.size - i + 4) }
                return file
            }
        }
        return null
    }
}

/** Encodes still frames into a 30 fps H.264 time-lapse. Call from one background thread only. */
class TimeLapse(private val file: File) {
    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var surface: android.view.Surface? = null
    private var track = -1
    private var written = 0L
    private var width = 0
    private var height = 0

    fun add(jpeg: ByteArray, rotation: Int, mirror: Boolean) {
        val options = BitmapFactory.Options().apply { inSampleSize = 2 }
        var bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options) ?: return
        while (maxOf(bitmap.width, bitmap.height) > 3840) {
            bitmap = android.graphics.Bitmap.createScaledBitmap(bitmap, bitmap.width / 2, bitmap.height / 2, true)
        }
        val matrix = Matrix().apply {
            postRotate(rotation.toFloat())
            if (mirror) postScale(-1f, 1f)
        }
        val frame = android.graphics.Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (codec == null) start(frame.width >= frame.height)
        val s = surface ?: return
        val canvas = s.lockHardwareCanvas()
        // center crop to 16:9
        val target = width.toFloat() / height
        var w = frame.width
        var h = frame.height
        if (w.toFloat() / h > target) w = (h * target).toInt() else h = (w / target).toInt()
        val x = (frame.width - w) / 2
        val y = (frame.height - h) / 2
        canvas.drawBitmap(frame, Rect(x, y, x + w, y + h), Rect(0, 0, width, height), null)
        s.unlockCanvasAndPost(canvas)
        drain(false)
    }

    private fun start(landscape: Boolean) {
        width = if (landscape) 1920 else 1080
        height = if (landscape) 1080 else 1920
        val format = MediaFormat.createVideoFormat("video/avc", width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 16_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val c = MediaCodec.createEncoderByType("video/avc")
        c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        surface = c.createInputSurface()
        c.start()
        codec = c
        muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    }

    private fun drain(end: Boolean) {
        val c = codec ?: return
        val m = muxer ?: return
        if (end) c.signalEndOfInputStream()
        val info = MediaCodec.BufferInfo()
        var waits = 0
        while (true) {
            val index = c.dequeueOutputBuffer(info, 10_000)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                track = m.addTrack(c.outputFormat)
                m.start()
            } else if (index >= 0) {
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0 && track >= 0) {
                    info.presentationTimeUs = written++ * 33_333
                    m.writeSampleData(track, c.getOutputBuffer(index)!!, info)
                }
                c.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
            } else if (!end || ++waits > 200) return
        }
    }

    fun finish(): Boolean = try {
        drain(true)
        muxer?.stop()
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

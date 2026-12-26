package com.lenscam.app

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.provider.MediaStore
import java.io.File
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Bundle
import android.view.*
import android.widget.*
import androidx.activity.ComponentActivity
import kotlin.math.abs

class ViewerActivity : ComponentActivity() {
    private var items = listOf<Pair<Uri, Boolean>>()
    private var index = 0
    private lateinit var image: ImageView
    private lateinit var video: VideoView
    private lateinit var info: TextView
    private lateinit var liveBadge: TextView
    private lateinit var editButton: TextView
    private var editor: View? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK); fitsSystemWindows = true }
        image = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        video = VideoView(this)
        info = label("", 12f)
        root.addView(image, FrameLayout.LayoutParams(-1, -1))
        root.addView(video, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        root.addView(info, FrameLayout.LayoutParams(-1, dp(48), Gravity.TOP))

        liveBadge = label("◎ CANLI ▶", 13f, ACCENT).apply {
            background = round(Color.argb(170, 0, 0, 0), dp(16).toFloat())
        }
        liveBadge.pressable { playMotion() }
        root.addView(liveBadge, FrameLayout.LayoutParams(dp(110), dp(32), Gravity.TOP or Gravity.START).apply {
            setMargins(dp(12), dp(52), 0, 0)
        })

        val bar = LinearLayout(this)
        fun button(text: String, action: () -> Unit) {
            val b = label(text, 15f, ACCENT)
            b.pressable(action)
            bar.addView(b, LinearLayout.LayoutParams(0, dp(64), 1f))
            if (text == "Düzenle") editButton = b
        }
        button("Geri") { finish() }
        button("Paylaş") { share() }
        button("Düzenle") { openEditor() }
        button("Sil") { confirmDelete() }
        root.addView(bar, FrameLayout.LayoutParams(-1, dp(64), Gravity.BOTTOM))
        setContentView(root)

        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onFling(a: MotionEvent?, b: MotionEvent, vx: Float, vy: Float): Boolean {
                if (abs(vx) > abs(vy)) show(index + if (vx < 0) 1 else -1)
                return true
            }
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (items.getOrNull(index)?.second == true) {
                    if (video.isPlaying) video.pause() else video.start()
                }
                return true
            }
            override fun onLongPress(e: MotionEvent) { playMotion() }
        })
        val listener = View.OnTouchListener { _, e -> gestures.onTouchEvent(e) }
        image.setOnTouchListener(listener)
        video.setOnTouchListener(listener)
    }

    override fun onResume() {
        super.onResume()
        items = Media.list(this)
        show(index)
    }

    private fun show(target: Int) {
        if (items.isEmpty()) { finish(); return }
        index = target.coerceIn(0, items.size - 1)
        val (uri, isVideo) = items[index]
        video.stopPlayback()
        video.visibility = if (isVideo) View.VISIBLE else View.GONE
        image.visibility = if (isVideo) View.GONE else View.VISIBLE
        info.text = "${index + 1} / ${items.size}"
        editButton.visibility = if (isVideo) View.GONE else View.VISIBLE
        liveBadge.visibility = if (!isVideo && isLive(uri)) View.VISIBLE else View.GONE
        if (isVideo) {
            val detail = Media.describe(this, uri)
            info.text = "${index + 1} / ${items.size}   $detail"
            video.setVideoURI(uri)
            video.setOnPreparedListener { video.start() }
        } else {
            val bitmap: Bitmap? = runCatching {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { d, i, _ ->
                    d.setTargetSampleSize(maxOf(1, maxOf(i.size.width, i.size.height) / 2048))
                    info.text = "${index + 1} / ${items.size}   ${sizeText(i.size.width, i.size.height)}"
                }
            }.getOrNull()
            image.setImageBitmap(bitmap)
        }
    }

    private fun isLive(uri: Uri): Boolean = contentResolver.query(
        uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null
    )?.use { it.moveToFirst() && it.getString(0).contains(".MP") } == true

    private fun load(uri: Uri, maxSide: Int): Bitmap =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { d, i, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            d.setTargetSampleSize(maxOf(1, maxOf(i.size.width, i.size.height) / maxSide))
        }

    private fun openEditor() {
        val (uri, isVideo) = items.getOrNull(index) ?: return
        if (isVideo || editor != null) return
        val preview = runCatching { load(uri, 1600) }.getOrNull() ?: return
        var look = 0
        val values = floatArrayOf(1f, 0f, 0f, 0f) // strength, light, contrast, colour

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            isClickable = true
            fitsSystemWindows = true
        }
        val photo = ImageView(this).apply { setImageBitmap(preview) }
        panel.addView(photo, LinearLayout.LayoutParams(-1, 0, 1f))
        fun filter() = ColorMatrixColorFilter(Looks.matrix(look, values[0], values[1], values[2], values[3]))
        fun apply() { photo.colorFilter = filter() }

        listOf("Filtre gücü", "Işık", "Kontrast", "Renk").forEachIndexed { n, title ->
            val row = LinearLayout(this)
            row.addView(label(title, 12f), LinearLayout.LayoutParams(dp(90), dp(34)))
            val bar = SeekBar(this).apply {
                max = 200
                progress = if (n == 0) 200 else 100
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) {
                        values[n] = if (n == 0) p / 200f else (p - 100) / 100f
                        apply()
                    }
                    override fun onStartTrackingTouch(s: SeekBar) {}
                    override fun onStopTrackingTouch(s: SeekBar) {}
                })
            }
            row.addView(bar, LinearLayout.LayoutParams(0, dp(34), 1f))
            panel.addView(row)
        }

        val strip = LinearLayout(this)
        val small = Bitmap.createScaledBitmap(preview, 160, maxOf(1, 160 * preview.height / preview.width), true)
        val titles = mutableListOf<TextView>()
        Looks.names.forEachIndexed { n, title ->
            val cell = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val sample = ImageView(this).apply {
                setImageBitmap(small)
                scaleType = ImageView.ScaleType.CENTER_CROP
                colorFilter = ColorMatrixColorFilter(Looks.matrix(n, 1f, 0f, 0f, 0f))
            }
            val text = label(title, 11f, if (n == 0) ACCENT else Color.WHITE)
            titles.add(text)
            cell.addView(sample, LinearLayout.LayoutParams(dp(64), dp(64)))
            cell.addView(text, LinearLayout.LayoutParams(dp(72), dp(24)))
            cell.pressable {
                look = n
                titles.forEachIndexed { i, t -> t.setTextColor(if (i == n) ACCENT else Color.WHITE) }
                apply()
            }
            strip.addView(cell)
        }
        panel.addView(HorizontalScrollView(this).apply { addView(strip) })

        val buttons = LinearLayout(this)
        var turns = 0
        fun button(title: String, action: () -> Unit) {
            val b = label(title, 15f, ACCENT)
            b.pressable(action)
            buttons.addView(b, LinearLayout.LayoutParams(0, dp(56), 1f))
        }
        button("Vazgeç") { closeEditor() }
        button("Döndür") {
            turns = (turns + 1) % 4
            photo.setImageBitmap(rotate(preview, turns))
        }
        button("Kopya kaydet") {
            val colors = filter()
            closeEditor()
            Toast.makeText(this, "Kaydediliyor…", Toast.LENGTH_SHORT).show()
            Thread {
                val ok = saveEdit(uri, colors, turns)
                runOnUiThread {
                    Toast.makeText(this, if (ok) "Kaydedildi" else "Kaydedilemedi", Toast.LENGTH_SHORT).show()
                    items = Media.list(this)
                    show(0)
                }
            }.start()
        }
        panel.addView(buttons)

        editor = panel
        (image.parent as FrameLayout).addView(panel, FrameLayout.LayoutParams(-1, -1))
        panel.alpha = 0f
        panel.translationY = dp(60).toFloat()
        panel.animate().alpha(1f).translationY(0f).setDuration(260).start()
    }

    private fun closeEditor() {
        val panel = editor ?: return
        editor = null
        panel.animate().alpha(0f).translationY(dp(60).toFloat()).setDuration(200)
            .withEndAction { (panel.parent as? ViewGroup)?.removeView(panel) }.start()
    }

    private fun rotate(bitmap: Bitmap, turns: Int): Bitmap =
        if (turns == 0) bitmap else Bitmap.createBitmap(
            bitmap, 0, 0, bitmap.width, bitmap.height, Matrix().apply { postRotate(turns * 90f) }, true
        )

    /** Full size if memory allows, otherwise smaller. The original is never changed. */
    private fun saveEdit(uri: Uri, colors: ColorMatrixColorFilter, turns: Int): Boolean {
        for (maxSide in listOf(10000, 4096, 2048)) {
            try {
                val source = rotate(load(uri, maxSide), turns)
                val out = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
                Canvas(out).drawBitmap(source, 0f, 0f, Paint().apply { colorFilter = colors })
                val file = File(cacheDir, "EDIT_${System.currentTimeMillis()}.jpg")
                file.outputStream().use { out.compress(Bitmap.CompressFormat.JPEG, 97, it) }
                val saved = Media.save(this, file, file.name, false)
                file.delete()
                return saved != null
            } catch (e: OutOfMemoryError) {
                System.gc()
            } catch (e: Exception) {
                return false
            }
        }
        return false
    }

    private fun playMotion() {
        val (uri, isVideo) = items.getOrNull(index) ?: return
        if (isVideo) return
        val file = Media.extractMotion(this, uri) ?: return
        video.visibility = View.VISIBLE
        video.setVideoPath(file.path)
        video.setOnPreparedListener { video.start() }
        video.setOnCompletionListener {
            video.visibility = View.GONE
            video.setOnCompletionListener(null)
        }
    }

    private fun share() {
        val (uri, isVideo) = items.getOrNull(index) ?: return
        val intent = Intent(Intent.ACTION_SEND).setType(if (isVideo) "video/mp4" else "image/jpeg")
            .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(intent, "Paylaş"))
    }

    private fun confirmDelete() {
        val (uri, _) = items.getOrNull(index) ?: return
        AlertDialog.Builder(this).setMessage("Bu öğe silinsin mi?")
            .setPositiveButton("Sil") { _, _ ->
                runCatching { contentResolver.delete(uri, null, null) }
                    .onFailure { Toast.makeText(this, "Silinemedi", Toast.LENGTH_SHORT).show() }
                items = Media.list(this)
                show(index)
            }
            .setNegativeButton("Vazgeç", null).show()
    }
}

package com.lenscam.app

import android.Manifest
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.media.MediaRecorder
import android.net.Uri
import android.os.*
import android.util.Range
import android.util.Size
import android.view.*
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.*
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.*
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors
import kotlin.math.abs

enum class Mode(val title: String) {
    TIMELAPSE("HIZLANDIRILMIŞ"), SLOMO("AĞIR ÇEKİM"), VIDEO("VİDEO"), PHOTO("FOTO"), PORTRAIT("PORTRE")
}

@ExperimentalCamera2Interop
class MainActivity : ComponentActivity() {
    private lateinit var previewView: PreviewView
    private lateinit var grid: GridView
    private lateinit var shutter: ShutterView
    private lateinit var modeRow: LinearLayout
    private lateinit var lensRow: LinearLayout
    private lateinit var dial: ZoomDial
    private lateinit var stageView: FrameLayout
    private var liveFailed = false
    private var softLive = false
    private val frames = ArrayDeque<Pair<Long, ByteArray>>()
    private val frameWorker = Executors.newSingleThreadExecutor()
    private lateinit var thumb: ImageView
    private lateinit var flashButton: TextView
    private lateinit var liveButton: TextView
    private lateinit var timerButton: TextView
    private lateinit var hdrButton: TextView
    private lateinit var status: TextView
    private lateinit var pauseButton: TextView
    private lateinit var switchButton: TextView
    private lateinit var countdown: TextView
    private lateinit var flashOverlay: View

    private var provider: ProcessCameraProvider? = null
    private var extensions: ExtensionsManager? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null

    private var mode = Mode.PHOTO
    private var front = false
    private var rotation = Surface.ROTATION_0
    private var paused = false
    private var busy = false

    // rolling buffer for live photo
    private var liveRecording: Recording? = null
    private var liveFile: File? = null
    private var liveDone: ((File?) -> Unit)? = null
    private var liveBound = false

    private var timeLapse: TimeLapse? = null
    private var timeLapseFile: File? = null
    private var timeLapseStart = 0L
    private val worker = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("camera", MODE_PRIVATE) }
    private val main by lazy { ContextCompat.getMainExecutor(this) }

    private var quality: String
        get() = prefs.getString("quality", "4K")!!
        set(v) = prefs.edit().putString("quality", v).apply()
    private var fps: Int
        get() = prefs.getInt("fps", 30)
        set(v) = prefs.edit().putInt("fps", v).apply()
    private fun flag(key: String, default: Boolean = false) = prefs.getBoolean(key, default)
    private fun toggle(key: String, default: Boolean = false) =
        prefs.edit().putBoolean(key, !flag(key, default)).apply()
    private var flash: Int
        get() = prefs.getInt("flash", ImageCapture.FLASH_MODE_OFF)
        set(v) = prefs.edit().putInt("flash", v).apply()
    private var timer: Int
        get() = prefs.getInt("timer", 0)
        set(v) = prefs.edit().putInt("timer", v).apply()

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (granted(Manifest.permission.CAMERA)) startCamera()
        else status.text = "Kamera izni gerekli: Ayarlar > Uygulamalar > LensCam > İzinler"
    }
    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private val orientation by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(degrees: Int) {
                if (degrees == ORIENTATION_UNKNOWN || recording != null || busy) return
                val next = currentRotation(degrees)
                if (next == rotation) return
                rotation = next
                imageCapture?.targetRotation = rotation
                videoCapture?.targetRotation = rotation
                liveRecording?.stop() // restart the buffer with the new orientation
            }
        }
    }
    private fun currentRotation(d: Int) = when (d) {
        in 45..134 -> Surface.ROTATION_270
        in 135..224 -> Surface.ROTATION_180
        in 225..314 -> Surface.ROTATION_90
        else -> Surface.ROTATION_0
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
    }

    override fun onStart() {
        super.onStart()
        orientation.enable()
        if (granted(Manifest.permission.CAMERA)) startCamera()
        else permissions.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
    }

    override fun onResume() {
        super.onResume()
        refreshThumbnail()
    }

    override fun onStop() {
        super.onStop()
        orientation.disable()
        handler.removeCallbacksAndMessages(null)
        countdown.text = ""
        busy = false
        recording?.stop()
        stopLive()
        if (timeLapse != null) stopTimeLapse()
    }

    // ---------- UI ----------

    @SuppressLint("ClickableViewAccessibility")
    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK); fitsSystemWindows = true }
        previewView = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FIT_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
        val stage = FrameLayout(this)
        stageView = stage
        stage.addView(previewView, FrameLayout.LayoutParams(-1, -1))
        grid = GridView(this)
        stage.addView(grid, FrameLayout.LayoutParams(-1, -1))
        flashOverlay = View(this).apply { setBackgroundColor(Color.BLACK); alpha = 0f }
        stage.addView(flashOverlay, FrameLayout.LayoutParams(-1, -1))
        root.addView(stage, FrameLayout.LayoutParams(-1, -1).apply {
            topMargin = dp(52); bottomMargin = dp(172)
        })

        val top = LinearLayout(this)
        fun topItem(action: () -> Unit): TextView {
            val t = label("", 13f)
            t.pressable(action)
            top.addView(t, LinearLayout.LayoutParams(0, -1, 1f))
            return t
        }
        flashButton = topItem {
            flash = (flash + 1) % 3
            imageCapture?.flashMode = flash
            updateTorch()
            updateTop()
        }
        hdrButton = topItem { if (videoMode()) cycleQuality() else { toggle("hdr"); bind() } }
        liveButton = topItem {
            if (videoMode()) cycleFps()
            else {
                toggle("live", true); bind()
                toast(if (flag("live", true)) "Canlı Foto açık" else "Canlı Foto kapalı")
            }
        }
        timerButton = topItem { timer = when (timer) { 0 -> 3; 3 -> 10; else -> 0 }; updateTop() }
        topItem { showSettings() }.text = "⚙"
        root.addView(top, FrameLayout.LayoutParams(-1, dp(52), Gravity.TOP))

        status = label("", 13f).apply { setShadowLayer(8f, 0f, 0f, Color.BLACK) }
        root.addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(60)
        })
        countdown = label("", 96f)
        root.addView(countdown, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        dial = ZoomDial(this).apply { visibility = View.GONE }
        root.addView(dial, FrameLayout.LayoutParams(-1, dp(92), Gravity.BOTTOM).apply { bottomMargin = dp(170) })
        lensRow = LinearLayout(this).apply { gravity = Gravity.CENTER }
        root.addView(lensRow, FrameLayout.LayoutParams(-1, dp(48), Gravity.BOTTOM).apply {
            bottomMargin = dp(178)
        })

        modeRow = LinearLayout(this)
        for (m in Mode.values()) {
            val t = label(m.title, 13f)
            t.tag = m
            t.setPadding(dp(12), 0, dp(12), 0)
            t.setOnClickListener { setMode(m) }
            modeRow.addView(t, LinearLayout.LayoutParams(-2, dp(44)))
        }
        root.addView(modeRow, FrameLayout.LayoutParams(-2, dp(44), Gravity.BOTTOM or Gravity.START).apply {
            bottomMargin = dp(124)
        })

        shutter = ShutterView(this)
        shutter.pressable { onShutter() }
        root.addView(shutter, FrameLayout.LayoutParams(dp(78), dp(78), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(32)
        })
        thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = round(Color.DKGRAY, dp(8).toFloat())
            clipToOutline = true
        }
        thumb.pressable {
            if (recording == null && Media.list(this).isNotEmpty())
                startActivity(Intent(this, ViewerActivity::class.java))
        }
        root.addView(thumb, FrameLayout.LayoutParams(dp(52), dp(52), Gravity.BOTTOM or Gravity.START).apply {
            setMargins(dp(28), 0, 0, dp(45))
        })
        switchButton = label("⟲", 28f).apply { background = round(Color.argb(60, 255, 255, 255), dp(26).toFloat()) }
        switchButton.pressable {
            if (recording != null || timeLapse != null || busy) return@pressable
            front = !front
            previewView.animate().rotationY(90f).setDuration(140).withEndAction {
                previewView.rotationY = -90f
                previewView.animate().rotationY(0f).setStartDelay(120).setDuration(220).start()
            }.start()
            switchButton.animate().rotationBy(-180f).setDuration(300).start()
            bind()
        }
        root.addView(switchButton, FrameLayout.LayoutParams(dp(52), dp(52), Gravity.BOTTOM or Gravity.END).apply {
            setMargins(0, 0, dp(28), dp(45))
        })
        pauseButton = label("❚❚", 18f).apply {
            background = round(Color.argb(60, 255, 255, 255), dp(26).toFloat())
            visibility = View.GONE
        }
        pauseButton.pressable {
            val r = recording ?: return@pressable
            paused = !paused
            if (paused) r.pause() else r.resume()
            pauseButton.text = if (paused) "▶" else "❚❚"
        }
        root.addView(pauseButton, FrameLayout.LayoutParams(dp(52), dp(52), Gravity.BOTTOM or Gravity.END).apply {
            setMargins(0, 0, dp(28), dp(45))
        })

        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val z = camera?.cameraInfo?.zoomState?.value ?: return true
                val ratio = (z.zoomRatio * d.scaleFactor).coerceIn(z.minZoomRatio, z.maxZoomRatio)
                camera?.cameraControl?.setZoomRatio(ratio)
                updateLensLabels(ratio)
                showDial(ratio)
                return true
            }
        })
        val gesture = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                val point = previewView.meteringPointFactory.createPoint(e.x, e.y)
                camera?.cameraControl?.startFocusAndMetering(FocusMeteringAction.Builder(point).build())
                showFocus(stage, e.x, e.y)
                return true
            }
            override fun onFling(a: MotionEvent?, b: MotionEvent, vx: Float, vy: Float): Boolean {
                if (abs(vx) > abs(vy) && !scale.isInProgress) {
                    val next = mode.ordinal + if (vx < 0) 1 else -1
                    Mode.values().getOrNull(next)?.let { setMode(it) }
                }
                return true
            }
        })
        previewView.setOnTouchListener { _, e ->
            scale.onTouchEvent(e)
            if (e.pointerCount == 1) gesture.onTouchEvent(e)
            true
        }
        setContentView(root)
        modeRow.post { centerMode(false) }
        updateTop()
    }

    private fun showFocus(stage: FrameLayout, x: Float, y: Float) {
        val size = dp(72)
        val box = View(this).apply {
            background = round(Color.TRANSPARENT, 4f).apply { setStroke(dp(1), ACCENT) }
            this.x = x - size / 2; this.y = y - size / 2
            scaleX = 1.4f; scaleY = 1.4f
        }
        stage.addView(box, FrameLayout.LayoutParams(size, size))
        box.animate().scaleX(1f).scaleY(1f).setDuration(220).withEndAction {
            box.animate().alpha(0f).setStartDelay(700).withEndAction { stage.removeView(box) }.start()
        }.start()
    }

    private fun updateTop() {
        flashButton.text = "⚡ " + when (flash) {
            ImageCapture.FLASH_MODE_ON -> "Açık"
            ImageCapture.FLASH_MODE_AUTO -> "Oto"
            else -> "Kapalı"
        }
        flashButton.setTextColor(if (flash == ImageCapture.FLASH_MODE_OFF) Color.WHITE else ACCENT)
        hdrButton.text = if (videoMode()) currentQuality() else "HDR"
        hdrButton.setTextColor(if (videoMode() || flag("hdr")) ACCENT else Color.WHITE)
        liveButton.text = if (videoMode()) "${currentFps()} fps" else "◎ CANLI"
        liveButton.setTextColor(if (videoMode() || flag("live", true)) ACCENT else Color.WHITE)
        timerButton.text = if (timer == 0) "⏱" else "⏱ $timer sn"
        timerButton.setTextColor(if (timer == 0) Color.WHITE else ACCENT)
        hdrButton.visibility = if (mode == Mode.VIDEO || (mode == Mode.PHOTO && extensionOk(ExtensionMode.HDR))) View.VISIBLE else View.INVISIBLE
        liveButton.visibility = if (mode == Mode.PHOTO || mode == Mode.VIDEO) View.VISIBLE else View.INVISIBLE
        grid.visibility = if (flag("grid")) View.VISIBLE else View.GONE
    }

    private fun centerMode(animate: Boolean) {
        var target = 0f
        for (i in 0 until modeRow.childCount) {
            val v = modeRow.getChildAt(i) as TextView
            val selected = v.tag == mode
            v.setTextColor(if (selected) ACCENT else Color.WHITE)
            if (selected) target = (modeRow.parent as View).width / 2f - (v.left + v.width / 2f)
        }
        if (animate) modeRow.animate().translationX(target).setInterpolator(android.view.animation.OvershootInterpolator(1.4f)).setDuration(360).start()
        else modeRow.translationX = target
    }

    private fun setMode(m: Mode) {
        if (m == mode || recording != null || timeLapse != null || busy) return
        if (m == Mode.PORTRAIT && !extensionOk(ExtensionMode.BOKEH)) {
            toast("Bu telefon bu kamerada portre modunu uygulamalara açmıyor"); return
        }
        if (m == Mode.SLOMO && slowFps() == 0) {
            toast("Bu kamera 60 fps ve üzerini desteklemiyor"); return
        }
        mode = m
        centerMode(true)
        previewView.animate().alpha(0f).setDuration(120).withEndAction {
            bind()
            previewView.animate().alpha(1f).setStartDelay(150).setDuration(220).start()
        }.start()
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun haptic() {
        window.decorView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }

    // ---------- Camera ----------

    private fun selector() =
        if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA

    private fun info(): CameraInfo? = provider?.let { p ->
        runCatching { selector().filter(p.availableCameraInfos).firstOrNull() }.getOrNull()
    }

    private fun extensionOk(type: Int) =
        runCatching { extensions?.isExtensionAvailable(selector(), type) == true }.getOrDefault(false)

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val p = future.get()
            provider = p
            val ext = ExtensionsManager.getInstanceAsync(this, p)
            ext.addListener({
                extensions = runCatching { ext.get() }.getOrNull()
                bind()
            }, main)
        }, main)
    }

    /** Video qualities and frame rates this camera really reports. */
    private fun qualities(): List<Pair<String, Quality>> {
        val i = info() ?: return emptyList()
        val supported = Recorder.getVideoCapabilities(i).getSupportedQualities(DynamicRange.SDR)
        return listOf("4K" to Quality.UHD, "1080p" to Quality.FHD, "720p" to Quality.HD)
            .filter { it.second in supported }
    }

    private fun frameRates(q: String): List<Int> {
        val i = info() ?: return listOf(30)
        val size = when (q) { "4K" -> Size(3840, 2160); "1080p" -> Size(1920, 1080); else -> Size(1280, 720) }
        val map = Camera2CameraInfo.from(i)
            .getCameraCharacteristic(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val minDuration = runCatching { map?.getOutputMinFrameDuration(MediaRecorder::class.java, size) ?: 0L }
            .getOrDefault(0L)
        return listOf(24, 30, 60).filter { f ->
            i.supportedFrameRateRanges.any { it.lower <= f && it.upper == f } &&
                (minDuration == 0L || minDuration <= 1_000_000_000L / f + 100_000)
        }.ifEmpty { listOf(30) }
    }

    private fun slowFps(): Int {
        val top = info()?.supportedFrameRateRanges?.maxOfOrNull { it.upper } ?: 0
        return when {
            top >= 120 -> 120
            frameRates("1080p").contains(60) -> 60
            else -> 0
        }
    }

    private fun bind() {
        val p = provider ?: return
        stopLive()
        liveFailed = false
        softLive = false
        handler.removeCallbacks(grabFrames)
        frames.clear()
        dial.visibility = View.GONE
        lensRow.alpha = 1f
        p.unbindAll()
        camera = null; imageCapture = null; videoCapture = null; liveBound = false
        if (mode == Mode.PORTRAIT && !extensionOk(ExtensionMode.BOKEH)) mode = Mode.PHOTO
        if (mode == Mode.SLOMO && slowFps() == 0) mode = Mode.PHOTO
        centerMode(true)

        val isVideo = mode == Mode.VIDEO || mode == Mode.SLOMO
        val ratio = if (mode == Mode.PHOTO || mode == Mode.PORTRAIT) AspectRatio.RATIO_4_3 else AspectRatio.RATIO_16_9
        val resolution = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy(ratio, AspectRatioStrategy.FALLBACK_RULE_AUTO))
            .build()
        val previewBuilder = Preview.Builder().setResolutionSelector(resolution)

        if (isVideo && flag("stab", true) && stabilizationSupported()) {
            Camera2Interop.Extender(previewBuilder).setCaptureRequestOption(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
            )
        }
        val preview = previewBuilder.build()
        preview.setSurfaceProvider(previewView.surfaceProvider)

        var cameraSelector = selector()
        val useCases = mutableListOf<UseCase>(preview)
        var extensionUsed = false
        val extension = when {
            mode == Mode.PORTRAIT -> ExtensionMode.BOKEH
            mode == Mode.PHOTO && flag("hdr") -> ExtensionMode.HDR
            mode == Mode.PHOTO && flag("night") -> ExtensionMode.NIGHT
            else -> ExtensionMode.NONE
        }
        if (extension != ExtensionMode.NONE && extensionOk(extension)) {
            cameraSelector = extensions!!.getExtensionEnabledCameraSelector(selector(), extension)
            extensionUsed = true
        }

        if (isVideo) {
            val available = qualities()
            val wanted = if (mode == Mode.SLOMO) "1080p" else quality
            val chosen = available.firstOrNull { it.first == wanted } ?: available.firstOrNull()
            val rate = if (mode == Mode.SLOMO) slowFps()
                else frameRates(chosen?.first ?: "1080p").let { if (fps in it) fps else 30 }
            videoCapture = buildVideo(chosen?.second ?: Quality.HIGHEST, rate)
            useCases.add(videoCapture!!)
            status.text = if (mode == Mode.SLOMO) "1080p, $rate fps → ${rate / 30}× yavaş"
                else "${chosen?.first ?: ""}, $rate fps"
        } else {
            val photo = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy(ratio, AspectRatioStrategy.FALLBACK_RULE_AUTO))
                .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
            val live = mode == Mode.PHOTO && flag("live", true) && !extensionUsed
            if (!live && !extensionUsed && mode == Mode.PHOTO)
                photo.setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
            imageCapture = ImageCapture.Builder()
                .setResolutionSelector(photo.build())
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .setJpegQuality(97)
                .setFlashMode(flash)
                .setTargetRotation(rotation)
                .build()
            useCases.add(imageCapture!!)
            if (live) {
                videoCapture = buildVideo(Quality.FHD, 30)
                useCases.add(videoCapture!!)
                liveBound = true
            }
            status.text = if (mode == Mode.TIMELAPSE) "Saniyede 1 kare, 30 fps oynatma" else ""
        }

        camera = try {
            p.bindToLifecycle(this, cameraSelector, *useCases.toTypedArray())
        } catch (e: Exception) {
            if (liveBound) {
                // Try smaller clip sizes before giving up on Live Photo.
                var result: Camera? = null
                for (q in listOf(Quality.HD, Quality.SD)) {
                    useCases.remove(videoCapture!!)
                    videoCapture = buildVideo(q, 30)
                    useCases.add(videoCapture!!)
                    result = runCatching {
                        p.unbindAll()
                        p.bindToLifecycle(this, cameraSelector, *useCases.toTypedArray())
                    }.getOrNull()
                    if (result != null) break
                }
                if (result == null) {
                    useCases.remove(videoCapture!!)
                    videoCapture = null; liveBound = false; liveFailed = true
                                        result = runCatching { p.bindToLifecycle(this, cameraSelector, *useCases.toTypedArray()) }.getOrNull()
                }
                result
            } else {
                toast("Kamera bu ayarla açılamadı: ${e.message}")
                null
            }
        }
        shutter.video = isVideo || mode == Mode.TIMELAPSE
        updateTop()
        buildLenses()
        updateTorch()
        if (liveBound) handler.postDelayed(startLiveTask, 600)
        // Every other case (no camera support, HDR) builds the clip from preview frames.
        softLive = mode == Mode.PHOTO && flag("live", true) && !liveBound && camera != null
        if (softLive) handler.postDelayed(grabFrames, 600)
    }

    private val grabFrames: Runnable = object : Runnable {
        override fun run() {
            if (!softLive) return
            handler.postDelayed(this, 80)
            val bitmap = previewView.bitmap ?: return
            val time = SystemClock.elapsedRealtime()
            frameWorker.execute {
                val scale = minOf(1f, 1280f / maxOf(bitmap.width, bitmap.height))
                val small = android.graphics.Bitmap.createScaledBitmap(
                    bitmap, (bitmap.width * scale).toInt(), (bitmap.height * scale).toInt(), true
                )
                val out = java.io.ByteArrayOutputStream()
                small.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, out)
                val bytes = out.toByteArray()
                handler.post {
                    frames.addLast(time to bytes)
                    while (frames.isNotEmpty() && time - frames.first().first > 8000) frames.removeFirst()
                }
            }
        }
    }

    private fun stabilizationSupported(): Boolean {
        val i = info() ?: return false
        return Camera2CameraInfo.from(i)
            .getCameraCharacteristic(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
            ?.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true
    }

    private fun buildVideo(q: Quality, rate: Int): VideoCapture<Recorder> {
        val recorder = Recorder.Builder()
            .setQualitySelector(QualitySelector.from(q, FallbackStrategy.lowerQualityOrHigherThan(q)))
            .build()
        val builder = VideoCapture.Builder(recorder)
            .setTargetFrameRate(Range(rate, rate))
            .setTargetRotation(rotation)
        if (flag("mirror", true)) builder.setMirrorMode(MirrorMode.MIRROR_MODE_ON_FRONT_ONLY)
        return builder.build()
    }

    private fun updateTorch() {
        val on = (mode == Mode.VIDEO || mode == Mode.SLOMO) && flash == ImageCapture.FLASH_MODE_ON
        if (camera?.cameraInfo?.hasFlashUnit() == true) camera?.cameraControl?.enableTorch(on)
    }

    private fun buildLenses() {
        lensRow.removeAllViews()
        val z = camera?.cameraInfo?.zoomState?.value ?: return
        val stops = mutableListOf<Float>()
        if (z.minZoomRatio < 0.95f) stops.add(z.minZoomRatio)
        listOf(1f, 2f, 3f, 5f).filter { it <= z.maxZoomRatio }.forEach { stops.add(it) }
        for (stop in stops) {
            val t = label("", 12f)
            t.tag = stop
            t.background = round(Color.argb(130, 0, 0, 0), dp(20).toFloat())
            var startX = 0f
            var startZoom = 1f
            var dragging = false
            t.setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = e.rawX
                        startZoom = camera?.cameraInfo?.zoomState?.value?.zoomRatio ?: 1f
                        dragging = false
                        v.animate().scaleX(.85f).scaleY(.85f).setDuration(80).start()
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (abs(e.rawX - startX) > dp(10)) dragging = true
                        if (dragging) {
                            val range = z.maxZoomRatio / z.minZoomRatio
                            val factor = Math.pow(range.toDouble(), ((startX - e.rawX) / lensRow.width).toDouble())
                            val ratio = (startZoom * factor.toFloat()).coerceIn(z.minZoomRatio, z.maxZoomRatio)
                            camera?.cameraControl?.setZoomRatio(ratio)
                            updateLensLabels(ratio)
                            showDial(ratio)
                        }
                    }
                    MotionEvent.ACTION_UP -> if (!dragging) { haptic(); animateZoom(stop) }
                    MotionEvent.ACTION_CANCEL -> updateLensLabels(startZoom)
                }
                true
            }
            lensRow.addView(t, LinearLayout.LayoutParams(dp(38), dp(38)).apply { setMargins(dp(5), 0, dp(5), 0) })
        }
        updateLensLabels(z.zoomRatio)
    }

    private fun short(f: Float) = String.format(Locale.US, "%.1f", f).removeSuffix(".0")

    private fun updateLensLabels(ratio: Float) {
        var active: View? = null
        for (i in 0 until lensRow.childCount) {
            val v = lensRow.getChildAt(i)
            if (ratio >= (v.tag as Float) - 0.02f) active = v
        }
        for (i in 0 until lensRow.childCount) {
            val v = lensRow.getChildAt(i) as TextView
            val on = v == active
            v.text = if (on) short(ratio) + "×" else short(v.tag as Float)
            v.setTextColor(if (on) ACCENT else Color.WHITE)
            v.animate().scaleX(if (on) 1.12f else 1f).scaleY(if (on) 1.12f else 1f).setDuration(120).start()
        }
    }

    private val hideDial = Runnable {
        dial.animate().alpha(0f).translationY(dp(30).toFloat()).setDuration(200)
            .withEndAction { dial.visibility = View.GONE }.start()
        lensRow.animate().alpha(1f).setDuration(200).start()
    }

    private fun showDial(ratio: Float) {
        val z = camera?.cameraInfo?.zoomState?.value ?: return
        handler.removeCallbacks(hideDial)
        dial.animate().cancel()
        if (dial.visibility != View.VISIBLE) {
            dial.visibility = View.VISIBLE
            dial.alpha = 0f
            dial.translationY = dp(30).toFloat()
            dial.animate().alpha(1f).translationY(0f).setDuration(180).start()
        }
        lensRow.alpha = 0f
        dial.set(ratio, z.minZoomRatio, z.maxZoomRatio)
        handler.postDelayed(hideDial, 1100)
    }

    private fun videoMode() = mode == Mode.VIDEO || mode == Mode.SLOMO

    private fun currentQuality(): String {
        val available = qualities().map { it.first }
        return if (quality in available) quality else available.firstOrNull() ?: "1080p"
    }

    private fun currentFps(): Int = frameRates(currentQuality()).let { if (fps in it) fps else 30 }

    private fun cycleQuality() {
        if (recording != null) return
        val list = qualities().map { it.first }
        if (list.isEmpty()) return
        quality = list[(list.indexOf(currentQuality()) + 1) % list.size]
        if ("4K" !in list) toast("Bu kamera uygulamalara 4K video vermiyor")
        bind()
    }

    private fun cycleFps() {
        if (recording != null) return
        val list = frameRates(currentQuality())
        fps = list[(list.indexOf(currentFps()) + 1) % list.size]
        if (list.size == 1) toast("Bu çözünürlükte yalnızca ${list[0]} fps destekleniyor")
        bind()
    }

    /** The shot shrinks into the gallery button. */
    private fun flyToThumb() {
        val bitmap = previewView.bitmap ?: return
        val ghost = ImageView(this).apply { setImageBitmap(bitmap); scaleType = ImageView.ScaleType.CENTER_CROP }
        val root = stageView.parent as FrameLayout
        root.addView(ghost, FrameLayout.LayoutParams(stageView.width, stageView.height).apply {
            topMargin = stageView.top
        })
        val scaleX = thumb.width.toFloat() / stageView.width
        val scaleY = thumb.height.toFloat() / stageView.height
        ghost.pivotX = 0f
        ghost.pivotY = 0f
        ghost.animate().x(thumb.x).y(thumb.y).scaleX(scaleX).scaleY(scaleY).setDuration(420)
            .setInterpolator(android.view.animation.DecelerateInterpolator(1.8f))
            .withEndAction { root.removeView(ghost) }.start()
    }

    private fun animateZoom(target: Float) {
        val from = camera?.cameraInfo?.zoomState?.value?.zoomRatio ?: return
        ValueAnimator.ofFloat(from, target).apply {
            duration = 300
            addUpdateListener {
                val v = it.animatedValue as Float
                camera?.cameraControl?.setZoomRatio(v)
                updateLensLabels(v)
            }
            start()
        }
    }

    // ---------- Capture ----------

    private fun name() = "IMG_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())

    private fun onShutter() {
        if (camera == null || busy) return
        haptic()
        if (recording != null) { recording?.stop(); return }
        if (timeLapse != null) { stopTimeLapse(); return }
        busy = true
        var left = timer
        fun tick() {
            if (left > 0) {
                countdown.text = left.toString()
                left--
                handler.postDelayed({ tick() }, 1000)
            } else {
                countdown.text = ""
                busy = false
                when (mode) {
                    Mode.PHOTO, Mode.PORTRAIT -> takePhoto()
                    Mode.VIDEO, Mode.SLOMO -> startVideo()
                    Mode.TIMELAPSE -> startTimeLapse()
                }
            }
        }
        tick()
    }

    private fun blink() {
        flashOverlay.alpha = 1f
        flashOverlay.animate().alpha(0f).setDuration(220).start()
    }

    private fun takePhoto() {
        val capture = imageCapture ?: return
        busy = true
        val jpeg = File(cacheDir, name() + ".jpg")
        val metadata = ImageCapture.Metadata()
        metadata.isReversedHorizontal = front && flag("mirror", true)
        val options = ImageCapture.OutputFileOptions.Builder(jpeg).setMetadata(metadata).build()
        val wantsLive = liveRecording != null
        val wantsFrames = softLive
        val shotTime = SystemClock.elapsedRealtime()
        flyToThumb()
        blink()
        capture.takePicture(options, main, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                if (wantsLive && liveRecording != null) {
                    status.text = "CANLI"
                    handler.removeCallbacks(rotateLiveTask)
                    handler.postDelayed({
                        liveDone = { clip -> savePhoto(jpeg, clip) }
                        liveRecording?.stop()
                    }, 1500)
                } else if (wantsFrames) {
                    status.text = "CANLI"
                    handler.postDelayed({
                        val clip = frames.filter { it.first >= shotTime - 1500 && it.first <= shotTime + 1500 }
                        savePhoto(jpeg, null, clip)
                    }, 1500)
                } else savePhoto(jpeg, null)
            }
            override fun onError(e: ImageCaptureException) {
                busy = false
                jpeg.delete()
                toast("Fotoğraf çekilemedi: ${e.message}")
            }
        })
    }

    private fun savePhoto(jpeg: File, recorded: File?, preview: List<Pair<Long, ByteArray>> = emptyList()) {
        worker.execute {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(jpeg.path, bounds)
            var clip = recorded
            if (clip == null && preview.isNotEmpty()) {
                val built = File(cacheDir, "frames.mp4")
                if (FrameClip.encode(preview, built)) clip = built
            }
            var file = jpeg
            var fileName = jpeg.name
            if (clip != null) {
                val trimmed = File(cacheDir, "trim.mp4")
                val source: File = clip!!
                val from = maxOf(0L, Media.durationUs(source) - 3_000_000)
                if (Media.remux(source, trimmed, from)) {
                    val motion = File(cacheDir, "motion.jpg")
                    Media.motionPhoto(jpeg, trimmed, motion)
                    file = motion
                    fileName = jpeg.nameWithoutExtension + ".MP.jpg"
                }
                trimmed.delete(); source.delete()
            }
            val uri = Media.save(this, file, fileName, false)
            file.delete(); jpeg.delete()
            handler.post {
                busy = false
                status.text = ""
                if (uri == null) toast("Kaydedilemedi")
                else {
                    toast(sizeText(bounds.outWidth, bounds.outHeight))
                    refreshThumbnail()
                }
                if (liveBound && liveRecording == null) startLiveTask.run()
            }
        }
    }

    // ---------- Live photo buffer ----------

    private val startLiveTask: Runnable = Runnable { startLive() }
    private val rotateLiveTask: Runnable = Runnable { liveRecording?.stop() }

    @SuppressLint("MissingPermission")
    private fun startLive() {
        val v = videoCapture ?: return
        if (!liveBound || liveRecording != null) return
        val file = File(cacheDir, "live_${System.currentTimeMillis()}.mp4")
        var pending = v.output.prepareRecording(this, FileOutputOptions.Builder(file).build())
        if (granted(Manifest.permission.RECORD_AUDIO)) pending = pending.withAudioEnabled()
        liveFile = file
        liveRecording = pending.start(main) { e ->
            if (e is VideoRecordEvent.Finalize && liveFile == file) {
                liveRecording = null
                val done = liveDone
                liveDone = null
                if (done != null) done(if (file.length() > 0) file else null)
                else {
                    file.delete()
                    if (liveBound && !e.hasError()) startLive()
                }
            } else if (e is VideoRecordEvent.Finalize) file.delete()
        }
        handler.postDelayed(rotateLiveTask, 12_000)
    }

    private fun stopLive() {
        handler.removeCallbacks(startLiveTask)
        handler.removeCallbacks(rotateLiveTask)
        liveBound = false
        liveRecording?.stop()
        liveRecording = null
        liveFile = null
        liveDone = null
    }

    // ---------- Video ----------

    @SuppressLint("MissingPermission")
    private fun startVideo() {
        val v = videoCapture ?: return
        val slow = if (mode == Mode.SLOMO) slowFps() / 30 else 1
        val temp = File(cacheDir, name().replace("IMG", "VID") + ".mp4")
        var pending = v.output.prepareRecording(this, FileOutputOptions.Builder(temp).build())
        if (slow == 1 && granted(Manifest.permission.RECORD_AUDIO)) pending = pending.withAudioEnabled()
        paused = false
        recording = pending.start(main) { e ->
            if (e is VideoRecordEvent.Status) {
                val s = e.recordingStats.recordedDurationNanos / 1_000_000_000
                status.text = String.format(Locale.US, "● %02d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
            } else if (e is VideoRecordEvent.Finalize) {
                recording = null
                recordingUi(false)
                status.text = "Kaydediliyor…"
                saveVideo(temp, slow)
            }
        }
        recordingUi(true)
    }

    private fun recordingUi(on: Boolean) {
        shutter.recording = on
        status.background = if (on) round(RECORD, dp(6).toFloat()) else null
        status.setPadding(dp(8), dp(2), dp(8), dp(2))
        pauseButton.visibility = if (on && timeLapse == null) View.VISIBLE else View.GONE
        pauseButton.text = "❚❚"
        switchButton.visibility = if (on) View.GONE else View.VISIBLE
        modeRow.visibility = if (on) View.INVISIBLE else View.VISIBLE
    }

    private fun saveVideo(temp: File, slow: Int) {
        worker.execute {
            var file = temp
            if (slow > 1) {
                val out = File(cacheDir, "slow.mp4")
                if (Media.remux(temp, out, speed = 1.0 / slow)) file = out
            }
            val uri = if (file.length() > 0) Media.save(this, file, temp.name, true) else null
            file.delete(); temp.delete()
            val detail = uri?.let { Media.describe(this, it) }
            handler.post {
                status.text = ""
                if (uri == null) toast("Video kaydedilemedi")
                else { toast("Kaydedildi: $detail"); refreshThumbnail() }
            }
        }
    }

    // ---------- Time-lapse ----------

    private fun startTimeLapse() {
        val file = File(cacheDir, name().replace("IMG", "VID") + ".mp4")
        timeLapseFile = file
        timeLapse = TimeLapse(file)
        timeLapseStart = SystemClock.elapsedRealtime()
        recordingUi(true)
        timeLapseTick.run()
    }

    private val timeLapseTick: Runnable = object : Runnable {
        override fun run() {
            val tick: Runnable = this
            val lapse = timeLapse ?: return
            val capture = imageCapture ?: return
            val s = (SystemClock.elapsedRealtime() - timeLapseStart) / 1000
            status.text = String.format(Locale.US, "● %02d:%02d", s / 60, s % 60)
            val mirror = front && flag("mirror", true)
            capture.takePicture(worker, object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val buffer = image.planes[0].buffer
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
                    val degrees = image.imageInfo.rotationDegrees
                    image.close()
                    runCatching { lapse.add(bytes, degrees, mirror) }
                    handler.post { if (timeLapse === lapse) handler.postDelayed(tick, 1000) }
                }
                override fun onError(e: ImageCaptureException) {
                    handler.post { if (timeLapse === lapse) handler.postDelayed(tick, 1000) }
                }
            })
        }
    }

    private fun stopTimeLapse() {
        val lapse = timeLapse ?: return
        val file = timeLapseFile ?: return
        timeLapse = null
        handler.removeCallbacks(timeLapseTick)
        recordingUi(false)
        status.text = "Kaydediliyor…"
        worker.execute {
            if (lapse.finish()) saveVideo(file, 1)
            else handler.post { status.text = ""; toast("Kayıt çok kısa") }
        }
    }

    private fun refreshThumbnail() {
        val first = Media.list(this).firstOrNull()
        if (first == null) { thumb.setImageDrawable(null); return }
        val uri: Uri = first.first
        runCatching { contentResolver.loadThumbnail(uri, Size(200, 200), null) }.getOrNull()?.let {
            thumb.setImageBitmap(it)
            thumb.scaleX = .4f; thumb.scaleY = .4f
            thumb.animate().scaleX(1f).scaleY(1f).setDuration(260).start()
        }
    }

    // ---------- Settings ----------

    private fun showSettings() {
        if (recording != null || timeLapse != null || busy) return
        val names = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        fun onOff(v: Boolean) = if (v) "Açık" else "Kapalı"
        val available = qualities()
        val q = available.firstOrNull { it.first == quality }?.first ?: available.firstOrNull()?.first ?: "1080p"
        val rates = frameRates(q)
        val rate = if (fps in rates) fps else 30
        names.add("Video çözünürlüğü: $q"); actions.add {
            val list = available.map { it.first }
            if (list.isNotEmpty()) quality = list[(list.indexOf(q) + 1) % list.size]
        }
        names.add("Kare hızı: $rate fps  (desteklenen: ${rates.joinToString()})"); actions.add {
            fps = rates[(rates.indexOf(rate) + 1) % rates.size]
        }
        names.add("Izgara: ${onOff(flag("grid"))}"); actions.add { toggle("grid") }
        names.add("Ön kamera aynalı kayıt: ${onOff(flag("mirror", true))}"); actions.add { toggle("mirror", true) }
        if (stabilizationSupported()) {
            names.add("Video sabitleme: ${onOff(flag("stab", true))}"); actions.add { toggle("stab", true) }
        }
        if (extensionOk(ExtensionMode.NIGHT)) {
            names.add("Gece modu: ${onOff(flag("night"))}"); actions.add { toggle("night") }
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Ayarlar")
            .setItems(names.toTypedArray()) { _, i -> actions[i](); bind(); showSettings() }
            .setPositiveButton("Tamam", null)
            .show()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event.repeatCount == 0) onShutter()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}

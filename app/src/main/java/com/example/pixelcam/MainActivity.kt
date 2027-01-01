package com.example.pixelcam

import android.Manifest.permission.CAMERA
import android.Manifest.permission.RECORD_AUDIO
import android.animation.ValueAnimator
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.MediaStore
import android.util.Range
import android.view.*
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CameraCharacteristics
import android.view.animation.AccelerateDecelerateInterpolator
import androidx.camera.camera2.interop.Camera2CameraInfo
import android.net.Uri
import android.util.Size
import androidx.camera.camera2.interop.Camera2Interop
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.*
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.*
import androidx.camera.view.PreviewView

class MainActivity : ComponentActivity() {
    private lateinit var preview: PreviewView
    private lateinit var provider: ProcessCameraProvider
    private var extensions: ExtensionsManager? = null
    private var camera: Camera? = null
    private var photo: ImageCapture? = null
    private var video: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var zoomAnim: ValueAnimator? = null

    private var isVideo = false
    private var front = false
    private var uhd = true
    private var fps = 60
    private var stable = false
    private var flash = ImageCapture.FLASH_MODE_OFF

    private var nightAuto = true
    private lateinit var dial: ZoomDial
    private lateinit var freeze: ImageView
    private val hideDial = Runnable { dial.visibility = View.GONE }
    private val accent = Color.rgb(168, 199, 250)
    private var wide = false
    private var plainMin = 1f
    private var dark = false
    private lateinit var thumb: ImageView
    private var lastUri: Uri? = null
    private val light = object : SensorEventListener {
        override fun onAccuracyChanged(s: Sensor?, a: Int) {}
        override fun onSensorChanged(e: SensorEvent) {
            val lux = e.values[0]
            val now = if (lux < 10) true else if (lux > 30) false else dark
            if (now != dark) { dark = now; if (!isVideo && nightAuto) bind() }
        }
    }
    private val zoomSteps = listOf(0.6f, 1f, 1.5f, 2f, 5f)
    // Photos: ultrawide below 1x, main lens from 1x to 1.9x
    private fun zoomLimits(z: ZoomState) =
        if (isVideo) z.minZoomRatio to z.maxZoomRatio
        else z.minZoomRatio to minOf(1.9f, z.maxZoomRatio)
    private lateinit var status: TextView
    private lateinit var shutter: View
    private val chips = mutableMapOf<String, TextView>()
    private val yellow = Color.rgb(255, 214, 10)

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun round(color: Int, r: Int, stroke: Int = 0) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(r).toFloat()
        if (stroke > 0) setStroke(dp(stroke), Color.WHITE)
    }
    private fun chip(key: String, text: String, onTap: () -> Unit) = TextView(this).apply {
        this.text = text; textSize = 13f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
        setPadding(dp(14), dp(8), dp(14), dp(8)); background = round(Color.argb(150, 44, 44, 46), 20)
        setOnClickListener { if (recording == null || key.startsWith("z")) onTap() }
        chips[key] = this
    }
    private fun row(vararg v: View) = LinearLayout(this).apply {
        gravity = Gravity.CENTER
        v.forEach { addView(it, LinearLayout.LayoutParams(-2, -2).apply { setMargins(dp(6), dp(6), dp(6), dp(6)) }) }
    }

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (granted(CAMERA)) start() else status.text = "Allow camera access in Settings"
    }
    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Highest display refresh rate (ProMotion-style UI)
        @Suppress("DEPRECATION")
        window.attributes = window.attributes.apply {
            preferredRefreshRate = windowManager.defaultDisplay.supportedModes.maxOf { it.refreshRate }
        }
        preview = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FIT_CENTER }
        status = TextView(this).apply { setTextColor(yellow); gravity = Gravity.CENTER; textSize = 13f }
        shutter = View(this).apply { setOnClickListener { if (isVideo) record() else capture() } }

        val top = row(
            chip("flash", "Flash Off") { toggleFlash() },
            chip("night", "Night Auto") { nightAuto = !nightAuto; bind() },
            chip("res", "4K") { uhd = !uhd; bind() },
            chip("fps", "60") { fps = if (fps == 60) 30 else 60; bind() },
            chip("stab", "Ultra Stable") { stable = !stable; bind() })
        val zooms = row(*zoomSteps.map { z -> chip("z$z", "$z".removeSuffix(".0")) { zoomTo(z) } }.toTypedArray())
        zoomSteps.forEach { chips["z$it"]?.apply { minWidth = dp(40); minHeight = dp(40); setPadding(0, 0, 0, 0) } }
        freeze = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; visibility = View.GONE }
        dial = ZoomDial(this).apply {
            visibility = View.GONE
            onZoom = { setZoom(it); showDial() }
        }
        preview.previewStreamState.observe(this) {
            if (it == PreviewView.StreamState.STREAMING)
                freeze.animate().alpha(0f).setDuration(220).withEndAction { freeze.visibility = View.GONE }.start()
        }
        val stage = FrameLayout(this).apply {
            addView(preview, FrameLayout.LayoutParams(-1, -1))
            addView(freeze, FrameLayout.LayoutParams(-1, -1))
            addView(dial, FrameLayout.LayoutParams(-1, dp(200), Gravity.BOTTOM))
            addView(zooms, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        }
        val flip = chip("flip", "⟲") { front = !front; wide = false; bind() }.apply { textSize = 24f; setPadding(0, 0, 0, 0) }
        thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = round(Color.rgb(44, 44, 46), 30)
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, o: android.graphics.Outline) = o.setOval(0, 0, v.width, v.height)
            }
            clipToOutline = true
            setOnClickListener {
                lastUri?.let {
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW)
                        .setDataAndType(it, contentResolver.getType(it))
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
                }
            }
        }
        // Pixel order: flip left, shutter centre, last shot right, mode switch underneath
        val controls = FrameLayout(this).apply {
            addView(flip, FrameLayout.LayoutParams(dp(60), dp(60), Gravity.START or Gravity.CENTER_VERTICAL).apply { marginStart = dp(36) })
            addView(shutter, FrameLayout.LayoutParams(dp(80), dp(80), Gravity.CENTER))
            addView(thumb, FrameLayout.LayoutParams(dp(60), dp(60), Gravity.END or Gravity.CENTER_VERTICAL).apply { marginEnd = dp(36) })
        }
        val modes = row(
            chip("video", "Video") { isVideo = true; bind() },
            chip("photo", "Photo") { isVideo = false; bind() }).apply { background = round(Color.rgb(31, 31, 31), 32) }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.BLACK); fitsSystemWindows = true
            gravity = Gravity.CENTER_HORIZONTAL
            addView(top); addView(status)
            addView(stage, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(controls, LinearLayout.LayoutParams(-1, dp(112)))
            addView(modes, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(12) })
        })
        gestures()
        getPreferences(MODE_PRIVATE).getString("last", null)?.let { showThumb(Uri.parse(it)) }
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o < 0) return
                val r = when (o) { in 45..134 -> Surface.ROTATION_270; in 135..224 -> Surface.ROTATION_180
                    in 225..314 -> Surface.ROTATION_90; else -> Surface.ROTATION_0 }
                photo?.targetRotation = r
                if (recording == null) video?.targetRotation = r
            }
        }.enable()
        permissions.launch(arrayOf(CAMERA, RECORD_AUDIO))
    }

    private fun start() {
        val f = ProcessCameraProvider.getInstance(this)
        f.addListener({
            provider = f.get()
            val e = ExtensionsManager.getInstanceAsync(this, provider)
            e.addListener({ extensions = runCatching { e.get() }.getOrNull(); bind() }, mainExecutor)
        }, mainExecutor)
    }

    private fun bind() {
        if (!::provider.isInitialized) return
        zoomAnim?.cancel()
        // Hold the last frame while the camera restarts, then cross-fade
        preview.bitmap?.let { freeze.setImageBitmap(it); freeze.alpha = 1f; freeze.visibility = View.VISIBLE }
        camera?.cameraInfo?.zoomState?.removeObservers(this)
        provider.unbindAll(); photo = null; video = null
        var selector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        var note = ""
        plainMin = runCatching { provider.getCameraInfo(selector).zoomState.value?.minZoomRatio }.getOrNull() ?: 1f
        try {
            val info = provider.getCameraInfo(selector)
            val p = Preview.Builder()
            if (isVideo) {
                // Higher bitrate for clean 4K30
                val quality = if (uhd) Quality.UHD else Quality.FHD
                val builder = Recorder.Builder().setQualitySelector(
                    QualitySelector.from(quality, FallbackStrategy.higherQualityOrLowerThan(quality)))
                if (uhd && fps == 30) builder.setTargetVideoEncodingBitRate(55_000_000)
                val recorder = builder.build()
                val v = VideoCapture.Builder(recorder)
                val has60 = info.supportedFrameRateRanges.any { it.upper >= 60 }
                val rate = if (fps == 60 && has60) 60 else 30
                v.setTargetFrameRate(Range(rate, rate))
                val canStab = Recorder.getVideoCapabilities(info).isStabilizationSupported
                val canPreviewStab = Preview.getPreviewCapabilities(info).isStabilizationSupported
                val steady = stable || (uhd && rate == 30)
                if (steady && canPreviewStab) p.setPreviewStabilizationEnabled(true)
                else if (steady && canStab) v.setVideoStabilizationEnabled(true)
                note = "Requested ${if (uhd) "4K" else "1080p"} $rate fps" +
                    if (steady) (if (canStab || canPreviewStab) " · stabilised" else " · no stabilisation") else ""
                video = v.build()
                val pv = p.build().also { it.surfaceProvider = preview.surfaceProvider }
                camera = provider.bindToLifecycle(this, selector, pv, video)
            } else {
                // Use the phone maker's computational photography when exposed
                val night = nightAuto && dark
                val wanted = if (night) listOf(ExtensionMode.NIGHT, ExtensionMode.AUTO, ExtensionMode.HDR)
                    else listOf(ExtensionMode.AUTO, ExtensionMode.HDR)
                val mode = wanted
                    .firstOrNull { extensions?.isExtensionAvailable(selector, it) == true }
                if (mode != null) selector = extensions!!.getExtensionEnabledCameraSelector(selector, mode)
                note = when {
                    mode == ExtensionMode.NIGHT -> "Night mode · hold still"
                    night -> "Low light · hold still"
                    mode != null -> "HDR processing on"
                    else -> "Max quality"
                }
                val still = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .setJpegQuality(98).setFlashMode(flash)
                // Without a vendor night mode, allow longer exposures in the dark
                if (night && mode != ExtensionMode.NIGHT) {
                    info.supportedFrameRateRanges.filter { it.upper == 30 }.minByOrNull { it.lower }?.let {
                        Camera2Interop.Extender(p).setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
                    }
                    Camera2Interop.Extender(still).setCaptureRequestOption(
                        CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
                }
                photo = still.build()
                // 60 fps viewfinder in good light, where the camera allows it
                if (!night) info.supportedFrameRateRanges.filter { it.upper == 60 }.maxByOrNull { it.lower }?.let {
                    Camera2Interop.Extender(p).setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
                }
                val pv = p.build().also { it.surfaceProvider = preview.surfaceProvider }
                camera = provider.bindToLifecycle(this, selector, pv, photo)
                // Drop a vendor mode that would block the ultrawide (night mode stays until 0.6x is picked)
                val lost = (camera?.cameraInfo?.zoomState?.value?.minZoomRatio ?: 1f) > plainMin + 0.05f
                if (mode != null && lost && (mode != ExtensionMode.NIGHT || wide)) {
                    provider.unbindAll()
                    val base = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                    val plainPreview = Preview.Builder()
                    val plain = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                        .setJpegQuality(98).setFlashMode(flash)
                    tune(Camera2Interop.Extender(plain), info)
                    tune(Camera2Interop.Extender(plainPreview), info)
                    photo = plain.build()
                    val view = plainPreview.build().also { it.surfaceProvider = preview.surfaceProvider }
                    camera = provider.bindToLifecycle(this, base, view, photo)
                    note = if (night) "Low light · hold still" else "High quality"
                }
            }
        } catch (e: Exception) { note = "This mode isn't supported. Try 1080p, 30 fps or stability off" }
        status.text = note
        camera?.cameraInfo?.zoomState?.observe(this) { showZoom(it) }
        refresh()
    }

    // High quality noise, detail, tone and lens-distortion processing, where supported
    private fun <T> tune(x: Camera2Interop.Extender<T>, info: CameraInfo) {
        val c = Camera2CameraInfo.from(info)
        fun set(key: CaptureRequest.Key<Int>, modes: CameraCharacteristics.Key<IntArray>) {
            if (c.getCameraCharacteristic(modes)?.contains(2) == true) x.setCaptureRequestOption(key, 2)
        }
        set(CaptureRequest.NOISE_REDUCTION_MODE, CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
        set(CaptureRequest.EDGE_MODE, CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
        set(CaptureRequest.TONEMAP_MODE, CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)
        set(CaptureRequest.DISTORTION_CORRECTION_MODE, CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES)
    }

    private fun refresh() {
        select("photo", !isVideo); select("video", isVideo)
        chips["night"]?.text = if (nightAuto) "Night Auto" else "Night Off"
        chips["night"]?.visibility = if (isVideo) View.GONE else View.VISIBLE
        chips["res"]?.text = if (uhd) "4K" else "HD"
        chips["fps"]?.text = "$fps"
        select("stab", stable)
        listOf("res", "fps", "stab").forEach { chips[it]?.visibility = if (isVideo) View.VISIBLE else View.GONE }
        val z = camera?.cameraInfo?.zoomState?.value
        zoomSteps.forEach {
            val l = z?.let(::zoomLimits)
            chips["z$it"]?.visibility = if (l != null && (if (it < 1f) plainMin < 0.95f else it <= l.second)) View.VISIBLE else View.GONE
        }
        val core = round(if (isVideo) Color.rgb(234, 67, 53) else Color.WHITE, if (recording != null) 8 else 40)
        val inset = dp(if (recording != null) 24 else 8)
        shutter.background = android.graphics.drawable.LayerDrawable(
            arrayOf(round(Color.TRANSPARENT, 40, 4), core)).apply { setLayerInset(1, inset, inset, inset, inset) }
    }

    private fun select(key: String, on: Boolean) {
        chips[key]?.setTextColor(if (on) Color.rgb(6, 46, 111) else Color.WHITE)
        chips[key]?.background = round(if (on) accent else Color.argb(150, 44, 44, 46), 24)
    }

    private fun showZoom(z: ZoomState) {
        val (lo, hi) = zoomLimits(z)
        dial.update(z.zoomRatio, if (isVideo) lo else minOf(lo, plainMin), hi)
        val active = zoomSteps.lastOrNull { z.zoomRatio >= it - 0.05f } ?: zoomSteps.first()
        zoomSteps.forEach { select("z$it", it == active) }
    }

    private fun showDial() {
        dial.visibility = View.VISIBLE
        dial.removeCallbacks(hideDial); dial.postDelayed(hideDial, 2500)
    }

    // Shared by pinch and dial
    private fun setZoom(ratio: Float) {
        zoomAnim?.cancel()
        var z = camera?.cameraInfo?.zoomState?.value ?: return
        if (!isVideo && ratio < 1f && z.minZoomRatio > plainMin + 0.05f) {
            wide = true; bind()
            z = camera?.cameraInfo?.zoomState?.value ?: return
        }
        val (lo, hi) = zoomLimits(z)
        camera?.cameraControl?.setZoomRatio(ratio.coerceIn(lo, maxOf(lo, hi)))
    }

    private fun zoomTo(target: Float) {
        val current = camera?.cameraInfo?.zoomState?.value ?: return
        if (!isVideo) {
            val needWide = target < 1f
            val blocked = needWide && current.minZoomRatio > plainMin + 0.05f
            if (blocked || (wide && !needWide)) { wide = needWide; bind() }
            else wide = needWide
        }
        val c = camera ?: return
        val z = c.cameraInfo.zoomState.value ?: return
        zoomAnim?.cancel()
        zoomAnim = ValueAnimator.ofFloat(kotlin.math.ln(z.zoomRatio),
            kotlin.math.ln(target.coerceIn(zoomLimits(z).first, zoomLimits(z).second))).apply {
            duration = 450
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { c.cameraControl.setZoomRatio(kotlin.math.exp(it.animatedValue as Float)) }
            start()
        }
    }

    private fun gestures() {
        val pinch = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val z = camera?.cameraInfo?.zoomState?.value ?: return true
                showDial()
                setZoom(z.zoomRatio * d.scaleFactor)
                return true
            }
        })
        preview.setOnTouchListener { _, e ->
            pinch.onTouchEvent(e)
            if (e.action == MotionEvent.ACTION_UP && e.eventTime - e.downTime < 200) {
                val point = preview.meteringPointFactory.createPoint(e.x, e.y)
                camera?.cameraControl?.startFocusAndMetering(FocusMeteringAction.Builder(point).build())
            }
            true
        }
    }

    private fun toggleFlash() {
        flash = if (flash == ImageCapture.FLASH_MODE_OFF) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF
        val on = flash == ImageCapture.FLASH_MODE_ON
        photo?.flashMode = flash
        if (isVideo) camera?.cameraControl?.enableTorch(on)
        chips["flash"]?.text = if (on) "Flash On" else "Flash Off"
    }

    private fun values(type: String, dir: String) = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, "PXL_${System.currentTimeMillis()}")
        put(MediaStore.MediaColumns.MIME_TYPE, type)
        put(MediaStore.MediaColumns.RELATIVE_PATH, "$dir/PixelCam")
    }

    private fun capture() {
        val options = ImageCapture.OutputFileOptions.Builder(contentResolver,
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values("image/jpeg", "DCIM")).build()
        status.text = "Hold still…"
        photo?.takePicture(options, mainExecutor, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(r: ImageCapture.OutputFileResults) { status.text = "Photo saved"; r.savedUri?.let(::showThumb) }
            override fun onError(e: ImageCaptureException) { status.text = "Capture failed: ${e.message}" }
        })
    }

    private fun record() {
        recording?.let { it.stop(); return }
        val v = video ?: return
        val options = MediaStoreOutputOptions.Builder(contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            .setContentValues(values("video/mp4", "DCIM")).build()
        var pending = v.output.prepareRecording(this, options)
        if (granted(RECORD_AUDIO)) pending = pending.withAudioEnabled()
        recording = pending.start(mainExecutor) { e ->
            if (e is VideoRecordEvent.Status) {
                val s = e.recordingStats.recordedDurationNanos / 1_000_000_000
                status.text = "● %02d:%02d".format(s / 60, s % 60)
            }
            if (e is VideoRecordEvent.Finalize) {
                recording = null
                if (!e.hasError()) showThumb(e.outputResults.outputUri)
                status.text = if (e.hasError()) "Recording error ${e.error}" else "Video saved"
                refresh()
            }
        }
        if (flash == ImageCapture.FLASH_MODE_ON) camera?.cameraControl?.enableTorch(true)
        refresh()
    }

    private fun showThumb(uri: Uri) {
        Thread {
            val bmp = runCatching { contentResolver.loadThumbnail(uri, Size(256, 256), null) }.getOrNull()
            runOnUiThread {
                if (bmp != null) {
                    lastUri = uri; thumb.setImageBitmap(bmp)
                    getPreferences(MODE_PRIVATE).edit().putString("last", uri.toString()).apply()
                }
            }
        }.start()
    }

    override fun onResume() {
        super.onResume()
        val sm = getSystemService(SensorManager::class.java)
        sm.getDefaultSensor(Sensor.TYPE_LIGHT)?.let { sm.registerListener(light, it, SensorManager.SENSOR_DELAY_NORMAL) }
    }

    override fun onPause() {
        getSystemService(SensorManager::class.java).unregisterListener(light)
        super.onPause()
    }

    override fun onStop() { recording?.stop(); super.onStop() }
}

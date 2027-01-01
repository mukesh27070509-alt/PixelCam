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
            chip("res", "4K") { uhd = !uhd; bind() },
            chip("fps", "60") { fps = if (fps == 60) 30 else 60; bind() },
            chip("stab", "Ultra Stable") { stable = !stable; bind() })
        val zooms = row(*listOf(0.6f, 1f, 2f, 5f).map { z -> chip("z$z", "${z}×") { zoomTo(z) } }.toTypedArray())
        val modes = row(
            chip("photo", "PHOTO") { isVideo = false; bind() },
            chip("video", "VIDEO") { isVideo = true; bind() })
        val controls = FrameLayout(this).apply {
            addView(shutter, FrameLayout.LayoutParams(dp(74), dp(74), Gravity.CENTER))
            addView(chip("flip", "⟲ Flip") { front = !front; bind() },
                FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.CENTER_VERTICAL).apply { marginEnd = dp(24) })
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.BLACK); fitsSystemWindows = true
            addView(top); addView(status)
            addView(preview, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(zooms); addView(modes); addView(controls, LinearLayout.LayoutParams(-1, dp(100)))
        })
        gestures()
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
        provider.unbindAll(); photo = null; video = null
        var selector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        var note = ""
        try {
            val info = provider.getCameraInfo(selector)
            val p = Preview.Builder()
            if (isVideo) {
                val quality = if (uhd) Quality.UHD else Quality.FHD
                val recorder = Recorder.Builder().setQualitySelector(
                    QualitySelector.from(quality, FallbackStrategy.higherQualityOrLowerThan(quality))).build()
                val v = VideoCapture.Builder(recorder)
                val has60 = info.supportedFrameRateRanges.any { it.upper >= 60 }
                val rate = if (fps == 60 && has60) 60 else 30
                v.setTargetFrameRate(Range(rate, rate))
                val canStab = Recorder.getVideoCapabilities(info).isStabilizationSupported
                val canPreviewStab = Preview.getPreviewCapabilities(info).isStabilizationSupported
                if (stable && canPreviewStab) p.setPreviewStabilizationEnabled(true)
                else if (stable && canStab) v.setVideoStabilizationEnabled(true)
                note = "Requested ${if (uhd) "4K" else "1080p"} $rate fps" +
                    if (stable) (if (canStab || canPreviewStab) " · stabilised" else " · no stabilisation") else ""
                video = v.build()
                val pv = p.build().also { it.surfaceProvider = preview.surfaceProvider }
                camera = provider.bindToLifecycle(this, selector, pv, video)
            } else {
                // Use the phone maker's computational photography when exposed
                val mode = listOf(ExtensionMode.AUTO, ExtensionMode.HDR)
                    .firstOrNull { extensions?.isExtensionAvailable(selector, it) == true }
                if (mode != null) selector = extensions!!.getExtensionEnabledCameraSelector(selector, mode)
                note = if (mode != null) "HDR processing on" else "Max quality"
                photo = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .setJpegQuality(98).setFlashMode(flash).build()
                val pv = p.build().also { it.surfaceProvider = preview.surfaceProvider }
                camera = provider.bindToLifecycle(this, selector, pv, photo)
            }
        } catch (e: Exception) { note = "This mode isn't supported. Try 1080p, 30 fps or stability off" }
        status.text = note
        refresh()
    }

    private fun refresh() {
        chips["photo"]?.setTextColor(if (isVideo) Color.WHITE else yellow)
        chips["video"]?.setTextColor(if (isVideo) yellow else Color.WHITE)
        chips["res"]?.text = if (uhd) "4K" else "HD"
        chips["fps"]?.text = "$fps"
        chips["stab"]?.setTextColor(if (stable) yellow else Color.WHITE)
        listOf("res", "fps", "stab").forEach { chips[it]?.visibility = if (isVideo) View.VISIBLE else View.GONE }
        val z = camera?.cameraInfo?.zoomState?.value
        listOf(0.6f, 1f, 2f, 5f).forEach {
            chips["z$it"]?.visibility = if (z != null && it >= z.minZoomRatio - 0.05f && it <= z.maxZoomRatio) View.VISIBLE else View.GONE
        }
        shutter.background = round(if (isVideo) Color.rgb(255, 59, 48) else Color.WHITE, if (recording != null) 14 else 40, 4)
    }

    private fun zoomTo(target: Float) {
        val c = camera ?: return
        val z = c.cameraInfo.zoomState.value ?: return
        zoomAnim?.cancel()
        zoomAnim = ValueAnimator.ofFloat(z.zoomRatio, target.coerceIn(z.minZoomRatio, z.maxZoomRatio)).apply {
            duration = 350
            addUpdateListener { c.cameraControl.setZoomRatio(it.animatedValue as Float) }
            start()
        }
    }

    private fun gestures() {
        val pinch = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val z = camera?.cameraInfo?.zoomState?.value ?: return true
                zoomAnim?.cancel()
                camera?.cameraControl?.setZoomRatio((z.zoomRatio * d.scaleFactor).coerceIn(z.minZoomRatio, z.maxZoomRatio))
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
            override fun onImageSaved(r: ImageCapture.OutputFileResults) { status.text = "Photo saved" }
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
                status.text = if (e.hasError()) "Recording error ${e.error}" else "Video saved"
                refresh()
            }
        }
        if (flash == ImageCapture.FLASH_MODE_ON) camera?.cameraControl?.enableTorch(true)
        refresh()
    }

    override fun onStop() { recording?.stop(); super.onStop() }
}

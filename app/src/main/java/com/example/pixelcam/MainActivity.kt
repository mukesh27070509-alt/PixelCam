package com.example.pixelcam

import android.Manifest.permission.CAMERA
import android.Manifest.permission.RECORD_AUDIO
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
import android.graphics.ImageFormat
import androidx.dynamicanimation.animation.*
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.core.resolutionselector.*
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
    private var zoomAnim: SpringAnimation? = null
    private lateinit var panel: LinearLayout
    private lateinit var slider: SeekBar
    private var editing = ""
    private var manualFocus = false

    private var isVideo = false
    private var front = false
    private var uhd = true
    private var fps = 60
    private var stable = true
    private var hdr = 0 // 0 multi-frame, 1 phone maker's mode, 2 off
    private var busy = false
    private var aeLock = false
    private var distance: Float? = null
    private var ratio = 0
    private val ratios = listOf("4:3" to (3 to 4), "16:9" to (9 to 16), "1:1" to (1 to 1), "3:2" to (2 to 3), "20:9" to (9 to 20))
    private lateinit var ring: FocusRing
    private lateinit var menu: LinearLayout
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
            if (now != dark) { dark = now; if (recording == null && nightAuto && !manualFocus && !busy && !aeLock && editing.isEmpty()) bind() }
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
        setOnClickListener { if (!busy && (recording == null || key.startsWith("z") || key == "focus" || key == "ev")) onTap() }
        springPress(this)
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
        shutter = View(this).apply { setOnClickListener { if (busy) Unit else if (isVideo) record() else capture() } }

        val top = row(
            chip("flash", "Flash Off") { toggleFlash() },
            chip("night", "Night Auto") { nightAuto = !nightAuto; bind() },
            chip("res", "4K") { uhd = !uhd; bind() },
            chip("fps", "60") { fps = if (fps == 60) 30 else 60; bind() },
            chip("stab", "Stabilise") { stable = !stable; bind() },
            chip("hdr", "HDR+") { hdr = (hdr + 1) % 3; bind() })
        val manual = row(
            chip("focus", "Focus Auto") { openPanel("focus") },
            chip("ev", "Exposure Auto") { openPanel("ev") },
            chip("ratio", "4:3 ▾") { toggleMenu() })
        menu = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; visibility = View.GONE
            setPadding(dp(8), dp(8), dp(8), dp(8)); background = round(Color.argb(230, 31, 31, 31), 24)
            ratios.forEachIndexed { i, item ->
                addView(chip("r$i", item.first) { ratio = i; visibility = View.GONE; bind() })
            }
        }
        ring = FocusRing(this).apply {
            visibility = View.GONE
            onExposure = { level ->
                camera?.cameraInfo?.exposureState?.exposureCompensationRange?.let {
                    camera?.cameraControl?.setExposureCompensationIndex(
                        Math.round(it.lower + level * (it.upper - it.lower)))
                }
            }
        }
        slider = SeekBar(this).apply {
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, v: Int, user: Boolean) { if (user) adjust(v) }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }
        panel = LinearLayout(this).apply {
            visibility = View.GONE; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4)); background = round(Color.argb(160, 0, 0, 0), 24)
            addView(slider, LinearLayout.LayoutParams(0, dp(48), 1f))
            addView(chip("auto", "Auto") { if (editing == "focus") autoFocus() else autoExposure() })
        }
        springPress(shutter)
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
            addView(ring, FrameLayout.LayoutParams(-1, -1))
            addView(dial, FrameLayout.LayoutParams(-1, dp(200), Gravity.BOTTOM))
            addView(panel, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
                bottomMargin = dp(64); marginStart = dp(16); marginEnd = dp(16) })
            addView(zooms, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
            addView(menu, FrameLayout.LayoutParams(dp(110), -2, Gravity.TOP or Gravity.END))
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
            addView(top); addView(manual); addView(status)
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
                val builder = Recorder.Builder()
                    .setAspectRatio(if (ratio == 1 || ratio == 4) AspectRatio.RATIO_16_9 else AspectRatio.RATIO_4_3).setQualitySelector(
                    QualitySelector.from(quality, FallbackStrategy.higherQualityOrLowerThan(quality)))
                // Extra bitrate stops noise turning into blocks
                if (nightAuto && dark) builder.setTargetVideoEncodingBitRate(if (uhd) 60_000_000 else 24_000_000)
                else if (uhd && fps == 30) builder.setTargetVideoEncodingBitRate(55_000_000)
                val recorder = builder.build()
                val v = VideoCapture.Builder(recorder)
                val has60 = info.supportedFrameRateRanges.any { it.upper >= 60 }
                // In the dark: 30 fps at most, and let exposure lengthen down to about 24 fps
                val lowLight = nightAuto && dark
                val rate = if (fps == 60 && has60 && !lowLight) 60 else 30
                val slow = info.supportedFrameRateRanges
                    .filter { it.upper == 30 && it.lower in 15..24 }.maxByOrNull { it.lower }
                v.setTargetFrameRate(if (lowLight && slow != null) slow else Range(rate, rate))
                if (lowLight) {
                    tune(Camera2Interop.Extender(v), info)
                    tune(Camera2Interop.Extender(p), info)
                }
                val canStab = Recorder.getVideoCapabilities(info).isStabilizationSupported
                val canPreviewStab = Preview.getPreviewCapabilities(info).isStabilizationSupported
                // Stabilise the viewfinder too, so it matches the saved clip
                val steady = stable
                if (steady && canPreviewStab) p.setPreviewStabilizationEnabled(true)
                else if (steady && canStab) v.setVideoStabilizationEnabled(true)
                note = "Requested ${if (uhd) "4K" else "1080p"} $rate fps" +
                    if (steady) (if (canStab || canPreviewStab) " · stabilised" else " · no stabilisation") else ""
                if (lowLight) note = "Low-light video · " + note
                video = v.build()
                val pv = p.build().also { it.surfaceProvider = preview.surfaceProvider }
                camera = bindGroup(selector, pv, video!!)
            } else {
                // Use the phone maker's computational photography when exposed
                val night = nightAuto && dark
                val wanted = if (night) listOf(ExtensionMode.NIGHT, ExtensionMode.AUTO, ExtensionMode.HDR)
                    else listOf(ExtensionMode.AUTO, ExtensionMode.HDR)
                val mode = (if (hdr == 1) wanted else emptyList())
                    .firstOrNull { extensions?.isExtensionAvailable(selector, it) == true }
                if (mode != null) selector = extensions!!.getExtensionEnabledCameraSelector(selector, mode)
                note = when {
                    mode == ExtensionMode.NIGHT -> "Night mode · hold still"
                    night -> "Low light · hold still"
                    mode != null -> "Phone HDR mode"
                    hdr == 0 -> "HDR+ multi-frame"
                    else -> "Max quality"
                }
                val still = stillBuilder()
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
                camera = bindGroup(selector, pv, photo!!)
                // Drop a vendor mode that would block the ultrawide (night mode stays until 0.6x is picked)
                val lost = (camera?.cameraInfo?.zoomState?.value?.minZoomRatio ?: 1f) > plainMin + 0.05f
                // Also drop it if it would save a much smaller picture than the sensor offers
                val got = photo?.resolutionInfo?.resolution?.let { it.width.toLong() * it.height } ?: 0L
                val small = got > 0 && got < maxPixels(info) * 8 / 10
                if (mode != null && ((lost && (mode != ExtensionMode.NIGHT || wide)) ||
                        (small && mode != ExtensionMode.NIGHT))) {
                    provider.unbindAll()
                    val base = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                    val plainPreview = Preview.Builder()
                    val plain = stillBuilder()
                    tune(Camera2Interop.Extender(plain), info)
                    tune(Camera2Interop.Extender(plainPreview), info)
                    photo = plain.build()
                    val view = plainPreview.build().also { it.surfaceProvider = preview.surfaceProvider }
                    camera = bindGroup(base, view, photo!!)
                    note = if (night) "Low light · hold still" else "High quality"
                }
            }
        } catch (e: Exception) { note = "This mode isn't supported. Try 1080p, 30 fps or stability off" }
        status.text = note
        manualFocus = false; aeLock = false; distance = null; ring.visibility = View.GONE; menu.visibility = View.GONE
        editing = ""; panel.visibility = View.GONE
        chips["focus"]?.text = "Focus Auto"; chips["ev"]?.text = "Exposure Auto"
        camera?.cameraInfo?.zoomState?.observe(this) { showZoom(it) }
        applyOptions()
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
        chips["night"]?.visibility = View.VISIBLE
        chips["res"]?.text = if (uhd) "4K" else "HD"
        chips["fps"]?.text = "$fps"
        select("stab", stable)
        chips["hdr"]?.text = listOf("HDR+", "HDR Phone", "HDR Off")[hdr]
        chips["hdr"]?.visibility = if (isVideo) View.GONE else View.VISIBLE
        chips["ratio"]?.text = "${ratios[ratio].first} ▾"
        ratios.indices.forEach { select("r$it", it == ratio) }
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
        if (dial.visibility != View.VISIBLE) {
            dial.visibility = View.VISIBLE; dial.scaleX = 0.8f; dial.scaleY = 0.8f
            dial.pivotX = dial.width / 2f; dial.pivotY = dp(200).toFloat()
            spring(dial, DynamicAnimation.SCALE_X, 1f); spring(dial, DynamicAnimation.SCALE_Y, 1f)
        }
        panel.visibility = View.GONE; editing = ""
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
        // Spring on log(zoom) x1000, so each step feels even
        val goal = kotlin.math.ln(target.coerceIn(zoomLimits(z).first, zoomLimits(z).second)) * 1000f
        val holder = FloatValueHolder(kotlin.math.ln(z.zoomRatio) * 1000f)
        zoomAnim = SpringAnimation(holder).apply {
            setSpring(SpringForce(goal).setStiffness(220f).setDampingRatio(SpringForce.DAMPING_RATIO_NO_BOUNCY))
            addUpdateListener { _, value, _ -> c.cameraControl.setZoomRatio(kotlin.math.exp(value / 1000f)) }
            start()
        }
    }

    private fun stillBuilder() = ImageCapture.Builder()
        .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
        .setJpegQuality(100).setFlashMode(flash)
        .setResolutionSelector(ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
            .setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
            .build())

    private fun maxPixels(info: CameraInfo) = Camera2CameraInfo.from(info)
        .getCameraCharacteristic(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        ?.getOutputSizes(ImageFormat.JPEG)?.maxOfOrNull { it.width.toLong() * it.height } ?: 0L

    private fun spring(v: View, property: DynamicAnimation.ViewProperty, to: Float) {
        SpringAnimation(v, property, to).apply {
            spring.setStiffness(500f).setDampingRatio(SpringForce.DAMPING_RATIO_MEDIUM_BOUNCY)
            start()
        }
    }

    private fun springPress(v: View) = v.setOnTouchListener { view, e ->
        val scale = when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> 0.88f
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> 1f
            else -> null
        }
        if (scale != null) { spring(view, DynamicAnimation.SCALE_X, scale); spring(view, DynamicAnimation.SCALE_Y, scale) }
        false
    }

    // Focus distance in dioptres (0 = infinity) or exposure compensation
    private fun openPanel(which: String) {
        val c = camera ?: return
        if (editing == which && panel.visibility == View.VISIBLE) { panel.visibility = View.GONE; editing = ""; return }
        if (which == "focus") {
            if (nearest(c) <= 0f) { status.text = "Manual focus isn't available on this camera"; return }
            slider.max = 1000
        } else {
            val range = c.cameraInfo.exposureState.exposureCompensationRange
            if (range.lower == range.upper) { status.text = "Exposure control isn't available"; return }
            slider.max = range.upper - range.lower
            slider.progress = c.cameraInfo.exposureState.exposureCompensationIndex - range.lower
        }
        editing = which
        panel.visibility = View.VISIBLE; panel.translationY = dp(40).toFloat()
        spring(panel, DynamicAnimation.TRANSLATION_Y, 0f)
    }

    private fun nearest(c: Camera) = Camera2CameraInfo.from(c.cameraInfo)
        .getCameraCharacteristic(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f

    private fun adjust(v: Int) {
        val c = camera ?: return
        if (editing == "focus") {
            manualFocus = true
            distance = nearest(c) * v / 1000f
            applyOptions()
            chips["focus"]?.text = "Focus Manual"
        } else {
            val state = c.cameraInfo.exposureState
            val index = state.exposureCompensationRange.lower + v
            c.cameraControl.setExposureCompensationIndex(index)
            chips["ev"]?.text = "EV %+.1f".format(index * state.exposureCompensationStep.toFloat())
        }
    }

    private fun autoFocus() {
        val c = camera ?: return
        manualFocus = false
        distance = null; aeLock = false; applyOptions()
        c.cameraControl.cancelFocusAndMetering()
        chips["focus"]?.text = "Focus Auto"
    }

    private fun autoExposure() {
        val c = camera ?: return
        c.cameraControl.setExposureCompensationIndex(0)
        slider.progress = -c.cameraInfo.exposureState.exposureCompensationRange.lower
        chips["ev"]?.text = "Exposure Auto"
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
            if (e.action == MotionEvent.ACTION_UP && !pinch.isInProgress && dial.visibility != View.VISIBLE && (e.eventTime - e.downTime < 200 || e.eventTime - e.downTime > 500)) {
                val point = preview.meteringPointFactory.createPoint(e.x, e.y)
                focusAt(point, e.x, e.y, e.eventTime - e.downTime > 500)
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

    private fun bindGroup(selector: CameraSelector, view: Preview, use: UseCase): Camera {
        val (w, h) = ratios[ratio].second
        val port = ViewPort.Builder(android.util.Rational(w, h), Surface.ROTATION_0).build()
        return provider.bindToLifecycle(this, selector,
            UseCaseGroup.Builder().addUseCase(view).addUseCase(use).setViewPort(port).build())
    }

    private fun applyOptions() {
        val c = camera ?: return
        val o = CaptureRequestOptions.Builder()
            .setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, aeLock)
            .setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, if (stable) 1 else 0)
        distance?.let {
            o.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            o.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, it)
        }
        Camera2CameraControl.from(c.cameraControl).setCaptureRequestOptions(o.build())
    }

    private fun focusAt(point: MeteringPoint, x: Float, y: Float, lock: Boolean) {
        val c = camera ?: return
        menu.visibility = View.GONE
        autoFocus()
        val action = FocusMeteringAction.Builder(point)
        if (lock) action.disableAutoCancel()
        c.cameraControl.startFocusAndMetering(action.build()).addListener({
            if (lock && camera === c) { aeLock = true; applyOptions() }
        }, mainExecutor)
        val state = c.cameraInfo.exposureState
        val range = state.exposureCompensationRange
        val level = if (range.upper == range.lower) 0.5f
            else (state.exposureCompensationIndex - range.lower).toFloat() / (range.upper - range.lower)
        ring.show(x, y, lock, level)
    }

    private fun toggleMenu() {
        if (menu.visibility == View.VISIBLE) { menu.visibility = View.GONE; return }
        menu.visibility = View.VISIBLE
        menu.pivotX = dp(110).toFloat(); menu.pivotY = 0f
        menu.scaleX = 1.25f; menu.scaleY = 0.3f
        spring(menu, DynamicAnimation.SCALE_X, 1f); spring(menu, DynamicAnimation.SCALE_Y, 1f)
    }

    // Bracketed burst in daylight, six equal frames in the dark
    private fun burst() {
        val c = camera ?: return
        val use = photo ?: return
        val state = c.cameraInfo.exposureState
        val start = state.exposureCompensationIndex
        val range = state.exposureCompensationRange
        val step = state.exposureCompensationStep.toFloat()
        val stops = if (step > 0f) Math.round(1.5f / step) else 0
        val plan = if (dark) List(6) { start }
            else listOf(0, -stops, stops, 0).map { (start + it).coerceIn(range.lower, range.upper) }
        val frames = mutableListOf<Frame>()
        busy = true
        fun finish(message: String) {
            busy = false; status.text = message
            if (range.lower != range.upper) c.cameraControl.setExposureCompensationIndex(start)
        }
        fun next(i: Int) {
            if (i == plan.size) { finish("Processing… keep the app open"); process(frames); return }
            status.text = "Hold still · ${i + 1}/${plan.size}"
            if (range.lower != range.upper) c.cameraControl.setExposureCompensationIndex(plan[i])
            preview.postDelayed({
                use.takePicture(mainExecutor, object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        val buffer = image.planes[0].buffer
                        val bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
                        frames.add(Frame(bytes, android.graphics.Rect(image.cropRect), image.imageInfo.rotationDegrees))
                        image.close(); next(i + 1)
                    }
                    override fun onError(e: ImageCaptureException) = finish("Capture failed: ${e.message}")
                })
            }, 350)
        }
        next(0)
    }

    private fun process(frames: List<Frame>) {
        busy = true
        val entry = values("image/jpeg", "DCIM")
        Thread {
            var saved: Uri? = null
            var size = ""
            try {
                val bitmap = Hdr.merge(frames)
                size = " · %.1f MP".format(bitmap.width * bitmap.height / 1e6)
                saved = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, entry)
                contentResolver.openOutputStream(saved!!)!!.use {
                    check(bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 100, it))
                }
                bitmap.recycle()
            } catch (e: Throwable) {
                saved?.let { contentResolver.delete(it, null, null) }; saved = null
            }
            runOnUiThread {
                busy = false
                status.text = if (saved != null) "Photo saved$size" else "Merge failed. Switch HDR to Off and retry"
                saved?.let(::showThumb)
            }
        }.start()
    }

    private fun capture() {
        if (hdr == 0 && flash == ImageCapture.FLASH_MODE_OFF) { burst(); return }
        val options = ImageCapture.OutputFileOptions.Builder(contentResolver,
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values("image/jpeg", "DCIM")).build()
        status.text = "Hold still…"
        photo?.takePicture(options, mainExecutor, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(r: ImageCapture.OutputFileResults) { val size = photo?.resolutionInfo?.resolution
                status.text = "Photo saved" + (size?.let { " · %.1f MP".format(it.width * it.height / 1e6) } ?: "")
                r.savedUri?.let(::showThumb) }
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

package com.example.doubleexposure

import android.Manifest
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.media.ExifInterface
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class Mode { DOUBLE, COLOR }

data class Params(
    val mode: Mode = Mode.DOUBLE,

    // Double exposure: RGB-distance key on the base image
    val key: Int = Color.WHITE,
    val tol: Float = 0.25f,
    val soft: Float = 0.15f,
    val opacity: Float = 1f,
    val fillMatching: Boolean = false,
    val blend: Int = 0,                // 0 normal, 1 screen, 2 multiply
    val liveIsBase: Boolean = false,

    // Color pick: hue/saturation based, so skin tones are not mistaken for red
    val pick: Int = Color.RED,
    val hueTol: Float = 0.15f,
    val strict: Float = 0.7f,
    val csoft: Float = 0.3f,

    // optional colour grade (set by presets); Look() = no change
    val look: Look = Look(),
    val lookStrength: Float = 1f
)

/** full = high-res base used when saving, prev = screen-sized copy used for the live preview. */
class Still(val full: Bitmap, val prev: Bitmap)

/** Pre-computed values for the color-pick matcher (one per frame). */
internal class ColorKey(pr: Params) {
    private val hsv = FloatArray(3).also { Color.colorToHSV(pr.pick, it) }
    val ph = hsv[0]
    val ps = hsv[1]
    val pv = hsv[2]
    val neutral = ps < 0.15f                       // white / gray / black: hue is meaningless
    val hueTol = 6f + pr.hueTol * 54f              // degrees
    val edge = 4f + pr.csoft * 40f                 // degrees of feathering
    val satMin = max(0.18f, pr.strict * ps)
    val vMin = max(0.12f, pv * 0.35f)
    val kr = Color.red(pr.pick)
    val kg = Color.green(pr.pick)
    val kb = Color.blue(pr.pick)
    val dTol = pr.hueTol * 0.6f
    val dEdge = 0.02f + pr.csoft * 0.3f
}

class MainActivity : AppCompatActivity() {

    companion object {
        const val PREVIEW_W = 1280      // live processing size (raise for sharper preview, lower for speed)
        const val PREVIEW_H = 960
        const val PREVIEW_LONG = 1280
        const val MAX_SIDE = 4096       // longest side of the saved photo (about 12-16 MP, memory safe)
    }

    private lateinit var glView: LiveGlView
    private lateinit var grid: GridOverlay
    private lateinit var tabDouble: TextView
    private lateinit var tabColor: TextView
    private lateinit var chipText: TextView
    private lateinit var swatch: View
    private lateinit var panel: View
    private lateinit var groupDouble: View
    private lateinit var groupColor: View
    private lateinit var btnClear: View
    private lateinit var btnGrid: View
    private lateinit var blendGroup: RadioGroup
    private lateinit var presetPanel: View
    private lateinit var presetModeLabel: TextView
    private lateinit var presetRowMode: LinearLayout
    private lateinit var presetRowLook: LinearLayout
    private val picked = HashMap<PresetGroup, String>()

    @Volatile private var params = Params()
        set(v) {
            field = v
            if (::glView.isInitialized) {
                glView.params = v
                glView.requestRender()
            }
        }
    @Volatile private var still: Still? = null
    @Volatile private var pendingPick: FloatArray? = null
    @Volatile private var busy = false
    private var busySince = 0L
    private var lastBack = 0L

    private var lens = CameraSelector.LENS_FACING_BACK
    private var imageCapture: ImageCapture? = null

    private val exec = Executors.newSingleThreadExecutor()   // camera frames
    private val bg = Executors.newSingleThreadExecutor()     // capture + saving
    private val cores = max(2, Runtime.getRuntime().availableProcessors())
    private val pool = Executors.newFixedThreadPool(cores)   // pixel math
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    private val askCam = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) startCamera() else toast("Camera permission is needed")
    }

    private val pickImage = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@registerForActivityResult
        bg.execute {
            try {
                val bmp = ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { d, info, _ ->
                    d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val s = min(1f, MAX_SIDE.toFloat() / max(info.size.width, info.size.height))
                    d.setTargetSize(
                        max(1, (info.size.width * s).roundToInt()),
                        max(1, (info.size.height * s).roundToInt())
                    )
                }
                setStill(bmp)
            } catch (e: Throwable) {
                toast("Could not open image")
            }
        }
    }

    // ------------------------------------------------------------------ setup

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        glView = findViewById(R.id.view)
        grid = findViewById(R.id.grid)
        grid.rectProvider = { glView.imageRect() }
        tabDouble = findViewById(R.id.tabDouble)
        tabColor = findViewById(R.id.tabColor)
        chipText = findViewById(R.id.chipText)
        swatch = findViewById(R.id.swatch)
        panel = findViewById(R.id.panel)
        groupDouble = findViewById(R.id.groupDouble)
        groupColor = findViewById(R.id.groupColor)
        btnClear = findViewById(R.id.btnClear)
        btnGrid = findViewById(R.id.btnGrid)
        blendGroup = findViewById(R.id.blendGroup)
        presetPanel = findViewById(R.id.presetPanel)
        presetModeLabel = findViewById(R.id.presetModeLabel)
        presetRowMode = findViewById(R.id.presetRowMode)
        presetRowLook = findViewById(R.id.presetRowLook)
        seek(R.id.seekLook) { params = params.copy(lookStrength = it) }

        tabDouble.setOnClickListener { setMode(Mode.DOUBLE) }
        tabColor.setOnClickListener {
            setMode(Mode.COLOR)
            toast("Tap the color you want to keep")
        }

        findViewById<View>(R.id.btnGallery).setOnClickListener { closePanels(); pickImage.launch("image/*") }
        findViewById<View>(R.id.btnSnap).setOnClickListener { closePanels(); snap() }
        findViewById<View>(R.id.shutter).setOnClickListener { closePanels(); save() }
        findViewById<View>(R.id.btnFlip).setOnClickListener {
            closePanels()
            lens = if (lens == CameraSelector.LENS_FACING_BACK) CameraSelector.LENS_FACING_FRONT
            else CameraSelector.LENS_FACING_BACK
            startCamera()
        }
        btnClear.setOnClickListener {
            closePanels()
            still = null
            glView.setStill(null)
            btnClear.visibility = View.INVISIBLE
            grid.invalidate()
            toast("Base removed")
        }

        btnGrid.setOnClickListener {
            closePanels()
            grid.level = (grid.level + 1) % 3
            btnGrid.alpha = if (grid.level == 0) 0.55f else 1f
            grid.invalidate()
            toast(arrayOf("Grid off", "Grid 3×3", "Golden ratio")[grid.level])
        }
        findViewById<View>(R.id.btnPhotos).setOnClickListener {
            closePanels()
            startActivity(Intent(this, GalleryActivity::class.java))
        }
        findViewById<View>(R.id.btnSettings).setOnClickListener {
            val wasOpen = panel.visibility == View.VISIBLE
            closePanels()
            if (!wasOpen) panel.visibility = View.VISIBLE
        }
        findViewById<View>(R.id.btnPresets).setOnClickListener {
            val wasOpen = presetPanel.visibility == View.VISIBLE
            closePanels()
            if (!wasOpen) presetPanel.visibility = View.VISIBLE
        }

        // --- double exposure controls
        findViewById<View>(R.id.btnWhite).setOnClickListener { params = params.copy(key = Color.WHITE); updateChip() }
        findViewById<View>(R.id.btnBlack).setOnClickListener { params = params.copy(key = Color.BLACK); updateChip() }
        findViewById<View>(R.id.btnSwap).setOnClickListener {
            params = params.copy(liveIsBase = !params.liveIsBase)
            toast(if (params.liveIsBase) "Live camera is now the base" else "Still image is now the base")
        }
        seek(R.id.seekTol) { params = params.copy(tol = it) }
        seek(R.id.seekSoft) { params = params.copy(soft = it) }
        seek(R.id.seekOpacity) { params = params.copy(opacity = it) }
        findViewById<SwitchCompat>(R.id.swInvert).setOnCheckedChangeListener { _, c ->
            params = params.copy(fillMatching = c)
        }
        blendGroup.setOnCheckedChangeListener { _, id ->
            params = params.copy(
                blend = when (id) {
                    R.id.blendScreen -> 1
                    R.id.blendMultiply -> 2
                    else -> 0
                }
            )
        }

        // --- color pick controls
        seek(R.id.seekHue) { params = params.copy(hueTol = it) }
        seek(R.id.seekStrict) { params = params.copy(strict = it) }
        seek(R.id.seekCSoft) { params = params.copy(csoft = it) }

        findViewById<View>(R.id.btnReset).setOnClickListener {
            params = Params(mode = params.mode)
            picked.clear()
            buildPresetRow()
            syncUi()
            updateChip()
            toast("Settings reset")
        }

        // Tap (or drag) on the image to pick the color under the finger
        var swallow = false
        glView.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    swallow = panelsOpen()
                    if (swallow) closePanels() else pickAt(e.x, e.y)
                }
                MotionEvent.ACTION_MOVE -> if (!swallow) pickAt(e.x, e.y)
            }
            true
        }

        syncUi()
        setMode(Mode.DOUBLE)

        // press back twice to exit (first press closes the settings panel if it is open)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (panelsOpen()) {
                    closePanels()
                    return
                }
                val now = SystemClock.elapsedRealtime()
                if (now - lastBack < 2000) {
                    finish()
                } else {
                    lastBack = now
                    toast("Press back again to exit")
                }
            }
        })

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
            startCamera()
        else askCam.launch(Manifest.permission.CAMERA)
    }

    override fun onResume() {
        super.onResume()
        glView.onResume()
    }

    override fun onPause() {
        glView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        exec.shutdown(); bg.shutdown(); pool.shutdown()
    }

    // ------------------------------------------------------------------ UI helpers

    private fun setMode(m: Mode) {
        params = params.copy(mode = m)
        val dbl = m == Mode.DOUBLE
        tabDouble.setBackgroundResource(if (dbl) R.drawable.seg_on else 0)
        tabColor.setBackgroundResource(if (dbl) 0 else R.drawable.seg_on)
        tabDouble.setTextColor(if (dbl) Color.BLACK else Color.WHITE)
        tabColor.setTextColor(if (dbl) Color.WHITE else Color.BLACK)
        groupDouble.visibility = if (dbl) View.VISIBLE else View.GONE
        groupColor.visibility = if (dbl) View.GONE else View.VISIBLE
        buildPresetRow()
        updateChip()
    }

    private fun panelsOpen() = panel.visibility == View.VISIBLE || presetPanel.visibility == View.VISIBLE

    private fun closePanels() {
        panel.visibility = View.GONE
        presetPanel.visibility = View.GONE
    }

    private fun buildPresetRow() {
        presetRowMode.removeAllViews()
        presetRowLook.removeAllViews()
        val dp = resources.displayMetrics.density
        fun chip(row: LinearLayout, label: String, on: Boolean, click: () -> Unit) {
            row.addView(TextView(this).apply {
                text = label
                textSize = 12f
                setPadding((12 * dp).toInt(), (6 * dp).toInt(), (12 * dp).toInt(), (6 * dp).toInt())
                setBackgroundResource(if (on) R.drawable.seg_on else R.drawable.seg_bg)
                setTextColor(if (on) Color.BLACK else Color.WHITE)
                setOnClickListener { click() }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (6 * dp).toInt() }
            })
        }
        fun add(row: LinearLayout, p: Preset) = chip(row, p.name, picked[p.group] == p.name) {
            picked[p.group] = p.name
            params = p.transform(params)
            syncUi()
            updateChip()
            buildPresetRow()
        }
        val dbl = params.mode == Mode.DOUBLE
        presetModeLabel.text = if (dbl) "Double exposure presets" else "Color pick presets"
        Presets.all.filter { it.group == if (dbl) PresetGroup.DOUBLE else PresetGroup.COLOR }.forEach { add(presetRowMode, it) }
        chip(presetRowLook, "No look", picked[PresetGroup.LOOK] == null) {
            picked.remove(PresetGroup.LOOK)
            params = params.copy(look = Look())
            buildPresetRow()
        }
        Presets.all.filter { it.group == PresetGroup.LOOK }.forEach { add(presetRowLook, it) }
    }

    private fun updateChip() = runOnUiThread {
        val p = params
        val c = if (p.mode == Mode.DOUBLE) p.key else p.pick
        (swatch.background.mutate() as GradientDrawable).setColor(c)
        val label = if (p.mode == Mode.DOUBLE) "key" else "keeping"
        chipText.text = String.format("%s  #%06X", label, c and 0xFFFFFF)
    }

    private fun seek(id: Int, onChange: (Float) -> Unit) {
        findViewById<SeekBar>(id).setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, v: Int, fromUser: Boolean) = onChange(v / 100f)
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
    }

    private fun setSeek(id: Int, v: Float) {
        findViewById<SeekBar>(id).progress = (v * 100).roundToInt()
    }

    private fun syncUi() {
        val p = params
        setSeek(R.id.seekTol, p.tol)
        setSeek(R.id.seekSoft, p.soft)
        setSeek(R.id.seekOpacity, p.opacity)
        setSeek(R.id.seekHue, p.hueTol)
        setSeek(R.id.seekStrict, p.strict)
        setSeek(R.id.seekCSoft, p.csoft)
        setSeek(R.id.seekLook, p.lookStrength)
        findViewById<SwitchCompat>(R.id.swInvert).isChecked = p.fillMatching
        blendGroup.check(
            when (p.blend) {
                1 -> R.id.blendScreen
                2 -> R.id.blendMultiply
                else -> R.id.blendNormal
            }
        )
    }

    private fun toast(msg: String) = runOnUiThread {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    /** Tap/drag on the image: pick the color under the finger. */
    private fun pickAt(x: Float, y: Float) {
        val r = glView.imageRect()
        if (r.width() <= 0f || r.height() <= 0f) return
        val u = (x - r.left) / r.width()
        val v = (y - r.top) / r.height()
        if (u < 0f || v < 0f || u > 1f || v > 1f) return

        val st = still
        val pr = params
        if (pr.mode == Mode.DOUBLE && st != null && !pr.liveIsBase) {
            // the base is the still image: read it directly
            val bmp = st.prev
            val cx = (u * bmp.width).toInt().coerceIn(0, bmp.width - 1)
            val cy = (v * bmp.height).toInt().coerceIn(0, bmp.height - 1)
            var rs = 0
            var gs = 0
            var bs = 0
            var n = 0
            for (dy in -3..3) {
                for (dx in -3..3) {
                    val c = bmp.getPixel((cx + dx).coerceIn(0, bmp.width - 1), (cy + dy).coerceIn(0, bmp.height - 1))
                    rs += Color.red(c); gs += Color.green(c); bs += Color.blue(c); n++
                }
            }
            params = params.copy(key = Color.rgb(rs / n, gs / n, bs / n))
            updateChip()
        } else {
            // the base is the live camera: the next camera frame answers
            pendingPick = floatArrayOf(u, v)
        }
    }

    /** Called from the camera thread with the raw frame when a live pick is pending. */
    private fun handlePick(buf: java.nio.ByteBuffer, w: Int, h: Int, rowStride: Int, rot: Int, mirror: Boolean) {
        val pk = pendingPick ?: return
        pendingPick = null
        val st = still
        val la = if (rot % 180 == 0) w.toFloat() / h else h.toFloat() / w
        val da = if (st != null) st.prev.width.toFloat() / st.prev.height else la
        val c = Geo.crop(la, da)
        val a = Geo.affine(rot, mirror, c[0], c[1])
        val bx = a[0] * pk[0] + a[1] * pk[1] + a[2]
        val by = a[3] * pk[0] + a[4] * pk[1] + a[5]
        val cx = (bx * w).toInt().coerceIn(0, w - 1)
        val cy = (by * h).toInt().coerceIn(0, h - 1)

        var rs = 0
        var gs = 0
        var bs = 0
        var n = 0
        for (dy in -3..3) {
            for (dx in -3..3) {
                val px = (cx + dx).coerceIn(0, w - 1)
                val py = (cy + dy).coerceIn(0, h - 1)
                val i = py * rowStride + px * 4
                rs += buf.get(i).toInt() and 255
                gs += buf.get(i + 1).toInt() and 255
                bs += buf.get(i + 2).toInt() and 255
                n++
            }
        }
        val color = Color.rgb(rs / n, gs / n, bs / n)
        val cur = params
        params = if (cur.mode == Mode.DOUBLE) cur.copy(key = color) else cur.copy(pick = color)
        updateChip()
    }

    private fun tryBegin(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (busy && now - busySince < 20000) return false
        busy = true
        busySince = now
        return true
    }

    // ------------------------------------------------------------------ camera

    private fun startCamera() {
        val fut = ProcessCameraProvider.getInstance(this)
        fut.addListener({
            val provider = fut.get()
            val selector = CameraSelector.Builder().requireLensFacing(lens).build()

            val analysisRs = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(PREVIEW_W, PREVIEW_H),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                    )
                ).build()
            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(analysisRs)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()
            analysis.setAnalyzer(exec) { onFrame(it) }

            // Try the sensor's highest resolution first, fall back to the normal maximum.
            val bound = try {
                val cap = buildCapture(highRes = true)
                provider.unbindAll()
                provider.bindToLifecycle(this, selector, analysis, cap)
                imageCapture = cap
                true
            } catch (e: Exception) {
                false
            }
            if (!bound) {
                val cap = buildCapture(highRes = false)
                provider.unbindAll()
                provider.bindToLifecycle(this, selector, analysis, cap)
                imageCapture = cap
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun buildCapture(highRes: Boolean): ImageCapture {
        val rs = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
            .apply {
                if (highRes) setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
            }
            .build()
        return ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setResolutionSelector(rs)
            .build()
    }

    /** Camera frame -> GPU. No per-pixel work happens on the CPU here. */
    private fun onFrame(proxy: ImageProxy) {
        try {
            val plane = proxy.planes[0]
            val buf = plane.buffer
            val w = proxy.width
            val h = proxy.height
            val rowStride = plane.rowStride
            val rot = proxy.imageInfo.rotationDegrees
            val mirror = lens == CameraSelector.LENS_FACING_FRONT
            buf.rewind()
            handlePick(buf, w, h, rowStride, rot, mirror)
            glView.submitFrame(buf, w, h, rowStride, rot, mirror)
        } catch (e: Throwable) {
            Log.e("MainActivity", "frame failed", e)
        } finally {
            proxy.close()
        }
    }

    /** Takes a max-quality still and hands back the raw JPEG bytes. */
    private fun capture(cb: (ByteArray, Int, Boolean) -> Unit) {
        val cap = imageCapture
        if (cap == null) {
            busy = false
            return
        }
        val mirror = lens == CameraSelector.LENS_FACING_FRONT
        cap.takePicture(bg, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val (bytes, rot) = try {
                    val buf = image.planes[0].buffer
                    val b = ByteArray(buf.remaining())
                    buf.get(b)
                    Pair(b, image.imageInfo.rotationDegrees)
                } finally {
                    image.close()
                }
                cb(bytes, rot, mirror)
            }

            override fun onError(exception: ImageCaptureException) {
                busy = false
                toast("Capture failed")
            }
        })
    }

    // ------------------------------------------------------------------ actions

    /** Snap: take a photo with the current camera and use it as the base image. */
    private fun snap() {
        if (!tryBegin()) return
        toast("Capturing base…")
        capture { bytes, rot, mirror ->
            try {
                val src = decodeCapped(bytes)
                val eff = if (exifRotated(bytes)) 0 else rot
                val rw = if (eff % 180 == 0) src.width else src.height
                val rh = if (eff % 180 == 0) src.height else src.width
                val nat = Bitmap.createBitmap(rw, rh, Bitmap.Config.ARGB_8888)
                orientInto(src, eff, mirror, nat)
                src.recycle()
                setStill(nat)
                toast("Base set. Frame your second shot.")
            } catch (e: Throwable) {
                toast("Snap failed: ${e.message}")
            } finally {
                busy = false
            }
        }
    }

    /** Shutter: take a max-quality photo and save the blended result. */
    private fun save() {
        if (!tryBegin()) return
        toast("Capturing…")
        val pr = params
        val st = still
        capture { bytes, rot, mirror ->
            try {
                val live = decodeCapped(bytes)
                val eff = if (exifRotated(bytes)) 0 else rot
                val rw = if (eff % 180 == 0) live.width else live.height
                val rh = if (eff % 180 == 0) live.height else live.width

                var tw = rw
                var th = rh
                if (st != null) {
                    val sl = max(st.full.width, st.full.height)
                    val target = max(sl, max(rw, rh))
                    val sc = target / sl.toFloat()
                    tw = (st.full.width * sc).roundToInt()
                    th = (st.full.height * sc).roundToInt()
                }

                val liveFit = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
                orientInto(live, eff, mirror, liveFit)
                live.recycle()

                val stillFit: Bitmap? = when {
                    st == null -> null
                    st.full.width == tw && st.full.height == th -> st.full
                    else -> Bitmap.createScaledBitmap(st.full, tw, th, true)
                }

                val out = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
                process(liveFit, stillFit, pr, out)
                liveFit.recycle()
                if (stillFit != null && stillFit !== st?.full) stillFit.recycle()

                store(out)
                out.recycle()
            } catch (e: Throwable) {
                toast("Save failed: ${e.message}")
            } finally {
                busy = false
            }
        }
    }

    private fun store(bmp: Bitmap) {
        val cv = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "DX_${System.currentTimeMillis()}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/DoubleExposure")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
        if (uri == null) {
            toast("Save failed")
            return
        }
        contentResolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.JPEG, 97, it) }
        // visible in the gallery only once fully written
        contentResolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        toast("Saved ${bmp.width}×${bmp.height} to Pictures/DoubleExposure")
    }

    private fun setStill(bmp: Bitmap) {
        val s = PREVIEW_LONG.toFloat() / max(bmp.width, bmp.height)
        val prev = if (s < 1f) Bitmap.createScaledBitmap(
            bmp, max(1, (bmp.width * s).roundToInt()), max(1, (bmp.height * s).roundToInt()), true
        ) else bmp
        still = Still(bmp, prev)
        glView.setStill(prev)
        runOnUiThread {
            btnClear.visibility = View.VISIBLE
            grid.invalidate()
        }
    }

    // ------------------------------------------------------------------ decoding / orientation

    private fun decodeCapped(bytes: ByteArray): Bitmap =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { d, info, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val s = min(1f, MAX_SIDE.toFloat() / max(info.size.width, info.size.height))
            d.setTargetSize(
                max(1, (info.size.width * s).roundToInt()),
                max(1, (info.size.height * s).roundToInt())
            )
        }

    /** ImageDecoder already applies EXIF rotation, so don't rotate twice. */
    private fun exifRotated(bytes: ByteArray): Boolean = try {
        val o = ExifInterface(ByteArrayInputStream(bytes))
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        o != ExifInterface.ORIENTATION_NORMAL && o != ExifInterface.ORIENTATION_UNDEFINED
    } catch (e: Exception) {
        false
    }

    /** Rotate/mirror src and draw it center-cropped into dst. */
    private fun orientInto(src: Bitmap, rot: Int, mirror: Boolean, dst: Bitmap) {
        val w = dst.width
        val h = dst.height
        val rw = if (rot % 180 == 0) src.width else src.height
        val rh = if (rot % 180 == 0) src.height else src.width
        val m = Matrix()
        m.postTranslate(-src.width / 2f, -src.height / 2f)
        m.postRotate(rot.toFloat())
        if (mirror) m.postScale(-1f, 1f)
        val s = max(w / rw.toFloat(), h / rh.toFloat())
        m.postScale(s, s)
        m.postTranslate(w / 2f, h / 2f)
        Canvas(dst).drawBitmap(src, m, paint)
    }

    // ------------------------------------------------------------------ pixel math

    private fun parallelBands(h: Int, task: (Int, Int) -> Unit) {
        val bands = cores * 4
        val step = (h + bands - 1) / bands
        val latch = CountDownLatch(bands)
        for (b in 0 until bands) {
            val y0 = b * step
            val y1 = min(h, y0 + step)
            pool.execute {
                try {
                    if (y0 < y1) task(y0, y1)
                } finally {
                    latch.countDown()
                }
            }
        }
        latch.await()
    }

    /**
     * live  = oriented live frame, same size as out
     * base  = the still image (same size) or null
     */
    private fun process(live: Bitmap, base: Bitmap?, pr: Params, out: Bitmap) {
        val w = out.width
        val h = out.height
        val ck = if (pr.mode == Mode.COLOR) ColorKey(pr) else null
        val lk = pr.look.scaled(pr.lookStrength)

        parallelBands(h) { y0, y1 ->
            val rows = y1 - y0
            val n = w * rows
            val lp = IntArray(n)
            live.getPixels(lp, 0, w, 0, y0, w, rows)
            val sp: IntArray? = if (base != null) IntArray(n).also { base.getPixels(it, 0, w, 0, y0, w, rows) } else null
            val op = IntArray(n)

            if (ck != null) {
                colorPick(lp, sp, op, n, ck)
            } else if (sp == null) {
                System.arraycopy(lp, 0, op, 0, n)
            } else if (pr.liveIsBase) {
                blendDouble(lp, sp, op, n, pr)
            } else {
                blendDouble(sp, lp, op, n, pr)
            }
            if (!lk.neutral) applyLook(op, w, y0, h, lk)
            synchronized(out) { out.setPixels(op, 0, w, 0, y0, w, rows) }
        }
    }

    private fun to255(v: Float) = (v.coerceIn(0f, 1f) * 255f + 0.5f).toInt()

    /** Colour grade. Mirrors grade() in LiveGlView's fragment shader; change both together. */
    private fun applyLook(px: IntArray, w: Int, y0: Int, h: Int, k: Look) {
        val con = 1f + k.con
        val sat = 1f + k.sat
        val fade = k.fade * 0.15f
        for (row in 0 until px.size / w) {
            val dv = (y0 + row + 0.5f) / h - 0.5f
            for (x in 0 until w) {
                val i = row * w + x
                val p = px[i]
                var r = ((p shr 16) and 255) / 255f + k.bri * 0.2f
                var g = ((p shr 8) and 255) / 255f + k.bri * 0.2f
                var b = (p and 255) / 255f + k.bri * 0.2f
                r = (r - 0.5f) * con + 0.5f
                g = (g - 0.5f) * con + 0.5f
                b = (b - 0.5f) * con + 0.5f
                val y = 0.299f * r + 0.587f * g + 0.114f * b
                r = y + (r - y) * sat
                g = y + (g - y) * sat
                b = y + (b - y) * sat
                r += k.warm * 0.08f
                b -= k.warm * 0.08f
                val t = (0.299f * r + 0.587f * g + 0.114f * b).coerceIn(0f, 1f)
                val sh = (1f - t) * (1f - t)
                val hi = t * t
                r += k.split * (sh * -0.04f + hi * 0.05f)
                g += k.split * (sh * 0.02f + hi * 0.01f)
                b += k.split * (sh * 0.05f + hi * -0.04f)
                r = r * (1f - fade) + fade
                g = g * (1f - fade) + fade
                b = b * (1f - fade) + fade
                val du = (x + 0.5f) / w - 0.5f
                val vg = 1f - k.vig * 0.6f * (du * du + dv * dv) * 2f
                px[i] = (0xFF shl 24) or (to255(r * vg) shl 16) or (to255(g * vg) shl 8) or to255(b * vg)
            }
        }
    }

    private fun smooth(x: Float): Float {
        val t = x.coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /**
     * Double exposure: pixels of BASE far from the key color let FILL show through.
     * (or the reverse when "fill the keyed color" is on)
     */
    private fun blendDouble(base: IntArray, fill: IntArray, out: IntArray, n: Int, p: Params) {
        val kr = Color.red(p.key)
        val kg = Color.green(p.key)
        val kb = Color.blue(p.key)
        val soft = max(p.soft, 0.001f)

        for (i in 0 until n) {
            val b = base[i]
            val f = fill[i]
            val br = (b shr 16) and 255
            val bg = (b shr 8) and 255
            val bb = b and 255
            val fr = (f shr 16) and 255
            val fg = (f shr 8) and 255
            val fb = f and 255

            val dr = (br - kr) / 255f
            val dg = (bg - kg) / 255f
            val db = (bb - kb) / 255f
            val d = sqrt((dr * dr + dg * dg + db * db) / 3f)

            val far = smooth((d - p.tol) / soft)       // 0 = matches key, 1 = far from key
            val m = (if (p.fillMatching) 1f - far else far) * p.opacity

            val rr: Int
            val rg: Int
            val rb: Int
            when (p.blend) {
                1 -> {
                    rr = 255 - (255 - br) * (255 - fr) / 255
                    rg = 255 - (255 - bg) * (255 - fg) / 255
                    rb = 255 - (255 - bb) * (255 - fb) / 255
                }
                2 -> {
                    rr = br * fr / 255
                    rg = bg * fg / 255
                    rb = bb * fb / 255
                }
                else -> {
                    rr = fr; rg = fg; rb = fb
                }
            }

            val outR = br + ((rr - br) * m).toInt()
            val outG = bg + ((rg - bg) * m).toInt()
            val outB = bb + ((rb - bb) * m).toInt()
            out[i] = (0xFF shl 24) or (outR shl 16) or (outG shl 8) or outB
        }
    }

    /**
     * Color pick: keep only live pixels whose HUE matches the tapped color.
     * Saturation and brightness gates stop pale/skin tones from leaking in when you pick red.
     * Everything else becomes the base image (if set) or a grayscale version of the live view.
     */
    private fun colorPick(live: IntArray, rest: IntArray?, out: IntArray, n: Int, k: ColorKey) {
        for (i in 0 until n) {
            val p = live[i]
            val r = (p shr 16) and 255
            val g = (p shr 8) and 255
            val b = p and 255

            val mx = max(r, max(g, b))
            val mn = min(r, min(g, b))
            val delta = mx - mn

            val m: Float
            if (k.neutral) {
                val dr = (r - k.kr) / 255f
                val dg = (g - k.kg) / 255f
                val db = (b - k.kb) / 255f
                val d = sqrt((dr * dr + dg * dg + db * db) / 3f)
                m = 1f - smooth((d - k.dTol) / k.dEdge)
            } else {
                val v = mx / 255f
                val s = if (mx == 0) 0f else delta.toFloat() / mx
                val h = when {
                    delta == 0 -> 0f
                    mx == r -> 60f * (((g - b).toFloat() / delta).mod(6f))
                    mx == g -> 60f * ((b - r).toFloat() / delta + 2f)
                    else -> 60f * ((r - g).toFloat() / delta + 4f)
                }
                var dh = abs(h - k.ph)
                if (dh > 180f) dh = 360f - dh
                val hs = 1f - ((dh - k.hueTol) / k.edge).coerceIn(0f, 1f)
                val ss = ((s - k.satMin) / 0.1f + 1f).coerceIn(0f, 1f)
                val vs = ((v - k.vMin) / 0.05f + 1f).coerceIn(0f, 1f)
                m = hs * ss * vs
            }

            val xr: Int
            val xg: Int
            val xb: Int
            if (rest != null) {
                val q = rest[i]
                xr = (q shr 16) and 255
                xg = (q shr 8) and 255
                xb = q and 255
            } else {
                val y = (r * 77 + g * 151 + b * 28) shr 8
                xr = y; xg = y; xb = y
            }

            val outR = xr + ((r - xr) * m).toInt()
            val outG = xg + ((g - xg) * m).toInt()
            val outB = xb + ((b - xb) * m).toInt()
            out[i] = (0xFF shl 24) or (outR shl 16) or (outG shl 8) or outB
        }
    }
}

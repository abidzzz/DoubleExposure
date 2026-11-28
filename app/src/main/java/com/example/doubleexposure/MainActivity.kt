package com.example.doubleexposure

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.os.Bundle
import android.provider.MediaStore
import android.util.Size
import android.view.MotionEvent
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Double exposure with a color-keyed mask.
 *
 * BASE  = the still image (gallery or snapped). Its colors decide where the overlay shows.
 * FILL  = the live camera, shown through the keyed area.
 * "Swap" flips the roles (live camera becomes the base, still image becomes the fill).
 */
data class Params(
    val key: Int = Color.WHITE,
    val tol: Float = 0.25f,
    val soft: Float = 0.15f,
    val opacity: Float = 1f,
    val fillMatching: Boolean = false, // false: overlay fills everything EXCEPT the key color
    val blend: Int = 0,                // 0 normal, 1 screen, 2 multiply
    val liveIsBase: Boolean = false
)

class Still(val full: Bitmap, val prev: Bitmap, val px: IntArray)

class MainActivity : AppCompatActivity() {

    private lateinit var view: ImageView
    private lateinit var keyGroup: RadioGroup

    @Volatile private var params = Params()
    @Volatile private var still: Still? = null
    @Volatile private var lastBasePx: IntArray? = null
    @Volatile private var lastW = 0
    @Volatile private var lastH = 0

    private var lens = CameraSelector.LENS_FACING_BACK
    private var imageCapture: ImageCapture? = null
    private val exec = Executors.newSingleThreadExecutor()

    private val askCam = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) startCamera() else toast("Camera permission is needed")
    }

    private val pickImage = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@registerForActivityResult
        exec.execute {
            try {
                val bmp = ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { d, info, _ ->
                    d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val s = min(1f, 2048f / max(info.size.width, info.size.height))
                    d.setTargetSize(
                        (info.size.width * s).roundToInt().coerceAtLeast(1),
                        (info.size.height * s).roundToInt().coerceAtLeast(1)
                    )
                }
                setStill(bmp)
            } catch (e: Exception) {
                toast("Could not open image")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        view = findViewById(R.id.view)
        keyGroup = findViewById(R.id.keyGroup)

        findViewById<Button>(R.id.btnGallery).setOnClickListener { pickImage.launch("image/*") }
        findViewById<Button>(R.id.btnSnap).setOnClickListener { snap() }
        findViewById<Button>(R.id.btnFlip).setOnClickListener {
            lens = if (lens == CameraSelector.LENS_FACING_BACK) CameraSelector.LENS_FACING_FRONT
            else CameraSelector.LENS_FACING_BACK
            startCamera()
        }
        findViewById<Button>(R.id.btnSwap).setOnClickListener {
            params = params.copy(liveIsBase = !params.liveIsBase)
            toast(if (params.liveIsBase) "Live camera is now the base" else "Still image is now the base")
        }
        findViewById<Button>(R.id.btnSave).setOnClickListener { save() }

        keyGroup.setOnCheckedChangeListener { _, id ->
            when (id) {
                R.id.keyWhite -> params = params.copy(key = Color.WHITE)
                R.id.keyBlack -> params = params.copy(key = Color.BLACK)
                R.id.keyPick -> toast("Tap the image to pick a color")
            }
        }

        findViewById<SeekBar>(R.id.seekTol).onChange { params = params.copy(tol = it / 100f) }
        findViewById<SeekBar>(R.id.seekSoft).onChange { params = params.copy(soft = it / 100f) }
        findViewById<SeekBar>(R.id.seekOpacity).onChange { params = params.copy(opacity = it / 100f) }
        findViewById<SwitchCompat>(R.id.swInvert).setOnCheckedChangeListener { _, c ->
            params = params.copy(fillMatching = c)
        }

        val sp = findViewById<Spinner>(R.id.spBlend)
        sp.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            listOf("Normal", "Screen", "Multiply"))
        sp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                params = params.copy(blend = pos)
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        // Tap-to-pick color from the base image
        view.setOnTouchListener { _, e ->
            if (keyGroup.checkedRadioButtonId != R.id.keyPick) return@setOnTouchListener false
            if (e.action == MotionEvent.ACTION_DOWN || e.action == MotionEvent.ACTION_MOVE) {
                pickColorAt(e.x, e.y)
            }
            true
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
            startCamera()
        else askCam.launch(Manifest.permission.CAMERA)
    }

    // ---------------------------------------------------------------- camera

    private fun startCamera() {
        val fut = ProcessCameraProvider.getInstance(this)
        fut.addListener({
            val provider = fut.get()

            val analysisRs = ResolutionSelector.Builder().setResolutionStrategy(
                ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
            ).build()
            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(analysisRs)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()
            analysis.setAnalyzer(exec) { onFrame(it) }

            val capRs = ResolutionSelector.Builder().setResolutionStrategy(
                ResolutionStrategy(Size(1920, 1440), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
            ).build()
            val cap = ImageCapture.Builder().setResolutionSelector(capRs).build()
            imageCapture = cap

            provider.unbindAll()
            provider.bindToLifecycle(
                this,
                CameraSelector.Builder().requireLensFacing(lens).build(),
                analysis, cap
            )
        }, ContextCompat.getMainExecutor(this))
    }

    private fun onFrame(proxy: ImageProxy) {
        try {
            val raw = proxy.toBitmap()
            val rot = proxy.imageInfo.rotationDegrees
            val mirror = lens == CameraSelector.LENS_FACING_FRONT
            val st = still
            val out = if (st == null) orient(raw, rot, mirror, 540, 720)
            else composite(raw, rot, mirror, st.prev, st.px, params, remember = true)
            runOnUiThread { view.setImageBitmap(out) }
        } catch (_: Exception) {
        } finally {
            proxy.close()
        }
    }

    private fun capture(cb: (Bitmap, Int, Boolean) -> Unit) {
        val cap = imageCapture ?: return
        val mirror = lens == CameraSelector.LENS_FACING_FRONT
        cap.takePicture(exec, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                try {
                    val bmp = image.toBitmap()
                    val rot = image.imageInfo.rotationDegrees
                    cb(bmp, rot, mirror)
                } finally {
                    image.close()
                }
            }
            override fun onError(exception: ImageCaptureException) {
                toast("Capture failed")
            }
        })
    }

    // ---------------------------------------------------------------- actions

    /** Take a photo with the current camera and use it as the still image. */
    private fun snap() {
        capture { bmp, rot, mirror ->
            val rw = if (rot % 180 == 0) bmp.width else bmp.height
            val rh = if (rot % 180 == 0) bmp.height else bmp.width
            val s = min(1f, 2048f / max(rw, rh))
            setStill(orient(bmp, rot, mirror, (rw * s).roundToInt(), (rh * s).roundToInt()))
            toast("Base image set. Flip camera if you like, then Capture & Save.")
        }
    }

    private fun save() {
        val st = still
        if (st == null) {
            toast("Pick or snap a base image first")
            return
        }
        val pr = params
        capture { bmp, rot, mirror ->
            val result = composite(bmp, rot, mirror, st.full, null, pr, remember = false)
            val cv = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "DX_${System.currentTimeMillis()}.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/DoubleExposure")
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
            if (uri != null) {
                contentResolver.openOutputStream(uri)?.use { result.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                toast("Saved to Pictures/DoubleExposure")
            } else toast("Save failed")
        }
    }

    private fun pickColorAt(x: Float, y: Float) {
        val inv = Matrix()
        if (!view.imageMatrix.invert(inv)) return
        val pt = floatArrayOf(x, y)
        inv.mapPoints(pt)
        val px = lastBasePx ?: return
        val ix = pt[0].toInt()
        val iy = pt[1].toInt()
        if (ix < 0 || iy < 0 || ix >= lastW || iy >= lastH) return
        params = params.copy(key = px[iy * lastW + ix] or (0xFF shl 24))
    }

    private fun setStill(bmp: Bitmap) {
        val s = 800f / max(bmp.width, bmp.height)
        val prev = if (s < 1f) Bitmap.createScaledBitmap(
            bmp, (bmp.width * s).roundToInt(), (bmp.height * s).roundToInt(), true
        ) else bmp
        val px = IntArray(prev.width * prev.height)
        prev.getPixels(px, 0, prev.width, 0, 0, prev.width, prev.height)
        still = Still(bmp, prev, px)
    }

    // ---------------------------------------------------------------- image math

    /** Rotate/mirror a camera frame and center-crop it to w x h. */
    private fun orient(src: Bitmap, rot: Int, mirror: Boolean, w: Int, h: Int): Bitmap {
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val rw = if (rot % 180 == 0) src.width else src.height
        val rh = if (rot % 180 == 0) src.height else src.width
        val m = Matrix()
        m.postTranslate(-src.width / 2f, -src.height / 2f)
        m.postRotate(rot.toFloat())
        if (mirror) m.postScale(-1f, 1f)
        val s = max(w / rw.toFloat(), h / rh.toFloat())
        m.postScale(s, s)
        m.postTranslate(w / 2f, h / 2f)
        Canvas(out).drawBitmap(src, m, Paint(Paint.FILTER_BITMAP_FLAG))
        return out
    }

    private fun composite(
        live: Bitmap, rot: Int, mirror: Boolean,
        stillBmp: Bitmap, stillPx: IntArray?, pr: Params, remember: Boolean
    ): Bitmap {
        val w = stillBmp.width
        val h = stillBmp.height
        val sPx = stillPx ?: IntArray(w * h).also { stillBmp.getPixels(it, 0, w, 0, 0, w, h) }
        val lPx = IntArray(w * h)
        orient(live, rot, mirror, w, h).getPixels(lPx, 0, w, 0, 0, w, h)

        val base = if (pr.liveIsBase) lPx else sPx
        val fill = if (pr.liveIsBase) sPx else lPx
        val out = IntArray(w * h)
        blendPixels(base, fill, out, pr)

        if (remember) {
            lastBasePx = base; lastW = w; lastH = h
        }
        return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
    }

    /**
     * For every pixel: measure how close the BASE pixel is to the key color.
     * Where the mask says so, the FILL shows through (optionally blended with the base).
     */
    private fun blendPixels(base: IntArray, fill: IntArray, out: IntArray, p: Params) {
        val kr = Color.red(p.key)
        val kg = Color.green(p.key)
        val kb = Color.blue(p.key)
        val soft = max(p.soft, 0.001f)

        for (i in base.indices) {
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

            val t = ((d - p.tol) / soft).coerceIn(0f, 1f)
            val far = t * t * (3f - 2f * t)          // 0 = matches key, 1 = far from key
            val m = (if (p.fillMatching) 1f - far else far) * p.opacity

            val rr: Int
            val rg: Int
            val rb: Int
            when (p.blend) {
                1 -> { // screen
                    rr = 255 - (255 - br) * (255 - fr) / 255
                    rg = 255 - (255 - bg) * (255 - fg) / 255
                    rb = 255 - (255 - bb) * (255 - fb) / 255
                }
                2 -> { // multiply
                    rr = br * fr / 255
                    rg = bg * fg / 255
                    rb = bb * fb / 255
                }
                else -> { rr = fr; rg = fg; rb = fb }
            }

            val or = br + ((rr - br) * m).toInt()
            val og = bg + ((rg - bg) * m).toInt()
            val ob = bb + ((rb - bb) * m).toInt()
            out[i] = (0xFF shl 24) or (or shl 16) or (og shl 8) or ob
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun SeekBar.onChange(cb: (Int) -> Unit) {
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, v: Int, fromUser: Boolean) = cb(v)
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
    }

    private fun toast(msg: String) = runOnUiThread {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}

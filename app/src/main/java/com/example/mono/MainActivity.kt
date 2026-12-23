package com.example.mono   // 改成你项目里的包名

import android.Manifest
import android.content.ContentValues
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.content.Intent
import android.content.res.ColorStateList
import android.media.MediaActionSound
import android.net.Uri
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.opengl.GLES20
import android.os.Bundle
import android.provider.MediaStore
import android.util.Size
import android.view.*
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.*
import androidx.camera.core.*
import androidx.camera.core.Camera
import androidx.camera.core.resolutionselector.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import jp.co.cyberagent.android.gpuimage.GPUImage
import jp.co.cyberagent.android.gpuimage.GPUImageView
import jp.co.cyberagent.android.gpuimage.filter.GPUImageFilter
import jp.co.cyberagent.android.gpuimage.util.Rotation
import java.util.concurrent.Executors

private const val SHADER = """
precision highp float;
varying highp vec2 textureCoordinate;
uniform sampler2D inputImageTexture;
uniform vec3 weights;
uniform vec2 cells;
uniform float contrast, grain, vignette, seed;
void main() {
  float g = dot(texture2D(inputImageTexture, textureCoordinate).rgb, weights);
  float s = g * g * (3.0 - 2.0 * g);
  g = mix(g, s, contrast);
  g = pow(g, 1.1) * 0.95;   // 参考样张：中间调略沉，高光不过曝
  float n = fract(sin(dot(floor(textureCoordinate * cells) + seed, vec2(12.9898, 78.233))) * 43758.5453);
  g += (n - 0.5) * grain * 0.3 * (1.0 - abs(g - 0.5));
  float d = distance(textureCoordinate, vec2(0.5));
  g *= 1.0 - vignette * smoothstep(0.3, 0.75, d);
  gl_FragColor = vec4(vec3(g), 1.0);
}
"""

data class Look(var lens: Int = 0, var contrast: Float = .5f, var grain: Float = .35f, var vignette: Float = .15f)

val LENS_NAMES = listOf("标准", "黄滤", "红滤", "绿滤")
val WEIGHTS = listOf(floatArrayOf(.30f, .59f, .11f), floatArrayOf(.42f, .54f, .04f),
    floatArrayOf(.80f, .20f, 0f), floatArrayOf(.20f, .72f, .08f))

// 预览和成片共用同一个着色器
class Mono(private val look: Look, private val cellX: Float, private val cellY: Float) :
    GPUImageFilter(NO_FILTER_VERTEX_SHADER, SHADER) {
    override fun onInitialized() { super.onInitialized(); refresh() }
    private fun loc(n: String) = GLES20.glGetUniformLocation(program, n)
    fun refresh() {
        setFloatVec3(loc("weights"), WEIGHTS[look.lens])
        setFloatVec2(loc("cells"), floatArrayOf(cellX, cellY))
        setFloat(loc("contrast"), look.contrast)
        setFloat(loc("grain"), look.grain)
        setFloat(loc("vignette"), look.vignette)
        setFloat(loc("seed"), (0..100).random().toFloat())
    }
}

@OptIn(ExperimentalCamera2Interop::class)
class MainActivity : ComponentActivity() {
    private val look = Look()
    private val filter = Mono(look, 2000f, 1500f)
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var preview: GPUImageView
    private lateinit var thumb: ImageView
    private lateinit var info: TextView
    private var lastUri: Uri? = null
    private val sound = MediaActionSound()
    private var camera: Camera? = null
    private var capture: ImageCapture? = null
    private var focal = 28
    private var manual = false
    private var focus = 0f   // 0 = 无穷远，1 = 最近

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) start() else toast("需要相机权限")
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        sound.load(MediaActionSound.SHUTTER_CLICK)
        preview = GPUImageView(this)
        preview.setScaleType(GPUImage.ScaleType.CENTER_INSIDE)
        preview.setRotation(Rotation.ROTATION_90)
        preview.filter = filter

        // 取景框固定 3:4
        val frame = object : FrameLayout(this) {
            override fun onMeasure(ws: Int, hs: Int) {
                var w = MeasureSpec.getSize(ws)
                var h = w * 4 / 3
                if (h > MeasureSpec.getSize(hs)) { h = MeasureSpec.getSize(hs); w = h * 3 / 4 }
                super.onMeasure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
            }
        }
        frame.addView(preview)
        val bracket = TextView(this).apply {   // 对焦框
            background = box(Color.TRANSPARENT, 4, Color.LTGRAY); visibility = View.INVISIBLE
        }
        frame.addView(View(this).apply {
            setOnTouchListener { v, e ->
                if (e.action == MotionEvent.ACTION_UP && !manual) {
                    tapFocus(e.x / v.width, e.y / v.height)
                    bracket.x = e.x - dp(32); bracket.y = e.y - dp(32)
                    bracket.visibility = View.VISIBLE
                    bracket.postDelayed({ bracket.visibility = View.INVISIBLE }, 900)
                }
                true
            }
        })
        frame.addView(bracket, FrameLayout.LayoutParams(dp(64), dp(64)))
        info = label("—", 12, Color.WHITE).apply { pill() }
        val badge = label("", 12, Color.WHITE).apply { pill() }
        frame.addView(info, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(dp(8), dp(8), 0, 0) })
        frame.addView(badge, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, dp(8), dp(8), 0) })

        val main = panel()
        slider(main, "反差", 50) { look.contrast = it / 100f; filter.refresh() }
        slider(main, "银盐颗粒", 35) { look.grain = it / 100f; filter.refresh() }
        slider(main, "自然暗角", 15) { look.vignette = it / 100f; filter.refresh() }

        val more = panel().apply { visibility = View.GONE }
        slider(more, "曝光补偿", 50) { p ->
            camera?.let {
                val r = it.cameraInfo.exposureState.exposureCompensationRange
                it.cameraControl.setExposureCompensationIndex(r.lower + (r.upper - r.lower) * p / 100)
            }
        }
        slider(more, "手动对焦", 0) { focus = it / 100f; if (manual) applyFocus() }
        val row = LinearLayout(this)
        fun chip(t: String, act: (TextView) -> Unit) = label(t, 14, Color.WHITE).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(8), 0, dp(8))
            press(this) { act(this) }
            row.addView(this, LinearLayout.LayoutParams(0, -2, 1f))
        }
        chip("焦段 28mm") {
            focal = when (focal) { 28 -> 35; 35 -> 50; else -> 28 }
            it.text = "焦段 ${focal}mm"
            camera?.cameraControl?.setZoomRatio(focal / 24f)
        }
        chip("自动对焦") {
            manual = !manual
            it.text = if (manual) "手动对焦" else "自动对焦"
            applyFocus()
        }
        more.addView(row)

        val tabs = panel().apply { orientation = LinearLayout.HORIZONTAL }
        val codes = listOf("STD", "Y48", "R25", "G11")
        val items = mutableListOf<TextView>()
        fun select(i: Int) {
            look.lens = i; filter.refresh()
            badge.text = "● ${LENS_NAMES[i]} (${codes[i]})"
            items.forEachIndexed { n, t ->
                t.background = box(if (n == i) Color.WHITE else Color.TRANSPARENT, 8)
                t.setTextColor(if (n == i) Color.BLACK else Color.GRAY)
            }
        }
        for (i in 0..3) {
            val t = label("${LENS_NAMES[i]}\n${codes[i]}", 13, Color.GRAY)
            t.gravity = Gravity.CENTER
            press(t) { select(i) }
            items.add(t)
            tabs.addView(t, LinearLayout.LayoutParams(0, dp(46), 1f))
        }
        select(look.lens)

        val bottom = FrameLayout(this)
        thumb = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = box(0xFF151517.toInt(), 8) }
        press(thumb) { lastUri?.let { startActivity(Intent(Intent.ACTION_VIEW, it).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) } }
        val shutter = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL; setColor(0xFFF4F4F4.toInt()); setStroke(dp(5), Color.BLACK)
            }
        }
        val ring = FrameLayout(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
            setPadding(dp(3), dp(3), dp(3), dp(3)); addView(shutter)
        }
        press(ring) {
            sound.play(MediaActionSound.SHUTTER_CLICK)
            preview.alpha = 0f
            preview.animate().alpha(1f).setDuration(180).start()
            shoot()
        }
        val gear = label("⚙", 24, Color.WHITE).apply { gravity = Gravity.CENTER; background = box(0xFF151517.toInt(), 28) }
        press(gear) {
            val open = more.visibility == View.GONE
            more.visibility = if (open) View.VISIBLE else View.GONE
            main.visibility = if (open) View.GONE else View.VISIBLE
        }
        bottom.addView(thumb, FrameLayout.LayoutParams(dp(52), dp(52), Gravity.CENTER_VERTICAL or Gravity.START).apply { marginStart = dp(16) })
        bottom.addView(ring, FrameLayout.LayoutParams(dp(76), dp(76), Gravity.CENTER))
        bottom.addView(gear, FrameLayout.LayoutParams(dp(52), dp(52), Gravity.CENTER_VERTICAL or Gravity.END).apply { marginEnd = dp(16) })

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.BLACK)
            setPadding(dp(8), dp(8), dp(8), dp(12))
        }
        val holder = FrameLayout(this).apply { addView(frame, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER)) }
        root.addView(holder, LinearLayout.LayoutParams(-1, 0, 1f))
        for (v in listOf(main, more, tabs)) root.addView(v, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(8), dp(8), dp(8), 0) })
        root.addView(bottom, LinearLayout.LayoutParams(-1, dp(92)))
        setContentView(root)
        permission.launch(Manifest.permission.CAMERA)
    }

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun box(color: Int, radius: Int, line: Int? = null) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat()
        if (line != null) setStroke(dp(2), line)
    }
    private fun label(t: String, size: Int, color: Int) = TextView(this).apply {
        text = t; textSize = size.toFloat(); setTextColor(color)
    }
    private fun TextView.pill() { background = box(0x99222222.toInt(), 16); setPadding(dp(10), dp(5), dp(10), dp(5)) }
    private fun panel() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; background = box(0xFF151517.toInt(), 10)
        setPadding(dp(8), dp(6), dp(8), dp(6))
    }

    // 按压反馈：缩小 + 震动
    private fun press(v: View, action: () -> Unit) {
        v.isClickable = true
        v.setOnTouchListener { view, e ->
            val down = e.action == MotionEvent.ACTION_DOWN
            if (down) view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (down || e.action == MotionEvent.ACTION_UP || e.action == MotionEvent.ACTION_CANCEL)
                view.animate().scaleX(if (down) .9f else 1f).scaleY(if (down) .9f else 1f).setDuration(80).start()
            false
        }
        v.setOnClickListener { action() }
    }

    private fun slider(root: LinearLayout, title: String, start: Int, change: (Int) -> Unit) {
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val value = label("$start", 13, Color.WHITE).apply { gravity = Gravity.END }
        row.addView(label(title, 13, Color.GRAY), LinearLayout.LayoutParams(dp(64), -2))
        row.addView(SeekBar(this).apply {
            max = 100; progress = start
            progressTintList = ColorStateList.valueOf(Color.WHITE)
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) { value.text = "$p"; change(p) }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }, LinearLayout.LayoutParams(0, dp(34), 1f))
        row.addView(value, LinearLayout.LayoutParams(dp(32), -2))
        root.addView(row)
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()

    private fun start() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val size = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(ResolutionStrategy(Size(1440, 1080),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                .build()
            val builder = ImageAnalysis.Builder().setResolutionSelector(size)
            Camera2Interop.Extender(builder).setSessionCaptureCallback(object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(cs: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                    val ns = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return
                    val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: return
                    val f = result.get(CaptureResult.LENS_APERTURE) ?: return
                    val t = if (ns < 1_000_000_000L) "1/${1_000_000_000L / ns}" else "${ns / 1_000_000_000L}s"
                    runOnUiThread { info.text = "$t  f/$f  ISO $iso" }
                }
            })
            val analysis = builder.build()
            analysis.setAnalyzer(worker) { image ->
                preview.updatePreviewFrame(nv21(image), image.width, image.height)
                preview.requestRender()
                image.close()
            }
            capture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY).build()
            val provider = future.get()
            provider.unbindAll()
            camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, analysis, capture)
            camera?.cameraControl?.setZoomRatio(focal / 24f)
        }, ContextCompat.getMainExecutor(this))
    }

    private fun nv21(image: ImageProxy): ByteArray {
        val w = image.width
        val h = image.height
        val out = ByteArray(w * h * 3 / 2)
        val (y, u, v) = image.planes
        for (row in 0 until h) {
            y.buffer.position(row * y.rowStride)
            y.buffer.get(out, row * w, w)
        }
        var i = w * h
        for (row in 0 until h / 2) for (col in 0 until w / 2) {
            val p = row * v.rowStride + col * v.pixelStride
            out[i++] = v.buffer.get(p)
            out[i++] = u.buffer.get(row * u.rowStride + col * u.pixelStride)
        }
        return out
    }

    private fun applyFocus() {
        val cam = camera ?: return
        val control = Camera2CameraControl.from(cam.cameraControl)
        if (!manual) { control.clearCaptureRequestOptions(); return }
        val nearest = Camera2CameraInfo.from(cam.cameraInfo)
            .getCameraCharacteristic(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        control.setCaptureRequestOptions(CaptureRequestOptions.Builder()
            .setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            .setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, nearest * focus)
            .build())
    }

    private fun tapFocus(x: Float, y: Float) {
        if (manual) return
        val point = SurfaceOrientedMeteringPointFactory(1f, 1f).createPoint(y, 1 - x)
        camera?.cameraControl?.startFocusAndMetering(FocusMeteringAction.Builder(point).build())
    }

    private fun shoot() {
        val shot = look.copy()
        capture?.takePicture(worker, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                try {
                    val raw = image.toBitmap()
                    val m = Matrix().apply { postRotate(image.imageInfo.rotationDegrees.toFloat()) }
                    val upright = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
                    val gpu = GPUImage(this@MainActivity)
                    gpu.setFilter(Mono(shot, 1500f, 2000f))
                    save(gpu.getBitmapWithFilterApplied(upright))
                } catch (e: Throwable) {
                    runOnUiThread { toast("处理失败：${e.message}") }
                } finally { image.close() }
            }
            override fun onError(e: ImageCaptureException) = runOnUiThread { toast("拍摄失败") }
        })
    }

    private fun save(bitmap: Bitmap) {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "MONO_${System.currentTimeMillis()}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/MonoCamera")
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        val ok = uri != null && contentResolver.openOutputStream(uri)?.use {
            bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it)
        } == true
        runOnUiThread {
            if (ok) lastUri = uri
            if (ok) thumb.setImageBitmap(Bitmap.createScaledBitmap(bitmap, 150, 200, true))
            toast(if (ok) "已保存到相册" else "保存失败")
        }
    }
}

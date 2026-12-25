package com.example.mono   // 改成你项目里的包名

import android.Manifest
import android.content.ContentValues
import android.graphics.*
import android.app.AlertDialog
import android.app.Dialog
import java.io.File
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
  vec2 t = 0.5 / cells;
  float blur = 0.25 * (dot(texture2D(inputImageTexture, textureCoordinate + t).rgb, weights)
    + dot(texture2D(inputImageTexture, textureCoordinate - t).rgb, weights)
    + dot(texture2D(inputImageTexture, textureCoordinate + vec2(t.x, -t.y)).rgb, weights)
    + dot(texture2D(inputImageTexture, textureCoordinate + vec2(-t.x, t.y)).rgb, weights));
  g = clamp(g + (g - blur) * 0.4, 0.0, 1.0);
  g = clamp((g - 0.5) * contrast + 0.5, 0.0, 1.0);
  g = clamp((g - 0.015) / 0.93, 0.0, 1.0);
  float n = fract(sin(dot(floor(textureCoordinate * cells) + seed, vec2(12.9898, 78.233))) * 43758.5453);
  g += (n - 0.5) * grain * 0.25 * (1.0 - 0.85 * abs(2.0 * g - 1.0));
  float d = distance(textureCoordinate, vec2(0.5));
  g *= 1.0 - vignette * smoothstep(0.18, 0.72, d);
  gl_FragColor = vec4(vec3(g), 1.0);
}
"""

fun gain(c: Float) = Math.pow(2.0, (c - .4) * 2.2).toFloat()

// 名称,滤镜,反差,颗粒,暗角
val PRESETS = listOf("日常 · 纯净,0,52,12,8", "街头 · 高反差,2,72,38,25",
    "人像 · 通透,1,58,18,15", "建筑 · 层次,3,62,24,18")

data class Look(var lens: Int = 0, var contrast: Float = .5f, var grain: Float = .35f, var vignette: Float = .15f)

val LENS_NAMES = listOf("标准", "黄滤", "红滤", "绿滤")
val WEIGHTS = listOf(floatArrayOf(.30f, .59f, .11f), floatArrayOf(.55f, .45f, 0f),
    floatArrayOf(1f, 0f, 0f), floatArrayOf(.20f, .70f, .10f))

// 预览和成片共用同一个着色器
class Mono(private val look: Look, private val cellX: Float, private val cellY: Float) :
    GPUImageFilter(NO_FILTER_VERTEX_SHADER, SHADER) {
    private val locations = HashMap<String, Int>()
    override fun onInitialized() {
        super.onInitialized()
        for (n in listOf("weights", "cells", "contrast", "grain", "vignette", "seed"))
            locations[n] = GLES20.glGetUniformLocation(program, n)
        refresh()
    }
    private fun loc(n: String) = locations[n] ?: -1
    fun refresh() {
        setFloatVec3(loc("weights"), WEIGHTS[look.lens])
        setFloatVec2(loc("cells"), floatArrayOf(cellX, cellY))
        setFloat(loc("contrast"), gain(look.contrast))
        setFloat(loc("grain"), look.grain)
        setFloat(loc("vignette"), look.vignette)
        setFloat(loc("seed"), (0..100).random().toFloat())
    }
}

@OptIn(ExperimentalCamera2Interop::class)
class MainActivity : ComponentActivity() {
    private val look = Look()
    private val filter = Mono(look, 1600f, 1200f)
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var preview: GPUImageView
    private lateinit var thumb: ImageView
    private lateinit var evBar: SeekBar
    private lateinit var info: TextView
    private var lastUri: Uri? = null
    private val sound = MediaActionSound()
    private var camera: Camera? = null
    private var capture: ImageCapture? = null
    private var focal = 28
    private val prefs by lazy { getSharedPreferences("mono", MODE_PRIVATE) }
    private var raw = false
    private var rawReady = false
    private var quality = 0   // 0 高 1 标准 2 低
    private var busy = false
    private var preset = 0
    private var focusMode = 0   // 0 自动 1 是 1.5m 2 是 3m 3 手动
    private val processor = Executors.newSingleThreadExecutor()
    private lateinit var applyLook: (Int, Int, Int, Int) -> Unit
    private var manual = false
    private var focus = 0f   // 0 = 无穷远，1 = 最近

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) start() else toast("需要相机权限")
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        sound.load(MediaActionSound.SHUTTER_CLICK)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        focal = prefs.getInt("focal", 28); raw = prefs.getBoolean("raw", false); quality = prefs.getInt("quality", 0)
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
        val grid = object : View(this) {
            val p = Paint().apply { color = 0x55FFFFFF; strokeWidth = 2f }
            override fun onDraw(c: Canvas) {
                for (i in 1..2) {
                    c.drawLine(width * i / 3f, 0f, width * i / 3f, height.toFloat(), p)
                    c.drawLine(0f, height * i / 3f, width.toFloat(), height * i / 3f, p)
                }
            }
        }
        grid.visibility = if (prefs.getBoolean("grid", false)) View.VISIBLE else View.GONE
        frame.addView(grid)
        val touch = ExposureView(this, { x, y -> tapFocus(x, y) }, { step ->
            preset = (preset + step + PRESETS.size) % PRESETS.size
            val p = PRESETS[preset].split(",")
            applyLook(p[1].toInt(), p[2].toInt(), p[3].toInt(), p[4].toInt())
            toast(p[0])
        }) { evBar.progress = it }
        frame.addView(touch)
        info = label("—", 12, Color.WHITE).apply { pill() }
        val badge = label("", 12, Color.WHITE).apply { pill() }
        frame.addView(info, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(dp(8), dp(8), 0, 0) })
        frame.addView(badge, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, dp(8), dp(8), 0) })

        val main = panel()
        val sc = slider(main, "反差", 50) { look.contrast = it / 100f; filter.refresh() }
        val sg = slider(main, "银盐颗粒", 35) { look.grain = it / 100f; filter.refresh() }
        val sv = slider(main, "自然暗角", 15) { look.vignette = it / 100f; filter.refresh() }

        val more = panel().apply { visibility = View.GONE }
        evBar = slider(more, "曝光补偿", 50) { p ->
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
        val focalChip = chip("焦段 ${focal}mm") {
            focal = when (focal) { 23 -> 28; 28 -> 35; else -> 23 }
            it.text = "焦段 ${focal}mm"
            applyZoom()
        }
        more.addView(row)

        val names = listOf("自动对焦", "定焦 1.5m", "定焦 3m", "手动对焦")
        focusMode = prefs.getInt("focusMode", 0); manual = focusMode > 0
        val focusBtn = label(names[focusMode], 12, Color.WHITE).apply { pill() }
        press(focusBtn) {
            focusMode = (focusMode + 1) % 4; manual = focusMode > 0
            focusBtn.text = names[focusMode]; applyFocus()
            prefs.edit().putInt("focusMode", focusMode).apply()
        }
        frame.addView(focusBtn, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply { setMargins(dp(8), 0, 0, dp(8)) })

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
        applyLook = { lens, c, g, v -> select(lens); sc.progress = c; sg.progress = g; sv.progress = v }
        applyLook(prefs.getInt("lens", 0), prefs.getInt("c", 52), prefs.getInt("g", 12), prefs.getInt("v", 8))
        val moreBtn = label("更多", 12, Color.WHITE).apply { pill() }
        press(moreBtn) {
            val open = more.visibility == View.GONE
            more.visibility = if (open) View.VISIBLE else View.GONE
            main.visibility = if (open) View.GONE else View.VISIBLE
        }
        frame.addView(moreBtn, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(8), dp(8)) })

        val bottom = FrameLayout(this)
        thumb = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = box(0xFF151517.toInt(), 8) }
        press(thumb) { gallery(0) }
        refreshThumb()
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
        val gear = ImageView(this).apply {
            setImageResource(R.drawable.ic_tune); background = box(0xFF151517.toInt(), 28)
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }
        press(gear) { settings(grid, focalChip) }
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
        pending().listFiles { f -> f.extension == "jpg" }?.forEach { processor.execute { develop(it) } }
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

    private fun slider(root: LinearLayout, title: String, start: Int, change: (Int) -> Unit): SeekBar {
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val value = label("$start", 13, Color.WHITE).apply { gravity = Gravity.END }
        row.addView(label(title, 13, Color.GRAY), LinearLayout.LayoutParams(dp(64), -2))
        val bar = SeekBar(this).apply {
            max = 100; progress = start
            progressTintList = ColorStateList.valueOf(Color.WHITE)
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) { value.text = "$p"; change(p) }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }
        row.addView(bar, LinearLayout.LayoutParams(0, dp(34), 1f))
        row.addView(value, LinearLayout.LayoutParams(dp(32), -2))
        root.addView(row)
        return bar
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
            val provider = future.get()
            rawReady = ImageCapture.getImageCaptureCapabilities(provider.getCameraInfo(CameraSelector.DEFAULT_BACK_CAMERA))
                .supportedOutputFormats.contains(ImageCapture.OUTPUT_FORMAT_RAW_JPEG)
            capture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .apply { if (rawReady && raw) setOutputFormat(ImageCapture.OUTPUT_FORMAT_RAW_JPEG) }.build()
            provider.unbindAll()
            try {
                camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, analysis, capture)
                applyZoom(); applyFocus()
            } catch (e: Exception) {
                if (raw) { raw = false; toast("本机无法同时输出 RAW，已改为 JPG"); start() } else toast("相机启动失败")
            }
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
            .setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, when (focusMode) { 1 -> minOf(nearest, 1 / 1.5f); 2 -> minOf(nearest, 1 / 3f); else -> nearest * focus })
            .build())
    }

    private fun tapFocus(x: Float, y: Float) {
        if (manual) return
        val point = SurfaceOrientedMeteringPointFactory(1f, 1f).createPoint(y, 1 - x)
        camera?.cameraControl?.startFocusAndMetering(FocusMeteringAction.Builder(point).build())
    }

    private fun applyZoom() { camera?.cameraControl?.setZoomRatio(maxOf(1f, focal / 23f)) }

    override fun onKeyDown(code: Int, event: KeyEvent): Boolean {
        if (code != KeyEvent.KEYCODE_VOLUME_DOWN && code != KeyEvent.KEYCODE_VOLUME_UP) return super.onKeyDown(code, event)
        if (event.repeatCount == 0) { sound.play(MediaActionSound.SHUTTER_CLICK); shoot() }
        return true
    }

    override fun onPause() {
        super.onPause()
        prefs.edit().putInt("lens", look.lens).putInt("c", Math.round(look.contrast * 100))
            .putInt("g", Math.round(look.grain * 100)).putInt("v", Math.round(look.vignette * 100)).apply()
    }

    private fun media(name: String, mime: String) = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, name)
        put(MediaStore.Images.Media.MIME_TYPE, mime)
        put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/MonoCamera")
    }

    private fun pending() = File(filesDir, "pending").apply { mkdirs() }

    private fun shoot() {
        val c = capture ?: return
        if (busy) return
        busy = true
        val stamp = System.currentTimeMillis()
        val tag = listOf(stamp, look.lens, Math.round(look.contrast * 100), Math.round(look.grain * 100),
            Math.round(look.vignette * 100), focal).joinToString("_")
        val part = File(pending(), "$tag.part")
        val jpeg = ImageCapture.OutputFileOptions.Builder(part).build()
        val done = object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(r: ImageCapture.OutputFileResults) {
                if (r.savedUri?.scheme == "content") return   // RAW 已直接存入相册
                busy = false
                val file = File(pending(), "$tag.jpg")
                if (part.renameTo(file)) processor.execute { develop(file) }
            }
            override fun onError(e: ImageCaptureException) { busy = false; runOnUiThread { toast("拍摄失败") } }
        }
        if (raw && rawReady) {
            val dng = ImageCapture.OutputFileOptions.Builder(contentResolver,
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, media("MONO_$stamp.dng", "image/x-adobe-dng")).build()
            c.takePicture(dng, jpeg, worker, done)
        } else c.takePicture(jpeg, worker, done)
    }

    private fun develop(file: File) {
        try {
            val x = file.nameWithoutExtension.split("_").map { it.toLong() }
            val shot = Look(x[1].toInt(), x[2] / 100f, x[3] / 100f, x[4] / 100f)
            val bmp = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { d, _, _ ->
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                if (quality == 2) d.setTargetSampleSize(2)
            }
            val gpu = GPUImage(this)
            gpu.setFilter(Mono(shot, 1500f, 2000f))
            val exif = android.media.ExifInterface(file.path)
            val t = exif.getAttributeDouble(android.media.ExifInterface.TAG_EXPOSURE_TIME, 0.0)
            val iso = exif.getAttribute(android.media.ExifInterface.TAG_ISO_SPEED_RATINGS)
            var info = "JIEWAI Mono   ${x[5]}mm"
            if (t > 0 && t < 1) info += "   1/${Math.round(1 / t)}s"
            if (iso != null) info += "   ISO $iso"
            if (save(decorate(gpu.getBitmapWithFilterApplied(bmp), info, x[0], x[5], exif), x[0])) file.delete()
        } catch (e: Throwable) {
            runOnUiThread { toast("处理失败，原片已保留，下次打开重试") }
        }
    }

    // 可选白边框与参数水印
    private fun markStyle() = prefs.getInt("markStyle", if (prefs.getBoolean("mark", false)) 1 else 0)

    // 标志水印：白底栏，左侧标志，竖线，右侧参数与时间
    private fun studio(src: Bitmap, stamp: Long, mm: Long, exif: android.media.ExifInterface): Bitmap {
        val unit = minOf(src.width, src.height) / 100f
        val side = if (prefs.getBoolean("frame", false)) (unit * 4).toInt() else 0
        val foot = (unit * 15).toInt()
        val out = Bitmap.createBitmap(src.width + side * 2, src.height + side + foot, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(Color.WHITE)
        c.drawBitmap(src, side.toFloat(), side.toFloat(), null)
        val top = (out.height - foot).toFloat()
        val logo = BitmapFactory.decodeResource(resources, R.drawable.studio_mark)
        val h = unit * 9.5f
        val w = h * logo.width / logo.height
        val cx = side + unit * 12
        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        c.drawBitmap(logo, null, RectF(cx - w / 2, top + unit * 1.8f, cx + w / 2, top + unit * 1.8f + h), p)
        p.color = 0xFF555555.toInt(); p.textAlign = Paint.Align.CENTER
        p.textSize = unit * 1.7f; p.letterSpacing = 0.12f
        c.drawText("JIEWAISTUDIO", cx, top + unit * 13.6f, p)
        val line = side + unit * 24
        p.color = Color.LTGRAY
        c.drawRect(line, top + unit * 3.5f, line + unit * 0.25f, top + unit * 11.5f, p)

        val parts = mutableListOf("${mm}mm")
        val f = exif.getAttributeDouble(android.media.ExifInterface.TAG_F_NUMBER, 0.0)
        val t = exif.getAttributeDouble(android.media.ExifInterface.TAG_EXPOSURE_TIME, 0.0)
        val iso = exif.getAttribute(android.media.ExifInterface.TAG_ISO_SPEED_RATINGS)
        if (f > 0) parts.add("f/$f")
        if (t > 0) parts.add(if (t < 1) "1/${Math.round(1 / t)}s" else "${Math.round(t)}s")
        if (iso != null) parts.add("ISO$iso")
        p.textAlign = Paint.Align.LEFT; p.letterSpacing = 0f
        p.color = 0xFF222222.toInt(); p.textSize = unit * 3.4f; p.typeface = Typeface.DEFAULT_BOLD
        c.drawText(parts.joinToString("  "), line + unit * 3, top + unit * 7, p)
        p.color = Color.GRAY; p.textSize = unit * 2.7f; p.typeface = Typeface.DEFAULT
        val date = java.text.SimpleDateFormat("yyyy.MM.dd  HH:mm", java.util.Locale.US).format(java.util.Date(stamp))
        c.drawText(date, line + unit * 3, top + unit * 11.5f, p)
        return out
    }

    private fun decorate(src: Bitmap, text: String, stamp: Long, mm: Long, exif: android.media.ExifInterface): Bitmap {
        if (markStyle() == 2) return studio(src, stamp, mm, exif)
        val frame = prefs.getBoolean("frame", false)
        val mark = markStyle() == 1
        if (!frame && !mark) return src
        val unit = minOf(src.width, src.height) / 100f
        val side = if (frame) (unit * 4).toInt() else 0
        val foot = if (frame && mark) (unit * 11).toInt() else side
        val out = Bitmap.createBitmap(src.width + side * 2, src.height + side + foot, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(Color.WHITE)
        c.drawBitmap(src, side.toFloat(), side.toFloat(), null)
        if (mark) {
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = unit * 2.8f; color = if (frame) Color.DKGRAY else Color.WHITE
                if (!frame) setShadowLayer(unit / 2, 0f, 0f, Color.BLACK)
            }
            c.drawText(text, side + if (frame) 0f else unit * 3,
                if (frame) out.height - foot / 2f + unit else out.height - unit * 3, p)
        }
        return out
    }

    private fun save(bitmap: Bitmap, stamp: Long): Boolean {
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, media("MONO_$stamp.jpg", "image/jpeg"))
        val ok = uri != null && contentResolver.openOutputStream(uri)?.use {
            bitmap.compress(Bitmap.CompressFormat.JPEG, intArrayOf(97, 88, 75)[quality], it)
        } == true
        if (!ok && uri != null) contentResolver.delete(uri, null, null)
        runOnUiThread { if (ok) refreshThumb(); toast(if (ok) "已保存到相册" else "保存失败") }
        return ok
    }

    // MARK: 应用内相册
    private fun photos(): List<Uri> {
        val base = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val list = mutableListOf<Uri>()
        contentResolver.query(base, arrayOf("_id"), "relative_path LIKE ? AND mime_type = ?",
            arrayOf("Pictures/MonoCamera%", "image/jpeg"), "_id DESC")?.use {
            while (it.moveToNext()) list.add(Uri.withAppendedPath(base, it.getLong(0).toString()))
        }
        return list
    }

    private fun refreshThumb() {
        val u = photos().firstOrNull()
        if (u == null) thumb.setImageDrawable(null)
        else try { thumb.setImageBitmap(contentResolver.loadThumbnail(u, Size(200, 200), null)) }
        catch (e: java.io.IOException) { thumb.setImageDrawable(null) }
    }

    private fun page() = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
    private fun column() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.BLACK)
        setPadding(dp(16), dp(16), dp(16), dp(16))
    }
    private fun action(t: String, run: () -> Unit) = label(t, 16, Color.WHITE).apply {
        gravity = Gravity.CENTER; background = box(0xFF222224.toInt(), 24)
        setPadding(dp(16), dp(10), dp(16), dp(10)); press(this, run)
    }

    private fun gallery(start: Int) {
        val list = photos()
        if (list.isEmpty()) { toast("还没有照片"); return }
        var i = start.coerceIn(0, list.size - 1)
        val d = page()
        val col = column()
        val count = label("", 14, Color.GRAY).apply { gravity = Gravity.CENTER }
        val img = ImageView(this)
        fun show() { img.setImageURI(list[i]); count.text = "${i + 1} / ${list.size}" }
        var downX = 0f
        img.setOnTouchListener { _, e ->   // 左右滑动翻看
            if (e.action == MotionEvent.ACTION_DOWN) downX = e.x
            if (e.action == MotionEvent.ACTION_UP && kotlin.math.abs(e.x - downX) > dp(48)) {
                i = (i + if (e.x < downX) 1 else -1).coerceIn(0, list.size - 1); show()
            }
            true
        }
        col.addView(count)
        col.addView(img, LinearLayout.LayoutParams(-1, 0, 1f))
        val bar = LinearLayout(this)
        bar.addView(action("返回") { d.dismiss() }, LinearLayout.LayoutParams(0, -2, 1f))
        bar.addView(action("删除") {
            AlertDialog.Builder(this).setMessage("删除这张照片？").setNegativeButton("取消", null)
                .setPositiveButton("删除") { _, _ ->
                    try { contentResolver.delete(list[i], null, null) } catch (e: SecurityException) { toast("无法删除，请到系统相册处理") }
                    d.dismiss(); refreshThumb(); if (photos().isNotEmpty()) gallery(i)
                }.show()
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(12) })
        col.addView(bar)
        show(); d.setContentView(col); d.show()
    }

    // MARK: 设置
    private fun choice(col: LinearLayout, title: String, names: List<String>, current: Int, pick: (Int) -> Unit) {
        col.addView(label(title, 14, Color.GRAY).apply { setPadding(0, dp(18), 0, dp(8)) })
        val row = LinearLayout(this).apply { background = box(0xFF151517.toInt(), 10); setPadding(dp(4), dp(4), dp(4), dp(4)) }
        val items = names.map { label(it, 14, Color.GRAY).apply { gravity = Gravity.CENTER } }
        fun mark(n: Int) = items.forEachIndexed { k, t ->
            t.background = box(if (k == n) Color.WHITE else Color.TRANSPARENT, 8)
            t.setTextColor(if (k == n) Color.BLACK else Color.GRAY)
        }
        items.forEachIndexed { k, t ->
            press(t) { mark(k); pick(k) }
            row.addView(t, LinearLayout.LayoutParams(0, dp(40), 1f))
        }
        mark(current); col.addView(row)
    }

    private fun settings(grid: View, focalChip: TextView) {
        val d = page()
        val col = column()
        col.addView(action("‹ 返回相机") { d.dismiss() })
        val focals = listOf(23, 28, 35)
        choice(col, "主摄默认焦距", focals.map { "${it}mm" }, focals.indexOf(focal)) {
            focal = focals[it]; prefs.edit().putInt("focal", focal).apply()
            focalChip.text = "焦段 ${focal}mm"; applyZoom()
        }
        choice(col, "照片格式", listOf("JPG", "JPG+RAW"), if (raw) 1 else 0) {
            if (it == 1 && !rawReady) toast("本机不支持 RAW，将只保存 JPG")
            raw = it == 1; prefs.edit().putBoolean("raw", raw).apply(); start()
        }
        choice(col, "照片质量", listOf("高", "标准", "低"), quality) { quality = it; prefs.edit().putInt("quality", it).apply() }
        choice(col, "构图网格", listOf("关", "开"), if (grid.visibility == View.VISIBLE) 1 else 0) {
            grid.visibility = if (it == 1) View.VISIBLE else View.GONE
            prefs.edit().putBoolean("grid", it == 1).apply()
        }
        choice(col, "成片白边框", listOf("关", "开"), if (prefs.getBoolean("frame", false)) 1 else 0) {
            prefs.edit().putBoolean("frame", it == 1).apply()
        }
        choice(col, "参数水印", listOf("关", "参数文字", "JIEWAI 标志"), markStyle()) {
            prefs.edit().putInt("markStyle", it).apply()
        }
        col.addView(action("参数预设 ›") { presets(d) }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(24) })
        d.setContentView(ScrollView(this).apply { setBackgroundColor(Color.BLACK); addView(col) })
        d.show()
    }

    // 预设格式：名称,滤镜,反差,颗粒,暗角
    private fun presets(parent: Dialog) {
        val d = page()
        val col = column()
        val mine = prefs.getString("mine", "")!!.split(";").filter { it.isNotEmpty() }
        col.addView(action("‹ 返回") { d.dismiss() })
        col.addView(action("＋ 保存当前参数") {
            val p = "我的预设 ${mine.size + 1},${look.lens},${Math.round(look.contrast * 100)},${Math.round(look.grain * 100)},${Math.round(look.vignette * 100)}"
            prefs.edit().putString("mine", (mine + p).joinToString(";")).apply()
            d.dismiss(); presets(parent)
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        col.addView(label("点「应用到相机」即可直接使用，不用先保存", 13, Color.GRAY).apply { setPadding(0, dp(12), 0, 0) })
        val codes = listOf("STD", "Y48", "R25", "G11")
        for (p in PRESETS + mine) {
            val x = p.split(",")
            val (lens, c, g, v) = x.drop(1).map { it.toInt() }
            val w = WEIGHTS[lens]
            val card = column().apply { background = box(0xFF151517.toInt(), 12) }
            card.addView(label("${x[0]}   ${codes[lens]}", 18, Color.WHITE))
            card.addView(label("反差 $c · 颗粒 $g · 暗角 $v", 15, Color.WHITE))
            card.addView(label("RGB Mixer R:%.2f G:%.2f B:%.2f · Contrast %.2f".format(w[0], w[1], w[2], gain(c / 100f)), 12, Color.GRAY))
            card.addView(action("应用到相机") {
                applyLook(lens, c, g, v); d.dismiss(); parent.dismiss(); toast("已应用：${x[0]}")
            }, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.END; topMargin = dp(8) })
            col.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        }
        d.setContentView(ScrollView(this).apply { setBackgroundColor(Color.BLACK); addView(col) })
        d.show()
    }
}

// 轻点对焦；长按出现小太阳滑块，上下拖动调曝光
class ExposureView(context: android.content.Context, private val focusAt: (Float, Float) -> Unit,
                   private val swipe: (Int) -> Unit,
                   private val exposure: (Int) -> Unit) : View(context) {
    private val d = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFD60A.toInt(); strokeWidth = 1.5f * d }
    private var px = 0f
    private var py = 0f
    private var value = 50
    private var startValue = 50
    private var downY = 0f
    private var downX = 0f
    private var boxOn = false
    private var sliderOn = false
    private val hide = Runnable { boxOn = false; sliderOn = false; invalidate() }
    private val longPress = Runnable {
        sliderOn = true; boxOn = true
        focusAt(px / width, py / height)
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        invalidate()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.action) {
            MotionEvent.ACTION_DOWN -> {
                removeCallbacks(hide)
                downY = e.y; downX = e.x; startValue = value
                if (!sliderOn) { px = e.x; py = e.y; postDelayed(longPress, 450) }
            }
            MotionEvent.ACTION_MOVE -> if (!sliderOn) {
                if (kotlin.math.abs(e.x - downX) > 12 * d || kotlin.math.abs(e.y - downY) > 12 * d) removeCallbacks(longPress)
            } else {
                value = (startValue + (downY - e.y) / (200 * d) * 100).toInt().coerceIn(0, 100)
                exposure(value); invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPress)
                val tap = e.action == MotionEvent.ACTION_UP && e.eventTime - e.downTime < 450
                val dx = e.x - downX
                if (!sliderOn && kotlin.math.abs(dx) > 60 * d && kotlin.math.abs(dx) > 1.5f * kotlin.math.abs(e.y - downY)) {
                    swipe(if (dx < 0) 1 else -1)
                } else if (tap) {   // 轻点：重新对焦，曝光归零
                    px = e.x; py = e.y; boxOn = true; sliderOn = false
                    value = 50; exposure(value)
                    focusAt(px / width, py / height); invalidate()
                }
                postDelayed(hide, if (sliderOn) 3000 else 900)
            }
        }
        return true
    }

    override fun onDraw(c: Canvas) {
        if (!boxOn) return
        val r = 36 * d
        paint.style = Paint.Style.STROKE
        c.drawRect(px - r, py - r, px + r, py + r, paint)
        if (!sliderOn) return
        val x = if (px + r + 40 * d < width) px + r + 22 * d else px - r - 22 * d
        val half = 70 * d
        val sun = py + half - value / 100f * half * 2
        c.drawLine(x, py - half, x, sun - 14 * d, paint)
        c.drawLine(x, sun + 14 * d, x, py + half, paint)
        c.drawCircle(x, sun, 5 * d, paint)
        for (k in 0 until 8) {
            val a = k * Math.PI / 4
            val cos = Math.cos(a).toFloat()
            val sin = Math.sin(a).toFloat()
            c.drawLine(x + cos * 8 * d, sun + sin * 8 * d, x + cos * 11 * d, sun + sin * 11 * d, paint)
        }
    }
}

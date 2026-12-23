package com.example.mono   // 改成你项目里的包名

import android.Manifest
import android.content.ContentValues
import android.graphics.*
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
        preview = GPUImageView(this)
        preview.setScaleType(GPUImage.ScaleType.CENTER_INSIDE)
        preview.setRotation(Rotation.ROTATION_90)
        preview.filter = filter

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(24, 80, 24, 60)
        }
        val w = resources.displayMetrics.widthPixels - 48
        val frame = FrameLayout(this).apply { addView(preview) }
        // 透明层负责点按对焦
        frame.addView(View(this).apply {
            setOnTouchListener { v, e ->
                if (e.action == MotionEvent.ACTION_UP) tapFocus(e.x / v.width, e.y / v.height)
                true
            }
        })
        val h = minOf(w * 4 / 3, resources.displayMetrics.heightPixels / 2)
        root.addView(frame, LinearLayout.LayoutParams(h * 3 / 4, h).apply { gravity = Gravity.CENTER_HORIZONTAL })

        val bar = LinearLayout(this)
        bar.addView(button("28mm") { b ->
            focal = when (focal) { 28 -> 35; 35 -> 50; else -> 28 }
            b.text = "${focal}mm"
            camera?.cameraControl?.setZoomRatio(focal / 24f)   // 按主摄约 24mm 估算
        })
        bar.addView(button("AF") { b ->
            manual = !manual
            b.text = if (manual) "MF" else "AF"
            applyFocus()
        })
        bar.addView(button(LENS_NAMES[look.lens]) { b ->
            look.lens = (look.lens + 1) % 4
            b.text = LENS_NAMES[look.lens]
            filter.refresh()
        })
        root.addView(bar)

        slider(root, "手动对焦 远→近", 0) { focus = it / 100f; if (manual) applyFocus() }
        slider(root, "曝光补偿", 50) { p ->
            camera?.let {
                val r = it.cameraInfo.exposureState.exposureCompensationRange
                it.cameraControl.setExposureCompensationIndex(r.lower + (r.upper - r.lower) * p / 100)
            }
        }
        slider(root, "反差", 50) { look.contrast = it / 100f; filter.refresh() }
        slider(root, "银盐颗粒", 35) { look.grain = it / 100f; filter.refresh() }
        slider(root, "自然暗角", 15) { look.vignette = it / 100f; filter.refresh() }

        val bottom = FrameLayout(this)
        thumb = ImageView(this)
        bottom.addView(thumb, FrameLayout.LayoutParams(140, 140, Gravity.CENTER_VERTICAL))
        bottom.addView(button("●  拍摄") { shoot() }, FrameLayout.LayoutParams(360, 160, Gravity.CENTER))
        root.addView(bottom)
        setContentView(ScrollView(this).apply { setBackgroundColor(Color.BLACK); addView(root) })
        permission.launch(Manifest.permission.CAMERA)
    }

    private fun button(label: String, action: (Button) -> Unit) = Button(this).apply {
        text = label
        setOnClickListener { action(this) }
    }

    private fun slider(root: LinearLayout, title: String, start: Int, change: (Int) -> Unit) {
        root.addView(TextView(this).apply { text = title; setTextColor(Color.GRAY) })
        root.addView(SeekBar(this).apply {
            progress = start
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) = change(p)
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        })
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
            val analysis = ImageAnalysis.Builder().setResolutionSelector(size).build()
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
            if (ok) thumb.setImageBitmap(Bitmap.createScaledBitmap(bitmap, 150, 200, true))
            toast(if (ok) "已保存到相册" else "保存失败")
        }
    }
}

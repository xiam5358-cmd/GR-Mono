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
uniform vec2 gcells, crop;
float hash(vec2 p) { return fract(sin(dot(p + seed, vec2(12.9898, 78.233))) * 43758.5453); }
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
  vec2 q = textureCoordinate * gcells;
  vec2 i = floor(q), w = smoothstep(0.0, 1.0, fract(q));
  float n = mix(mix(hash(i), hash(i + vec2(1.0, 0.0)), w.x), mix(hash(i + vec2(0.0, 1.0)), hash(i + vec2(1.0)), w.x), w.y);
  g += (n - 0.5) * grain * 0.34 * (1.0 - 0.85 * abs(2.0 * g - 1.0));
  float d = length((textureCoordinate - vec2(0.5)) / crop);
  g *= 1.0 - vignette * smoothstep(0.18, 0.72, d);
  gl_FragColor = vec4(vec3(g), 1.0);
}
"""

fun gain(c: Float) = Math.pow(2.0, (c - .4) * 2.2).toFloat()

// 名称,滤镜,反差,颗粒,暗角
val PRESETS = listOf("日常 · 纯净,0,52,12,8", "街头 · 高反差,2,72,38,25",
    "人像 · 通透,1,58,18,15", "建筑 · 层次,3,62,24,18",
    "夜色 · 浓黑,0,68,45,35", "雾感 · 柔灰,1,32,20,8", "胶片 · 粗颗粒,0,60,85,22",
    "强光 · 硬调,2,88,30,15", "静物 · 细腻,3,48,8,10", "复古 · 暗角,1,55,40,60")
val FRAMES = listOf("无", "胶片", "黑边", "白边")

// 胶片齿孔，预览和成片共用；竖图画在左右，横图画在上下
fun sprockets(c: Canvas, w: Int, h: Int, band: Float) {
    val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE8E8E8.toInt() }
    val tall = h >= w
    val len = (if (tall) h else w).toFloat()
    val step = band * 1.1f
    var pos = step * .3f
    while (pos < len) {
        for (edge in listOf(band * .25f, (if (tall) w else h) - band * .75f)) {
            val r = if (tall) RectF(edge, pos, edge + band * .5f, pos + step * .55f)
                    else RectF(pos, edge, pos + step * .55f, edge + band * .5f)
            c.drawRoundRect(r, band * .1f, band * .1f, p)
        }
        pos += step
    }
}

data class Look(var lens: Int = 0, var contrast: Float = .5f, var grain: Float = .35f, var vignette: Float = .15f, var size: Float = .3f)

val RATIOS = listOf("全屏" to 0f, "4:3" to 4f / 3, "3:2" to 1.5f, "16:9" to 16f / 9, "2.35:1" to 1 / 2.35f, "1:1" to 1f)

val LENS_NAMES = listOf("标准", "黄滤", "红滤", "绿滤")
val WEIGHTS = listOf(floatArrayOf(.30f, .59f, .11f), floatArrayOf(.55f, .45f, 0f),
    floatArrayOf(1f, 0f, 0f), floatArrayOf(.20f, .70f, .10f))

// 预览和成片共用同一个着色器
class Mono(private val look: Look, private val cellX: Float, private val cellY: Float) :
    GPUImageFilter(NO_FILTER_VERTEX_SHADER, SHADER) {
    var cropX = 1f
    var cropY = 1f
    private val locations = HashMap<String, Int>()
    override fun onInitialized() {
        super.onInitialized()
        for (n in listOf("weights", "cells", "gcells", "crop", "contrast", "grain", "vignette", "seed"))
            locations[n] = GLES20.glGetUniformLocation(program, n)
        refresh()
    }
    private fun loc(n: String) = locations[n] ?: -1
    fun refresh() {
        setFloatVec3(loc("weights"), WEIGHTS[look.lens])
        setFloatVec2(loc("cells"), floatArrayOf(cellX, cellY))
        val k = .7f + look.size * 2.8f
        setFloatVec2(loc("gcells"), floatArrayOf(cellX / k, cellY / k))
        setFloatVec2(loc("crop"), floatArrayOf(cropX, cropY))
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
    private val pool by lazy {
        android.media.SoundPool.Builder().setMaxStreams(3).setAudioAttributes(android.media.AudioAttributes.Builder()
            .setUsage(android.media.AudioAttributes.USAGE_MEDIA).build()).build()
    }
    private var shutterId = 0
    private var tickId = 0
    private var zoom = 28 / 23f
    private var zoomBar: ZoomBar? = null
    private fun tick() { if (prefs.getBoolean("sound", true)) pool.play(tickId, .6f, .6f, 0, 0, 1f) }
    private fun setZoom(z: Float) {
        val state = camera?.cameraInfo?.zoomState?.value
        zoom = z.coerceIn(maxOf(.5f, state?.minZoomRatio ?: 1f), minOf(5f, state?.maxZoomRatio ?: 5f))
        camera?.cameraControl?.setZoomRatio(zoom)
        zoomBar?.show(zoom, state?.minZoomRatio ?: 1f)
    }
    private var camera: Camera? = null
    private var capture: ImageCapture? = null
    private var focal = 28
    private val prefs by lazy { getSharedPreferences("mono", MODE_PRIVATE) }
    private var raw = false
    private var rawReady = false
    private var quality = 0   // 0 高 1 标准 2 低
    private var busy = false
    private var ratio = 0f   // 高/宽，0 为全屏
    private var shotRatio = 4000 / 3
    private var cropW = 1f
    private var cropH = 1f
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
        shutterId = pool.load(this, R.raw.shutter, 1); tickId = pool.load(this, R.raw.tick, 1)
        volumeControlStream = android.media.AudioManager.STREAM_MUSIC
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        focal = prefs.getInt("focal", 28); raw = prefs.getBoolean("raw", false); quality = prefs.getInt("quality", 0)
        preview = GPUImageView(this)
        preview.setScaleType(GPUImage.ScaleType.CENTER_CROP)
        preview.setRotation(Rotation.ROTATION_90)
        preview.filter = filter

        // 取景框固定 3:4
        val frame = object : FrameLayout(this) {
            override fun onMeasure(ws: Int, hs: Int) {
                var w = MeasureSpec.getSize(ws)
                var h = w * 4 / 3
                if (h > MeasureSpec.getSize(hs)) { h = MeasureSpec.getSize(hs); w = h * 3 / 4 }
                if (ratio == 0f) { w = MeasureSpec.getSize(ws); h = MeasureSpec.getSize(hs) }
                else { h = (w * ratio).toInt(); if (h > MeasureSpec.getSize(hs)) { h = MeasureSpec.getSize(hs); w = (h / ratio).toInt() } }
                val r = h.toFloat() / w
                val fx = minOf(1f, 4f / 3 / r); val fy = minOf(1f, r * 3 / 4)
                if (fx != cropW || fy != cropH) { cropW = fx; cropH = fy; post { filter.cropX = fy; filter.cropY = fx; filter.refresh() } }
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
        val touch = ExposureView(this, { x, y -> tapFocus(.5f + (x - .5f) * cropW, .5f + (y - .5f) * cropH) }, { step ->
            preset = (preset + step + PRESETS.size) % PRESETS.size
            val p = PRESETS[preset].split(",")
            applyLook(p[1].toInt(), p[2].toInt(), p[3].toInt(), p[4].toInt())
            toast(p[0])
        }) { evBar.progress = it }
        touch.onPinch = { setZoom(zoom * it) }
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

        val film = object : View(this) {
            override fun onDraw(c: Canvas) {
                val style = frameStyle()
                if (style == 0) return
                val band = width * (if (style == 1) .09f else .035f)
                val p = Paint().apply { color = if (style == 3) Color.WHITE else Color.BLACK; this.style = Paint.Style.STROKE; strokeWidth = band * 2 }
                if (style == 1) {
                    p.style = Paint.Style.FILL
                    c.drawRect(0f, 0f, band, height.toFloat(), p)
                    c.drawRect(width - band, 0f, width.toFloat(), height.toFloat(), p)
                    sprockets(c, width, height, band)
                } else c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), p)
            }
        }
        frame.addView(film, 2)
        val filmBtn = label("边框 ${FRAMES[frameStyle()]}", 12, Color.WHITE).apply { pill() }
        press(filmBtn) {
            val next = (frameStyle() + 1) % 4
            prefs.edit().putInt("frameStyle", next).apply()
            filmBtn.text = "边框 ${FRAMES[next]}"; film.invalidate()
        }
        frame.addView(filmBtn, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { setMargins(0, 0, 0, dp(8)) })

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
        press(thumb) { if (waiting() != null) review() else gallery(0) }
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
            (ring.getTag() as? Runnable)?.run()
            click()
            preview.alpha = 0f
            preview.animate().alpha(1f).setDuration(180).start()
            shoot()
        }
        ring.setOnTouchListener { v, e ->
            val down = e.action == MotionEvent.ACTION_DOWN
            if (down) v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            if (down || e.action == MotionEvent.ACTION_UP || e.action == MotionEvent.ACTION_CANCEL) {
                shutter.animate().scaleX(if (down) .78f else 1f).scaleY(if (down) .78f else 1f).setDuration(if (down) 60L else 280L)
                    .setInterpolator(android.view.animation.OvershootInterpolator(if (down) 0f else 4f)).start()
                v.animate().scaleX(if (down) 1.08f else 1f).scaleY(if (down) 1.08f else 1f).setDuration(120).start()
            }
            false
        }
        val gear = ImageView(this).apply {
            setImageResource(R.drawable.ic_tune); background = box(0xFF151517.toInt(), 28)
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }
        press(gear) { settings(grid, focalChip) { film.invalidate(); filmBtn.text = "边框 ${FRAMES[frameStyle()]}" } }
        bottom.addView(thumb, FrameLayout.LayoutParams(dp(52), dp(52), Gravity.CENTER_VERTICAL or Gravity.START).apply { marginStart = dp(16) })
        bottom.addView(ring, FrameLayout.LayoutParams(dp(76), dp(76), Gravity.CENTER))
        bottom.addView(gear, FrameLayout.LayoutParams(dp(52), dp(52), Gravity.CENTER_VERTICAL or Gravity.END).apply { marginEnd = dp(16) })

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.BLACK)
            setPadding(dp(8), dp(8), dp(8), dp(12))
        }
        for (v in listOf(info, badge, moreBtn, focusBtn, filmBtn)) frame.removeView(v)
        look.size = prefs.getInt("s", 30) / 100f
        fun glassBg(r: Int) = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0x66707075, 0x8C101012.toInt())).apply { cornerRadius = dp(r).toFloat(); setStroke(dp(1), 0x40FFFFFF) }
        val holder = FrameLayout(this).apply { addView(frame, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER)) }
        var ratioIndex = prefs.getInt("ratio", 0)
        fun applyRatio() {
            ratio = RATIOS[ratioIndex].second
            if (ratio == 0f) holder.setPadding(0, 0, 0, 0) else holder.setPadding(0, dp(84), 0, dp(170))
            frame.requestLayout()
        }
        val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; background = glassBg(22); setPadding(dp(6), 0, dp(6), 0) }
        val ratioBtn = label(RATIOS[ratioIndex].first, 12, Color.WHITE).apply { pill() }
        for (v in listOf(info, focusBtn, filmBtn, ratioBtn)) v.apply { background = null; setTextColor(Color.WHITE); maxLines = 1 }
        top.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
        top.addView(focusBtn); top.addView(filmBtn); top.addView(ratioBtn)
        top.isBaselineAligned = false
        for (v in listOf(info, focusBtn, filmBtn, ratioBtn)) {
            v.setPadding(dp(8), 0, dp(8), 0); v.gravity = Gravity.CENTER
            v.layoutParams = LinearLayout.LayoutParams(if (v == info) 0 else -2, -1, if (v == info) 1f else 0f)
        }
        ratioBtn.text = if (ratioIndex == 0) "比例" else "比例 ${RATIOS[ratioIndex].first}"
        val menu = LinearLayout(this).apply { background = glassBg(20); visibility = View.GONE }
        var openMenu: View? = null
        val closeMenu = Runnable { menu.visibility = View.GONE; openMenu = null }
        fun dropdown(anchor: View, items: List<String>, current: Int, choose: (Int) -> Unit) {
            menu.removeCallbacks(closeMenu); tick()
            if (openMenu == anchor) { closeMenu.run(); return }
            openMenu = anchor; menu.removeAllViews()
            items.forEachIndexed { k, name ->
                val t = label(name, 13, if (k == current) 0xFFFFD60A.toInt() else Color.WHITE).apply { gravity = Gravity.CENTER }
                press(t) { choose(k); tick(); closeMenu.run() }
                menu.addView(t, LinearLayout.LayoutParams(0, dp(42), 1f))
            }
            menu.visibility = View.VISIBLE; fadeIn(menu); menu.postDelayed(closeMenu, 4000)
        }
        press(ratioBtn) {
            val list = RATIOS.drop(1)
            dropdown(ratioBtn, list.map { it.first }, ratioIndex - 1) { k ->
                ratioIndex = if (ratioIndex == k + 1) 0 else k + 1   // 再点一次已选比例：铺满屏幕
                prefs.edit().putInt("ratio", ratioIndex).apply(); applyRatio()
                ratioBtn.text = if (ratioIndex == 0) "比例" else "比例 ${RATIOS[ratioIndex].first}"
            }
        }
        press(filmBtn) {
            dropdown(filmBtn, FRAMES, frameStyle()) { k ->
                prefs.edit().putInt("frameStyle", k).apply(); filmBtn.text = "边框 ${FRAMES[k]}"; film.invalidate()
            }
        }

        // 参数面板：选项 + 液态滑块
        val adjust = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = glassBg(28); visibility = View.GONE
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        var param = 0
        val autoHide = Runnable { adjust.visibility = View.GONE }
        fun keepOpen() { adjust.removeCallbacks(autoHide); adjust.postDelayed(autoHide, 5000) }
        val slide = GlassSlider(this) { v ->
            keepOpen()
            when (param) {
                0 -> sc.progress = v
                1 -> sg.progress = v
                2 -> { look.size = v / 100f; filter.refresh() }
                else -> sv.progress = v
            }
        }
        val names2 = listOf("反差", "颗粒", "颗粒大小", "暗角", "滤镜")
        val params = LinearLayout(this)
        val paramViews = mutableListOf<TextView>()
        fun pick(k: Int) {
            param = k
            paramViews.forEachIndexed { n, t -> t.setTextColor(if (n == k) 0xFFFFD60A.toInt() else Color.LTGRAY) }
            tabs.visibility = if (k == 4) View.VISIBLE else View.GONE
            slide.visibility = if (k == 4) View.GONE else View.VISIBLE
            if (k < 4) slide.set(Math.round(listOf(look.contrast, look.grain, look.size, look.vignette)[k] * 100))
        }
        names2.forEachIndexed { k, n ->
            val t = label(n, 13, Color.LTGRAY).apply { gravity = Gravity.CENTER }
            press(t) { pick(k); keepOpen(); tick() }
            paramViews.add(t); params.addView(t, LinearLayout.LayoutParams(0, dp(34), 1f))
        }
        adjust.addView(params)
        adjust.addView(slide, LinearLayout.LayoutParams(-1, dp(76)))
        adjust.addView(tabs); adjust.addView(more)
        fun syncManual() { more.visibility = if (focusMode == 3) View.VISIBLE else View.GONE }
        syncManual()
        press(focusBtn) {
            dropdown(focusBtn, names, focusMode) { k ->
                focusMode = k; manual = k > 0; focusBtn.text = names[k]; applyFocus(); syncManual()
                if (k == 3) adjust.visibility = View.VISIBLE
                prefs.edit().putInt("focusMode", k).apply()
            }
        }

        val strip = LinearLayout(this)
        val scroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val pillView = View(this).apply { background = box(0x40FFFFFF, 20, 0x80FFFFFF.toInt()) }
        val wrap = FrameLayout(this)
        wrap.addView(pillView, FrameLayout.LayoutParams(0, dp(38), Gravity.CENTER_VERTICAL))
        wrap.addView(strip); scroll.addView(wrap)
        fun glide(target: View) {
            val fromX = pillView.translationX; val fromW = pillView.width
            android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 340
                interpolator = android.view.animation.OvershootInterpolator(1.4f)
                addUpdateListener {
                    val a = it.animatedValue as Float
                    pillView.translationX = fromX + (target.left - fromX) * a
                    pillView.layoutParams = pillView.layoutParams.apply { width = (fromW + (target.width - fromW) * a).toInt() }
                    pillView.scaleY = 1f - .25f * maxOf(0f, kotlin.math.sin(a * 3.14f))
                }
                start()
            }
        }
        val grainChip = label("银盐颗粒", 15, Color.WHITE).apply { setPadding(dp(14), dp(10), dp(14), dp(10)) }
        press(grainChip) {
            tick(); glide(grainChip); adjust.visibility = View.VISIBLE; pick(1); fadeIn(adjust); keepOpen()
        }
        strip.addView(grainChip)
        ring.tag = autoHide
        var current = -1
        val chips = PRESETS.mapIndexed { n, p ->
            val x = p.split(",")
            label(x[0].substringAfter("· "), 15, Color.LTGRAY).apply {
                gravity = Gravity.CENTER; setPadding(dp(14), dp(10), dp(14), dp(10))
                press(this) {
                    tick(); glide(this); keepOpen()
                    if (current == n && adjust.visibility == View.VISIBLE) adjust.visibility = View.GONE
                    else {
                        if (current != n) applyLook(x[1].toInt(), x[2].toInt(), x[3].toInt(), x[4].toInt())
                        adjust.visibility = View.VISIBLE; pick(if (x[3].toInt() >= 60) 1 else 0); fadeIn(adjust)
                    }
                }
                strip.addView(this)
            }
        }
        fun markStrip(values: List<Int>) {
            val k = PRESETS.indexOfFirst { p -> p.split(",").drop(1).map { it.toInt() } == values }
            if (k >= 0) { preset = k; current = k }
            chips.forEachIndexed { n, t ->
                t.setTextColor(if (n == current) 0xFFFFD60A.toInt() else Color.LTGRAY)
                t.typeface = if (n == current) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }
            if (k >= 0) scroll.post { glide(chips[k]); scroll.smoothScrollTo(chips[k].left - scroll.width / 2 + chips[k].width / 2, 0) }
        }
        val base = applyLook
        applyLook = { l, c, g, v ->
            look.size = if (g >= 60) .65f else .3f
            base(l, c, g, v); filter.refresh(); markStrip(listOf(l, c, g, v)); pick(param)
        }
        markStrip(listOf(look.lens, Math.round(look.contrast * 100), Math.round(look.grain * 100), Math.round(look.vignette * 100)))
        pick(1)

        val dock = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = glassBg(34); setPadding(dp(8), dp(4), dp(8), dp(4)) }
        dock.addView(scroll)
        dock.addView(bottom, LinearLayout.LayoutParams(-1, dp(92)))
        val lower = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        lower.addView(adjust, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        val bar = ZoomBar(this) { target ->
            tick()
            android.animation.ValueAnimator.ofFloat(zoom, target).apply {
                duration = 280; addUpdateListener { setZoom(it.animatedValue as Float) }; start()
            }
        }
        zoomBar = bar
        lower.addView(bar, LinearLayout.LayoutParams(dp(230), dp(46)).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(6) })
        lower.addView(dock)
        val screen = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        screen.addView(holder, FrameLayout.LayoutParams(-1, -1))
        screen.addView(top, FrameLayout.LayoutParams(-1, dp(44), Gravity.TOP).apply { setMargins(dp(8), dp(36), dp(8), 0) })
        screen.addView(menu, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { setMargins(dp(8), dp(86), dp(8), 0) })
        screen.addView(lower, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(dp(8), 0, dp(8), dp(10)) })
        applyRatio()
        if (android.os.Build.VERSION.SDK_INT >= 28)
            window.attributes = window.attributes.apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES }
        setContentView(screen)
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
                view.animate().scaleX(if (down) .88f else 1f).scaleY(if (down) .88f else 1f)
                    .alpha(if (down) .75f else 1f).setDuration(if (down) 80L else 250L)
                    .setInterpolator(android.view.animation.OvershootInterpolator(if (down) 0f else 3f)).start()
            false
        }
        v.setOnClickListener { action() }
    }

    private fun slider(root: LinearLayout, title: String, start: Int, change: (Int) -> Unit): SeekBar {
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val value = label("$start", 13, Color.WHITE).apply { gravity = Gravity.END }
        row.addView(label(title, 13, Color.GRAY).apply { setSingleLine() }, LinearLayout.LayoutParams(dp(72), -2))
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

    private fun applyZoom() = setZoom(focal / 23f)

    override fun onKeyDown(code: Int, event: KeyEvent): Boolean {
        if (code != KeyEvent.KEYCODE_VOLUME_DOWN && code != KeyEvent.KEYCODE_VOLUME_UP) return super.onKeyDown(code, event)
        if (event.repeatCount == 0) { click(); shoot() }
        return true
    }

    override fun onPause() {
        super.onPause()
        prefs.edit().putInt("lens", look.lens).putInt("c", Math.round(look.contrast * 100))
            .putInt("g", Math.round(look.grain * 100)).putInt("v", Math.round(look.vignette * 100)).putInt("s", Math.round(look.size * 100)).apply()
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
        shotRatio = (preview.height * 1000L / maxOf(1, preview.width)).toInt()
        val tag = listOf(stamp, look.lens, Math.round(look.contrast * 100), Math.round(look.grain * 100),
            Math.round(look.vignette * 100), Math.round(zoom * 23), Math.round(look.size * 100), shotRatio).joinToString("_")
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
            val shot = Look(x[1].toInt(), x[2] / 100f, x[3] / 100f, x[4] / 100f, x.getOrElse(6) { 30L } / 100f)
            val full = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { d, _, _ ->
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                if (quality == 2) d.setTargetSampleSize(2)
            }
            val r = x.getOrElse(7) { 1333L } / 1000f
            val tall = full.height.toFloat() / full.width
            val cw = if (r > tall) (full.height / r).toInt() else full.width
            val ch = if (r > tall) full.height else (full.width * r).toInt()
            val bmp = Bitmap.createBitmap(full, (full.width - cw) / 2, (full.height - ch) / 2, cw, ch)
            val gpu = GPUImage(this)
            gpu.setFilter(Mono(shot, 1500f * cw / full.width, 2000f * ch / full.height))
            val exif = android.media.ExifInterface(file.path)
            val t = exif.getAttributeDouble(android.media.ExifInterface.TAG_EXPOSURE_TIME, 0.0)
            val iso = exif.getAttribute(android.media.ExifInterface.TAG_ISO_SPEED_RATINGS)
            var info = "JIEWAI Mono   ${x[5]}mm"
            if (t > 0 && t < 1) info += "   1/${Math.round(1 / t)}s"
            if (iso != null) info += "   ISO $iso"
            if (save(decorate(border(gpu.getBitmapWithFilterApplied(bmp)), info, x[0], x[5], exif), x[0])) file.delete()
        } catch (e: Throwable) {
            runOnUiThread { toast("处理失败，原片已保留，下次打开重试") }
        }
    }

    // 可选白边框与参数水印
    override fun onWindowFocusChanged(focus: Boolean) {
        super.onWindowFocusChanged(focus)
        if (focus) window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
    }

    private fun click() { if (prefs.getBoolean("sound", true)) pool.play(shutterId, 1f, 1f, 1, 0, 1f) }
    private fun frameStyle() = prefs.getInt("frameStyle", 0)

    private fun border(src: Bitmap): Bitmap {
        val style = frameStyle()
        if (style != 1 && style != 2) return src
        val tall = src.height >= src.width
        val band = minOf(src.width, src.height) * (if (style == 1) .09f else .04f)
        val dx = if (tall || style == 2) band.toInt() else (band * .3f).toInt()
        val dy = if (!tall || style == 2) band.toInt() else (band * .3f).toInt()
        val out = Bitmap.createBitmap(src.width + dx * 2, src.height + dy * 2, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(Color.BLACK)
        c.drawBitmap(src, dx.toFloat(), dy.toFloat(), null)
        if (style == 1) sprockets(c, out.width, out.height, band)
        return out
    }

    private fun markStyle() = prefs.getInt("markStyle", if (prefs.getBoolean("mark", false)) 1 else 0)

    // 标志水印：白底栏，左侧标志，竖线，右侧参数与时间
    private fun studio(src: Bitmap, stamp: Long, mm: Long, exif: android.media.ExifInterface): Bitmap {
        val unit = minOf(src.width, src.height) / 100f
        val side = if ((frameStyle() == 3)) (unit * 4).toInt() else 0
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
        val frame = (frameStyle() == 3)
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
        if (prefs.getBoolean("review", true)) {
            val dir = File(filesDir, "review").apply { mkdirs() }
            val part = File(dir, "$stamp.part")
            val done = part.outputStream().use {
                bitmap.compress(Bitmap.CompressFormat.JPEG, intArrayOf(97, 88, 75)[quality], it)
            } && part.renameTo(File(dir, "$stamp.jpg"))
            if (done) runOnUiThread { refreshThumb(); toast("已拍摄，待挑选 ${waitingList().size} 张") }
            return done
        }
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
        waiting()?.let {
            thumb.setImageBitmap(BitmapFactory.decodeFile(it.path, BitmapFactory.Options().apply { inSampleSize = 16 }))
            return
        }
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
        lateinit var img: ZoomView
        fun show() { img.reset(); img.load(list[i]); count.text = "${i + 1} / ${list.size}" }
        img = ZoomView(this) { step -> i = (i + step).coerceIn(0, list.size - 1); show() }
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
    private var reviewing = false
    private fun waitingList() = File(filesDir, "review").listFiles { f -> f.extension == "jpg" }
        ?.sortedByDescending { it.name } ?: emptyList()
    private fun waiting() = waitingList().firstOrNull()

    private fun export(file: File): Boolean {
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            media("MONO_${file.nameWithoutExtension}.jpg", "image/jpeg")) ?: return false
        val ok = try {
            contentResolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } } != null
        } catch (e: java.io.IOException) { false }
        if (ok) file.delete() else contentResolver.delete(uri, null, null)
        return ok
    }

    // 挑片：左右滑动翻看，逐张保存或删除
    private fun review(start: Int = 0) {
        if (reviewing || isFinishing) return
        val list = waitingList()
        if (list.isEmpty()) return
        var i = start.coerceIn(0, list.size - 1)
        reviewing = true
        val d = page()
        val col = column()
        val count = label("", 14, Color.GRAY).apply { gravity = Gravity.CENTER }
        lateinit var img: ZoomView
        fun show() {
            img.reset(); img.load(Uri.fromFile(list[i]))
            count.text = "待挑选 ${i + 1} / ${list.size}   左右滑动 · 双指缩放"
        }
        img = ZoomView(this) { step -> i = (i + step).coerceIn(0, list.size - 1); show() }
        col.addView(count)
        col.addView(img, LinearLayout.LayoutParams(-1, 0, 1f))
        fun close() { reviewing = false; d.dismiss(); refreshThumb() }
        fun next() { close(); review(i) }
        val bar = LinearLayout(this)
        bar.addView(action("返回") { close() }, LinearLayout.LayoutParams(0, -2, 1f))
        bar.addView(action("删除") {
            AlertDialog.Builder(this).setMessage("删除这张照片？").setNegativeButton("取消", null)
                .setPositiveButton("删除") { _, _ -> list[i].delete(); next() }.show()
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
        bar.addView(action("保存到相册") {
            if (export(list[i])) { toast("已保存到相册"); next() } else toast("保存失败，照片仍保留")
        }, LinearLayout.LayoutParams(0, -2, 1.6f).apply { marginStart = dp(8) })
        col.addView(bar)
        col.addView(action("查看已保存的照片") { close(); gallery(0) },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        d.setOnCancelListener { reviewing = false; refreshThumb() }
        show(); d.setContentView(col); d.show()
    }

    // MARK: 毛玻璃面板
    private class Sheet(val dialog: Dialog, val view: LinearLayout, val body: LinearLayout) {
        fun close(after: () -> Unit = {}) {
            view.animate().translationY(view.height.toFloat()).setDuration(220)
                .withEndAction { dialog.dismiss(); after() }.start()
        }
    }

    private fun glass(): Sheet {
        val d = Dialog(this, android.R.style.Theme_Translucent_NoTitleBar)
        val view = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(12), dp(24))
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xB3666668.toInt(), 0xD91C1C1E.toInt())).apply {
                cornerRadius = dp(36).toFloat(); setStroke(dp(1), 0x66FFFFFF)
            }
        }
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val sheet = Sheet(d, view, body)
        // 白色把手：点一下或下滑收起
        val handle = FrameLayout(this).apply {
            addView(View(this@MainActivity).apply { background = box(0xAAFFFFFF.toInt(), 3) },
                FrameLayout.LayoutParams(dp(44), dp(5), Gravity.CENTER))
        }
        var downY = 0f
        handle.setOnTouchListener { v, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downY = e.rawY
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    v.animate().scaleX(1.25f).setDuration(80).start()
                }
                MotionEvent.ACTION_MOVE -> view.translationY = maxOf(0f, e.rawY - downY)
                MotionEvent.ACTION_UP -> {
                    v.animate().scaleX(1f).setDuration(80).start()
                    val moved = e.rawY - downY
                    if (moved < dp(8) || moved > dp(60)) sheet.close()
                    else view.animate().translationY(0f).setDuration(150).start()
                }
                MotionEvent.ACTION_CANCEL -> view.animate().translationY(0f).setDuration(150).start()
            }
            true
        }
        view.addView(handle, LinearLayout.LayoutParams(-1, dp(32)))
        view.addView(body)
        d.setContentView(view)
        d.window?.apply {
            setLayout(-1, -2); setGravity(Gravity.BOTTOM)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(.1f)
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                attributes = attributes.apply { blurBehindRadius = 40 }
            }
        }
        view.translationY = resources.displayMetrics.heightPixels.toFloat()
        d.show()
        view.post {
            view.translationY = view.height.toFloat()
            view.animate().translationY(0f).setDuration(320)
                .setInterpolator(android.view.animation.DecelerateInterpolator(2f)).start()
        }
        return sheet
    }

    private fun fadeIn(v: View) {
        v.alpha = 0f; v.scaleX = .94f; v.scaleY = .94f
        v.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(200).start()
    }

    private class Option(val title: String, val names: List<String>,
                         val current: () -> Int, val pick: (Int) -> Unit)

    private fun settings(grid: View, focalChip: TextView, onFrame: () -> Unit) {
        fun flag(title: String, key: String, def: Boolean, after: () -> Unit = {}) =
            Option(title, listOf("关", "开"), { if (prefs.getBoolean(key, def)) 1 else 0 }) {
                prefs.edit().putBoolean(key, it == 1).apply(); after()
            }
        val focals = listOf(23, 28, 35)
        val options = listOf(
            Option("默认焦距", focals.map { "${it}mm" }, { focals.indexOf(focal) }) {
                focal = focals[it]; prefs.edit().putInt("focal", focal).apply()
                focalChip.text = "焦段 ${focal}mm"; applyZoom()
            },
            Option("格式", listOf("JPG", "+RAW"), { if (raw) 1 else 0 }) {
                if (it == 1 && !rawReady) toast("本机不支持 RAW")
                else if (raw != (it == 1)) { raw = it == 1; prefs.edit().putBoolean("raw", raw).apply(); start() }
            },
            Option("质量", listOf("高", "标准", "低"), { quality }) { quality = it; prefs.edit().putInt("quality", it).apply() },
            flag("网格", "grid", false) { grid.visibility = if (prefs.getBoolean("grid", false)) View.VISIBLE else View.GONE },
            Option("边框", FRAMES, { frameStyle() }) { prefs.edit().putInt("frameStyle", it).apply(); onFrame() },
            Option("水印", listOf("关", "文字", "标志"), { markStyle() }) { prefs.edit().putInt("markStyle", it).apply() },
            flag("先存App", "review", true),
            flag("快门声", "sound", true))
        val sheet = glass()

        fun circle(text: String, size: Int, tap: () -> Unit) = label(text, 15, Color.WHITE).apply {
            gravity = Gravity.CENTER; background = box(0x80000000.toInt(), size / 2)
            press(this, tap)
        }

        fun main() {
            sheet.body.removeAllViews()
            var row = LinearLayout(this)
            for (n in 0..options.size) {
                if (n % 3 == 0) { row = LinearLayout(this); sheet.body.addView(row) }
                val o = options.getOrNull(n)
                val cell = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
                val button = circle(o?.let { it.names[it.current()] } ?: "${PRESETS.size}款", 72) {
                    if (o == null) sheet.close { presets() } else detail(sheet, o, ::main)
                }
                cell.addView(button, LinearLayout.LayoutParams(dp(72), dp(72)))
                cell.addView(label(o?.title ?: "参数预设", 13, Color.WHITE).apply {
                    gravity = Gravity.CENTER; setPadding(0, dp(6), 0, 0)
                }, LinearLayout.LayoutParams(-1, -2))
                row.addView(cell, LinearLayout.LayoutParams(0, -2, 1f).apply { bottomMargin = dp(14) })
            }
            fadeIn(sheet.body)
        }
        main()
    }

    // 二级面板：返回、标题、当前值、一排选项
    private fun detail(sheet: Sheet, o: Option, back: () -> Unit) {
        sheet.body.removeAllViews()
        val head = FrameLayout(this)
        head.addView(label("‹", 26, Color.WHITE).apply {
            gravity = Gravity.CENTER; background = box(0x80000000.toInt(), 22); press(this, back)
        }, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.START))
        head.addView(label(o.title, 16, Color.WHITE), FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        sheet.body.addView(head)
        val big = label(o.names[o.current()], 34, Color.WHITE).apply { gravity = Gravity.CENTER; setPadding(0, dp(8), 0, dp(14)) }
        sheet.body.addView(big)
        val row = LinearLayout(this)
        val items = mutableListOf<TextView>()
        fun mark() = items.forEachIndexed { k, t -> t.setTextColor(if (k == o.current()) 0xFFFFD60A.toInt() else Color.WHITE) }
        o.names.forEachIndexed { k, name ->
            val t = label(name, 17, Color.WHITE).apply { gravity = Gravity.CENTER }
            press(t) { o.pick(k); big.text = o.names[o.current()]; mark(); fadeIn(big) }
            items.add(t)
            row.addView(t, LinearLayout.LayoutParams(0, dp(56), 1f))
        }
        mark()
        sheet.body.addView(row)
        fadeIn(sheet.body)
    }

    // 预设格式：名称,滤镜,反差,颗粒,暗角
    private fun presets() {
        val sheet = glass()
        val mine = prefs.getString("mine", "")!!.split(";").filter { it.isNotEmpty() }
        val codes = listOf("STD", "Y48", "R25", "G11")
        sheet.body.addView(label("参数预设", 17, Color.WHITE).apply { gravity = Gravity.CENTER; setPadding(0, 0, 0, dp(10)) })
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var row = LinearLayout(this)
        val all = PRESETS + mine
        for (n in 0..all.size) {
            if (n % 2 == 0) { row = LinearLayout(this); list.addView(row) }
            val x = all.getOrNull(n)?.split(",")
            val v = x?.drop(1)?.map { it.toInt() }
            val same = v != null && v == listOf(look.lens, Math.round(look.contrast * 100),
                Math.round(look.grain * 100), Math.round(look.vignette * 100))
            val card = label(if (x == null || v == null) "＋\n保存当前参数"
                    else "${x[0]}\n${codes[v[0]]} · 反差${v[1]} 颗粒${v[2]}", 13, if (same) 0xFFFFD60A.toInt() else Color.WHITE)
            card.gravity = Gravity.CENTER
            card.background = box(0x80000000.toInt(), 20)
            press(card) {
                if (v == null) {
                    val p = "我的预设 ${mine.size + 1},${look.lens},${Math.round(look.contrast * 100)},${Math.round(look.grain * 100)},${Math.round(look.vignette * 100)}"
                    prefs.edit().putString("mine", (mine + p).joinToString(";")).apply()
                    sheet.close { presets() }
                } else {
                    applyLook(v[0], v[1], v[2], v[3]); sheet.close()
                }
            }
            if (n >= PRESETS.size && n < all.size) card.setOnLongClickListener {
                AlertDialog.Builder(this).setMessage("删除这个预设？").setNegativeButton("取消", null)
                    .setPositiveButton("删除") { _, _ ->
                        prefs.edit().putString("mine", mine.filterIndexed { k, _ -> k != n - PRESETS.size }.joinToString(";")).apply()
                        sheet.close { presets() }
                    }.show()
                true
            }
            row.addView(card, LinearLayout.LayoutParams(0, dp(68), 1f).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) })
        }
        if (all.size % 2 == 0) row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply { setMargins(dp(4), 0, dp(4), 0) })
        sheet.body.addView(ScrollView(this).apply { addView(list) },
            LinearLayout.LayoutParams(-1, minOf(dp(76) * ((all.size + 2) / 2), resources.displayMetrics.heightPixels / 2)))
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
    var onPinch: (Float) -> Unit = {}
    private var pinched = false
    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(s: ScaleGestureDetector): Boolean { onPinch(s.scaleFactor); return true }
    })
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
        scaler.onTouchEvent(e)
        if (e.actionMasked == MotionEvent.ACTION_DOWN) pinched = false
        if (e.pointerCount > 1) { pinched = true; sliderOn = false; boxOn = false; removeCallbacks(longPress); invalidate() }
        if (pinched) return true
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

// 双指缩放、双击放大、放大后拖动；未放大时左右滑动翻页
class ZoomView(context: android.content.Context, private val page: (Int) -> Unit) : ImageView(context) {
    private var lastX = 0f
    private var lastY = 0f
    private var startX = 0f
    private var pinched = false
    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean { zoom(scaleX * d.scaleFactor); return true }
    })
    private val taps = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean { zoom(if (scaleX > 1f) 1f else 3f); return true }
    })

    private fun zoom(z: Float) {
        val v = z.coerceIn(1f, 6f)
        scaleX = v; scaleY = v; move(0f, 0f)
    }
    private fun move(dx: Float, dy: Float) {
        val mx = width * (scaleX - 1) / 2
        val my = height * (scaleY - 1) / 2
        translationX = (translationX + dx).coerceIn(-mx, mx)
        translationY = (translationY + dy).coerceIn(-my, my)
    }
    fun reset() = zoom(1f)
    fun load(uri: Uri) {
        tag = uri
        setImageDrawable(null)
        Thread {
            try {
                val bmp = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { d, info, _ ->
                    val big = maxOf(info.size.width, info.size.height)
                    if (big > 2560) d.setTargetSize(info.size.width * 2560 / big, info.size.height * 2560 / big)
                }
                post { if (tag == uri) setImageBitmap(bmp) }
            } catch (e: java.io.IOException) { }
        }.start()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val raw = MotionEvent.obtain(e).apply { setLocation(e.rawX, e.rawY) }
        pinch.onTouchEvent(raw); taps.onTouchEvent(raw); raw.recycle()
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { lastX = e.rawX; lastY = e.rawY; startX = e.rawX; pinched = false }
            MotionEvent.ACTION_POINTER_DOWN -> pinched = true
            MotionEvent.ACTION_MOVE -> if (e.pointerCount == 1 && !pinched) {
                move(e.rawX - lastX, e.rawY - lastY); lastX = e.rawX; lastY = e.rawY
            }
            MotionEvent.ACTION_UP -> if (!pinched && scaleX == 1f && kotlin.math.abs(e.rawX - startX) > width / 6) {
                page(if (e.rawX < startX) 1 else -1)
            }
        }
        return true
    }
}

// 液态滑块：按住时滑钮放大，拖动时按速度拉伸，上方实时显示数值
class GlassSlider(context: android.content.Context, private val change: (Int) -> Unit) : View(context) {
    private val d = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private var value = 0
    private var grow = 0f
    private var stretch = 0f
    private var lastX = 0f

    fun set(v: Int) { value = v; invalidate() }

    private fun animateGrow(to: Float) = android.animation.ValueAnimator.ofFloat(grow, to).apply {
        duration = 260
        interpolator = android.view.animation.OvershootInterpolator(2.5f)
        addUpdateListener { grow = it.animatedValue as Float; stretch *= .7f; invalidate() }
        start()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.action == MotionEvent.ACTION_DOWN) { parent.requestDisallowInterceptTouchEvent(true); lastX = e.x; animateGrow(1f) }
        if (e.action == MotionEvent.ACTION_UP || e.action == MotionEvent.ACTION_CANCEL) { animateGrow(0f); return true }
        stretch = minOf(1f, stretch * .6f + kotlin.math.abs(e.x - lastX) / (24 * d))
        lastX = e.x
        val v = (((e.x - 28 * d) / (width - 56 * d)) * 100).toInt().coerceIn(0, 100)
        if (v != value) {
            if (v / 5 != value / 5) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            value = v; change(v)
        }
        invalidate()
        return true
    }

    override fun onDraw(c: Canvas) {
        val left = 28 * d
        val x = left + (width - 2 * left) * value / 100f
        val y = height - 24 * d
        p.style = Paint.Style.FILL
        p.color = 0x40FFFFFF
        c.drawRoundRect(left, y - 3 * d, width - left, y + 3 * d, 3 * d, 3 * d, p)
        p.color = 0xFFFFD60A.toInt()
        c.drawRoundRect(left, y - 3 * d, x, y + 3 * d, 3 * d, 3 * d, p)
        val w = (18 + 6 * grow + 10 * stretch) * d
        val h = (13 + 5 * grow - 3 * stretch) * d
        p.color = if (grow > .5f) 0x66FFFFFF else 0xFFF2F2F2.toInt()
        c.drawRoundRect(x - w, y - h, x + w, y + h, h, h, p)
        p.style = Paint.Style.STROKE; p.strokeWidth = 1.5f * d; p.color = 0xCCFFFFFF.toInt()
        c.drawRoundRect(x - w, y - h, x + w, y + h, h, h, p)
        p.style = Paint.Style.FILL; p.color = Color.WHITE
        p.textSize = (17 + 7 * grow) * d
        c.drawText("$value", x, y - h - 10 * d, p)
    }
}

// .5 1× 2 5 变焦条，玻璃指示块随倍率滑动
class ZoomBar(context: android.content.Context, private val go: (Float) -> Unit) : View(context) {
    private val d = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val stops = floatArrayOf(.5f, 1f, 2f, 5f)
    private var zoom = 1.2f
    private var min = 1f

    fun show(z: Float, minimum: Float) { zoom = z; min = minimum; invalidate() }

    private fun position(z: Float): Float {   // 倍率在四个刻度间的连续位置
        var k = 0
        while (k < 2 && z > stops[k + 1]) k++
        return k + ((z - stops[k]) / (stops[k + 1] - stops[k])).coerceIn(0f, 1f)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.action == MotionEvent.ACTION_DOWN) animate().scaleX(1.06f).scaleY(1.06f).setDuration(100).start()
        if (e.action == MotionEvent.ACTION_UP || e.action == MotionEvent.ACTION_CANCEL) {
            animate().scaleX(1f).scaleY(1f).setDuration(200).start()
            val z = stops[(e.x / width * 4).toInt().coerceIn(0, 3)]
            if (e.action == MotionEvent.ACTION_UP && z >= min) go(z)
        }
        return true
    }

    override fun onDraw(c: Canvas) {
        val step = width / 4f
        val cy = height / 2f
        p.color = 0x66000000
        c.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), cy, cy, p)
        val x = step * (position(zoom) + .5f)
        p.color = 0x55FFFFFF
        c.drawCircle(x, cy, cy - 3 * d, p)
        p.textSize = 14 * d
        val near = stops.indices.minByOrNull { kotlin.math.abs(position(zoom) - it) }!!
        stops.forEachIndexed { k, v ->
            if (k != near) {
                p.color = if (v >= min) Color.WHITE else Color.GRAY
                c.drawText(if (v < 1) ".5" else "${v.toInt()}", step * (k + .5f), cy + 5 * d, p)
            }
        }
        p.color = 0xFFFFD60A.toInt()
        c.drawText("%.1f×".format(zoom), x, cy + 5 * d, p)
    }
}

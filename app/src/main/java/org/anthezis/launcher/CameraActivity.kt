package org.anthezis.launcher

import android.Manifest
import android.app.Activity
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Paint
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Size
import android.view.Gravity
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * AOS Camera, laid out like the Realme camera: flash on top, a 3:4 viewfinder, a zoom pill, a mode strip, and below it
 * the gallery thumbnail, a round shutter and the camera switch. Built on Camera2, photos go to DCIM/Camera.
 */
class CameraActivity : Activity() {
    private lateinit var p: Palette
    private lateinit var tv: TextureView
    private lateinit var thumb: ImageView
    private lateinit var flashIcon: ImageView
    private lateinit var flashText: TextView
    private val zoomBtns = ArrayList<TextView>()
    private lateinit var faceOverlay: FaceOverlay
    private lateinit var shutterRing: View

    private val manager by lazy { getSystemService(CameraManager::class.java) }
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var chars: CameraCharacteristics? = null
    private var preview = Size(1440, 1080)
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var facing = CameraCharacteristics.LENS_FACING_BACK
    private var flashMode = 1   // 0 off, 1 auto, 2 on
    private var zoom = 1f
    private var lastUri: android.net.Uri? = null
    private var mode = 0                // 0 photo, 1 video
    private var recording = false
    private var recorder: android.media.MediaRecorder? = null
    private var videoFd: android.os.ParcelFileDescriptor? = null
    private var timerSec = 0            // self-timer: 0, 3 or 10 seconds
    private var previewSurface: Surface? = null
    private var previewTexture: SurfaceTexture? = null
    private var gen = 0                  // bumped on every close, so late callbacks of an old camera know they are stale
    private var opening = false
    private var afState: Int? = null
    private var aeState: Int? = null
    private var recUri: android.net.Uri? = null
    private lateinit var photoLabel: TextView
    private lateinit var videoLabel: TextView
    private lateinit var shutterDisc: View
    private lateinit var timerText: TextView
    private lateinit var countdown: TextView
    // Features borrowed from iOS (tap to focus + exposure slider), Samsung and Xiaomi (grid, HDR, filters, Pro mode).
    private var gridOn = false
    private var hdrOn = false
    private var effectIdx = 0
    private var levelOn = false
    private var cleanOn = false
    @Volatile private var stackFrames: MutableList<ByteArray>? = null
    private var stackN = 0
    private var wbIdx = 0
    private lateinit var wbChip: TextView
    private var stabOn = true
    private var stabilizer: GyroStabilizer? = null
    @Volatile private var sessionClosedAction: (() -> Unit)? = null
    private lateinit var toolStab: TextView
    @Volatile private var cleanFrames: MutableList<ByteArray>? = null
    private var cleanProtect: android.graphics.RectF? = null
    @Volatile private var lastFaces: List<android.graphics.RectF> = emptyList()
    @Volatile private var lastFacesAt = 0L
    private lateinit var toolClean: TextView
    private lateinit var toolLook: TextView
    private lateinit var toolPortrait: TextView
    private lateinit var toolDoc: TextView
    private lateinit var toolRtx: TextView
    private lateinit var toolFix: TextView
    private lateinit var toolRes: TextView
    private lateinit var toolVid: TextView
    private lateinit var toolPeople: TextView
    private lateinit var peopleOverlay: PeopleOverlay
    private var peopleOn = false
    @Volatile private var lastPeople: List<android.graphics.RectF> = emptyList()
    @Volatile private var lastPeopleAt = 0L
    private val peopleBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    private lateinit var toolLapse: TextView
    private lateinit var toolMore: TextView
    private lateinit var moreHost: FrameLayout
    private lateinit var secPhoto: LinearLayout
    private lateinit var secVideo: LinearLayout
    private var lapseSec = 0
    private var lapse: TimeLapse? = null
    private var lapseFd: android.os.ParcelFileDescriptor? = null
    private var lapseUri: android.net.Uri? = null
    private var lapseThread: android.os.HandlerThread? = null
    private var lapseHandler: android.os.Handler? = null
    private var vidSel: String? = null
    @Volatile private var recFps = 30
    private var hiRes = false
    @Volatile private var hdrFrames: MutableList<ByteArray>? = null
    private lateinit var levelView: LevelView
    private lateinit var toolLevel: TextView
    private val levelListener = object : android.hardware.SensorEventListener {
        override fun onSensorChanged(e: android.hardware.SensorEvent) { levelView.feed(e.values[0], e.values[1], e.values[2]) }
        override fun onAccuracyChanged(s: android.hardware.Sensor?, a: Int) {}
    }
    private var evValue = 0.5f                 // 0..1, 0.5 = no exposure compensation
    private var focusRect: android.hardware.camera2.params.MeteringRectangle? = null
    private var proIso = 0.25f
    private var proAuto = true                 // exposure follows the camera until a slider is touched (the sliders then show what it chose)
    private var proFocusManual = false
    private var proFocus = 0.5f
    @Volatile private var measuredIso = 0
    @Volatile private var measuredNs = 0L
    private var lastProUi = 0L
    private lateinit var isoBar: SegmentedBar
    private lateinit var shutterBar: SegmentedBar
    private lateinit var focusBar: SegmentedBar
    private lateinit var focusRow: LinearLayout
    private lateinit var proFocusText: TextView
    private lateinit var proAutoChip: TextView
    private var proShutter = 0.45f
    private lateinit var proLabel: TextView
    private lateinit var gridView: View
    private lateinit var focusRing: View
    private lateinit var evSlider: VerticalSlider
    private lateinit var proBox: LinearLayout
    private lateinit var toolGrid: TextView
    private lateinit var toolHdr: TextView
    private lateinit var toolFilter: TextView
    private lateinit var proIsoText: TextView
    private lateinit var proShutterText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        p = Palette(this)
        window.statusBarColor = 0; window.navigationBarColor = 0xFF000000.toInt()
        val w = resources.displayMetrics.widthPixels
        val viewH = w * 4 / 3

        tv = TextureView(this)
        tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(s: SurfaceTexture, width: Int, height: Int) = openCamera()
            override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, width: Int, height: Int) {}
            override fun onSurfaceTextureDestroyed(s: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
        }
        val pinch = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean { setZoom(zoom * d.scaleFactor); return true }
        })
        val tap = android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: android.view.MotionEvent): Boolean { focusAt(e.x, e.y); return true }
        })
        tv.setOnTouchListener { _, ev -> pinch.onTouchEvent(ev); if (!pinch.isInProgress) tap.onTouchEvent(ev); true }

        fun label(t: String, sp: Float, c: Int, bold: Boolean = false) = TextView(this).apply {
            text = t; textSize = sp; setTextColor(c); typeface = appFont(if (bold) 700 else 400); gravity = Gravity.CENTER
        }
        flashIcon = ImageView(this).apply { setImageResource(R.drawable.ic_boost); setColorFilter(0xFFFFFFFF.toInt()); setPadding(dp(8), dp(8), dp(8), dp(8)) }
        flashText = label("Auto", 11f, 0xFFFFFFFF.toInt())
        val flash = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            addView(flashIcon, LinearLayout.LayoutParams(dp(40), dp(40))); addView(flashText)
            setOnClickListener { if (hasFlash()) { flashMode = (flashMode + 1) % 3; paintFlash(); updatePreview() } }
        }
        val menu = ImageView(this).apply {
            setImageResource(R.drawable.ic_close); setColorFilter(0xFFFFFFFF.toInt()); setPadding(dp(10), dp(10), dp(10), dp(10))
            contentDescription = "Close"; setOnClickListener { finish() }
        }
        timerText = label("Timer off", 11f, 0xFFFFFFFF.toInt())
        val timer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            addView(ImageView(this@CameraActivity).apply { setImageResource(R.drawable.ic_history); setColorFilter(0xFFFFFFFF.toInt()); setPadding(dp(8), dp(8), dp(8), dp(8)) },
                LinearLayout.LayoutParams(dp(40), dp(40)))
            addView(timerText)
            setOnClickListener { timerSec = when (timerSec) { 0 -> 3; 3 -> 10; else -> 0 }; timerText.text = if (timerSec == 0) "Timer off" else "${timerSec} s" }
        }
        val top = FrameLayout(this).apply {
            addView(flash, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_VERTICAL or Gravity.START).apply { marginStart = dp(18) })
            addView(timer, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_VERTICAL or Gravity.START).apply { marginStart = dp(78) })
            addView(label("AOS Camera", 14f, 0xFFFFFFFF.toInt(), true), FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            addView(menu, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER_VERTICAL or Gravity.END).apply { marginEnd = dp(14) })
        }

        val zoomPill = LinearLayout(this).apply {
            gravity = Gravity.CENTER; background = shape(0x99000000.toInt(), 22); setPadding(dp(4), dp(4), dp(4), dp(4))
            for (z in zoomSteps) {
                val b = label(zoomText(z), 14f, 0xFFFFFFFF.toInt(), true).apply { setOnClickListener { animateZoom(z) } }
                zoomBtns.add(b); addView(b, LinearLayout.LayoutParams(dp(44), dp(36)))
            }
        }

        photoLabel = label("PHOTO", 15f, p.accent, true).apply { setPadding(dp(18), dp(10), dp(18), dp(10)); setOnClickListener { setMode(0) } }
        videoLabel = label("VIDEO", 15f, 0xFFFFFFFF.toInt(), true).apply { setPadding(dp(18), dp(10), dp(18), dp(10)); setOnClickListener { setMode(1) } }
        proLabel = label("PRO", 15f, 0xFFFFFFFF.toInt(), true).apply { setPadding(dp(18), dp(10), dp(18), dp(10)); setOnClickListener { setMode(2) } }
        val modes = LinearLayout(this).apply { gravity = Gravity.CENTER; addView(photoLabel); addView(videoLabel); addView(proLabel) }
        countdown = label("", 96f, 0xFFFFFFFF.toInt(), true).apply { visibility = View.GONE }

        // Tools row: grid lines, HDR and live filters.
        fun tool(t: String, onClick: () -> Unit) = label(t, 12f, 0xFFFFFFFF.toInt(), true).apply {
            background = shape(0x33FFFFFF, 16); setPadding(dp(11), dp(7), dp(11), dp(7)); setOnClickListener { onClick() }
        }
        toolGrid = tool("Grid") { gridOn = !gridOn; paintTools() }
        toolHdr = tool("HDR") {
            hdrOn = !hdrOn; paintTools(); updatePreview()
            if (hdrOn && mode == 0 && !hardwareHdr()) Toast.makeText(this, "HDR: takes 3 shots and merges them, hold still", Toast.LENGTH_SHORT).show()
        }
        toolFilter = tool("Filter") { effectIdx = (effectIdx + 1) % CameraFx.filterNames.size; paintTools(); applyFilterPreview() }
        toolLevel = tool("Level") { levelOn = !levelOn; paintTools(); updateLevelSensor() }
        toolStab = tool("Stab") {
            stabOn = !stabOn; paintTools()
            Toast.makeText(this, if (stabOn) "Video stabilization on: the picture is cropped a little" else "Video stabilization off", Toast.LENGTH_SHORT).show()
        }
        toolClean = tool("Clean") {
            cleanOn = !cleanOn; paintTools()
            if (cleanOn) Toast.makeText(this, "Clean: 5 shots over 2 s, people who move out of the frame disappear. Best on a tripod or a steady hand", Toast.LENGTH_LONG).show()
        }
        toolLook = tool("Look") {
            // Look (vivid) -> Pro (travel grade) -> off
            if (!CameraFx.lookOn) { CameraFx.lookOn = true; CameraFx.preset = 0 }
            else if (CameraFx.preset == 0) CameraFx.preset = 1
            else CameraFx.lookOn = false
            paintTools()
            Toast.makeText(this, when {
                !CameraFx.lookOn -> "Look off: photo as the camera made it"
                CameraFx.preset == 1 -> "Pro: deep blue sky, warm stone and roofs, strong detail, light vignette"
                else -> "Look: phone-style tones, brighter shadows, less colour noise"
            }, Toast.LENGTH_SHORT).show()
        }
        toolPortrait = tool("Portrait") {
            CameraFx.portraitOn = !CameraFx.portraitOn; if (CameraFx.portraitOn) CameraFx.docOn = false; paintTools()
            if (CameraFx.portraitOn) Toast.makeText(this, "Portrait: people stay sharp, the background is blurred after the shot", Toast.LENGTH_LONG).show()
        }
        toolDoc = tool("Doc") {
            CameraFx.docOn = !CameraFx.docOn; if (CameraFx.docOn) CameraFx.portraitOn = false; paintTools()
            if (CameraFx.docOn) Toast.makeText(this, "Doc: white page, clean text. Hold the phone parallel to the page", Toast.LENGTH_LONG).show()
        }
        toolFix = tool("Fix photo") {
            try { startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE), 7) }
            catch (_: Exception) { Toast.makeText(this, "No gallery app found to pick a photo", Toast.LENGTH_SHORT).show() }
        }
        toolRtx = tool("RTX") {
            CameraFx.rtxOn = !CameraFx.rtxOn; paintTools()
            if (CameraFx.rtxOn) Toast.makeText(this, "RTX: soft glow around bright lights and windows, a bit more contrast", Toast.LENGTH_LONG).show()
        }
        toolRes = tool("12MP") {
            hiRes = !hiRes; paintTools()
            Toast.makeText(this, if (hiRes) "Max resolution: more detail for zoom and crops, but more noise and slower" else "About 12 MP: cleaner photos", Toast.LENGTH_SHORT).show()
            zoom = 1f; paintZoom(); closeCamera(); tv.postDelayed({ openCamera() }, 150)
        }
        toolVid = tool("1080p30") {
            if (recording) return@tool
            val o = videoOptions()
            if (o.isEmpty()) { Toast.makeText(this, "No other video formats on this camera", Toast.LENGTH_SHORT).show(); return@tool }
            val i = o.indexOfFirst { it.third == currentVid()?.third }
            vidSel = o[(i + 1) % o.size].third; paintTools()
            if (o.size == 1) Toast.makeText(this, "This camera records only ${o[0].third}", Toast.LENGTH_SHORT).show()
        }
        toolLapse = tool("Lapse off") {
            if (lapse != null) return@tool
            lapseSec = when (lapseSec) { 0 -> 1; 1 -> 2; 2 -> 5; else -> 0 }; paintTools()
            if (lapseSec > 0) Toast.makeText(this, "Time-lapse: one frame every $lapseSec s, plays about ${30 * lapseSec}x faster. Tap the red button to stop", Toast.LENGTH_LONG).show()
        }
        toolPeople = tool("People") {
            peopleOn = !peopleOn; paintTools()
            if (!peopleOn) peopleOverlay.set(emptyList())
            else Toast.makeText(this, "People: frames around every person, including from behind", Toast.LENGTH_SHORT).show()
        }
        wbChip = tool("WB Auto") { wbIdx = (wbIdx + 1) % wbModes().size; paintWb(); updatePreview() }
        // The quick row holds only what is used all the time; everything else lives in the grouped "More" panel.
        toolMore = tool("More ▾") {
            val open = moreHost.visibility != View.VISIBLE
            moreHost.visibility = if (open) View.VISIBLE else View.GONE
            toolMore.text = if (open) "More ▴" else "More ▾"
        }
        val tools = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            for (v in listOf(toolGrid, toolLevel, toolHdr, toolLook, toolStab, toolVid, toolMore)) addView(v, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(4); marginEnd = dp(4) })
        }
        fun chipRows(items: List<TextView>) = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            for (chunk in items.chunked(3)) addView(LinearLayout(this@CameraActivity).apply {
                for (v in chunk) addView(v, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) })
                for (i in chunk.size until 3) addView(View(this@CameraActivity), LinearLayout.LayoutParams(0, 1, 1f))
            })
        }
        fun section(title: String, items: List<TextView>) = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(title, 11f, 0xFF9A9A9A.toInt(), true).apply { gravity = Gravity.START; setPadding(dp(6), dp(4), 0, dp(2)) })
            addView(chipRows(items))
        }
        secPhoto = section("PHOTO", listOf(toolFilter, toolClean, toolPeople, toolPortrait, toolDoc, toolRtx, toolFix, toolRes))
        secVideo = section("VIDEO", listOf(toolLapse))
        val morePanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = shape(0xEE141414.toInt(), 18); setPadding(dp(10), dp(8), dp(10), dp(8)); isClickable = true
            addView(secPhoto); addView(secVideo)
        }
        moreHost = FrameLayout(this).apply {
            visibility = View.GONE
            // A tap outside the panel closes it.
            addView(View(this@CameraActivity).apply { setOnClickListener { moreHost.visibility = View.GONE; toolMore.text = "More ▾" } }, FrameLayout.LayoutParams(-1, -1))
            addView(morePanel, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { topMargin = dp(48); marginStart = dp(10); marginEnd = dp(10) })
        }
        // Pro mode: manual ISO, shutter speed and focus. It floats over the bottom of the viewfinder, so the controls below keep their place.
        proIsoText = label("ISO", 12f, 0xFFFFFFFF.toInt(), true).apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL }
        proShutterText = label("Shutter", 12f, 0xFFFFFFFF.toInt(), true).apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL }
        proFocusText = label("AF", 12f, 0xFFFFFFFF.toInt(), true).apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL }
        isoBar = SegmentedBar(this, p, 14) { v -> leaveAuto(); proIso = v; paintPro(); updatePreview() }
        shutterBar = SegmentedBar(this, p, 14) { v -> leaveAuto(); proShutter = v; paintPro(); updatePreview() }
        focusBar = SegmentedBar(this, p, 14) { v -> proFocusManual = true; proFocus = v; paintPro(); updatePreview() }
        proAutoChip = tool("AUTO") { proAuto = true; proFocusManual = false; paintPro(); updatePreview() }
        fun row(t: TextView, bar: SegmentedBar) = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(t, LinearLayout.LayoutParams(dp(84), -2)); addView(bar, LinearLayout.LayoutParams(0, dp(28), 1f))
        }
        focusRow = row(proFocusText, focusBar)
        proBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; visibility = View.GONE; setPadding(dp(14), dp(8), dp(14), dp(8))
            background = shape(0x88000000.toInt(), 16)
            addView(row(proIsoText, isoBar)); addView(row(proShutterText, shutterBar)); addView(focusRow)
            addView(proAutoChip, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(4); gravity = Gravity.CENTER_HORIZONTAL })
        }
        gridView = object : View(this) {
            private val line = android.graphics.Paint().apply { color = 0x66FFFFFF; strokeWidth = resources.displayMetrics.density }
            override fun onDraw(c: android.graphics.Canvas) {
                for (i in 1..2) { c.drawLine(width * i / 3f, 0f, width * i / 3f, height.toFloat(), line); c.drawLine(0f, height * i / 3f, width.toFloat(), height * i / 3f, line) }
            }
        }.apply { visibility = View.GONE }
        levelView = LevelView(this, p.accent).apply { visibility = View.GONE }
        faceOverlay = FaceOverlay(this, p.accent)
        peopleOverlay = PeopleOverlay(this)
        focusRing = View(this).apply { background = circle(0x00000000, p.accent, 2); visibility = View.GONE }
        evSlider = VerticalSlider(this, p, R.drawable.ic_style) { v -> evValue = v; updatePreview() }.apply { value = 0.5f; visibility = View.GONE }

        thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP; background = shape(0xFF262626.toInt(), 12); clipToOutline = true
            // The thumbnail opens our own Gallery.
            setOnClickListener { startActivity(Intent(this@CameraActivity, GalleryActivity::class.java)) }
        }
        shutterRing = View(this).apply { background = circle(0x00000000, 0xFFFFFFFF.toInt(), 4) }
        shutterDisc = View(this).apply { background = circle(0xFFFFFFFF.toInt()) }
        val shutter = FrameLayout(this).apply {
            addView(shutterRing, FrameLayout.LayoutParams(-1, -1))
            addView(shutterDisc, FrameLayout.LayoutParams(dp(54), dp(54), Gravity.CENTER))
            setOnClickListener { onShutter() }
            setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> shutterDisc.animate().scaleX(0.86f).scaleY(0.86f).setDuration(80).start()
                    android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> shutterDisc.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                }
                false
            }
        }
        val flip = ImageView(this).apply {
            setImageResource(R.drawable.ic_flip); setColorFilter(0xFFFFFFFF.toInt()); setPadding(dp(14), dp(14), dp(14), dp(14))
            background = circle(0xFF262626.toInt()); contentDescription = "Switch camera"
            setOnClickListener {
                if (recording || recorder != null) return@setOnClickListener
                facing = if (facing == CameraCharacteristics.LENS_FACING_BACK) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
                zoom = 1f; wbIdx = 0; paintZoom(); closeCamera(); tv.postDelayed({ openCamera() }, 150)
            }
        }
        val controls = FrameLayout(this).apply {
            addView(thumb, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER_VERTICAL or Gravity.START).apply { marginStart = dp(36) })
            addView(shutter, FrameLayout.LayoutParams(dp(76), dp(76), Gravity.CENTER))
            addView(flip, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER_VERTICAL or Gravity.END).apply { marginEnd = dp(36) })
        }

        val finder = FrameLayout(this).apply {
            addView(tv, FrameLayout.LayoutParams(-1, -1))
            addView(zoomPill, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(14) })
            addView(wbChip, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { topMargin = dp(10); marginStart = dp(10) })
            addView(proBox, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { bottomMargin = dp(64); marginStart = dp(10); marginEnd = dp(10) })
            addView(countdown, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            addView(gridView, FrameLayout.LayoutParams(-1, -1))
            addView(peopleOverlay, FrameLayout.LayoutParams(-1, -1))
            addView(faceOverlay, FrameLayout.LayoutParams(-1, -1))
            addView(levelView, FrameLayout.LayoutParams(-1, -1))
            addView(focusRing, FrameLayout.LayoutParams(dp(64), dp(64)))
            addView(evSlider, FrameLayout.LayoutParams(dp(40), dp(150), Gravity.END or Gravity.CENTER_VERTICAL).apply { marginEnd = dp(10) })
            addView(moreHost, FrameLayout.LayoutParams(-1, -1))
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(0xFF000000.toInt()); setPadding(0, dp(30), 0, dp(22))
            addView(top, LinearLayout.LayoutParams(-1, dp(64)))
            addView(finder, LinearLayout.LayoutParams(w, viewH))
            addView(tools, LinearLayout.LayoutParams(-1, dp(40)).apply { topMargin = dp(6) })
            addView(modes, LinearLayout.LayoutParams(-1, dp(46)))
            addView(View(this@CameraActivity), LinearLayout.LayoutParams(-1, 0, 1f))
            addView(controls, LinearLayout.LayoutParams(-1, dp(96)))
            addView(View(this@CameraActivity), LinearLayout.LayoutParams(-1, 0, 1f))
        })
        paintFlash(); paintZoom(); paintTools(); paintPro(); paintWb()
        // Camera, plus read access to photos and videos so the thumbnail can show the latest one.
        val need = listOf(Manifest.permission.CAMERA, Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1)
    }

    private fun circle(color: Int, stroke: Int? = null, strokeDp: Int = 2) = android.graphics.drawable.GradientDrawable().apply {
        shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(color); if (stroke != null) setStroke(dp(strokeDp), stroke)
    }

    private fun paintFlash() {
        val has = chars == null || hasFlash()
        flashText.text = if (has) listOf("Off", "Auto", "On")[flashMode] else "—"
        flashIcon.setColorFilter(if (!has || flashMode == 0) 0xFFAAAAAA.toInt() else p.accent)
    }

    private fun paintZoom() {
        val mz = maxZoom()
        var nearest = 0
        for (i in zoomSteps.indices) if (Math.abs(zoomSteps[i] - zoom) < Math.abs(zoomSteps[nearest] - zoom)) nearest = i
        for ((i, b) in zoomBtns.withIndex()) {
            b.visibility = if (zoomSteps[i] == 1f || (zoomSteps[i] >= minZoom() - 0.01f && zoomSteps[i] <= mz + 0.01f)) View.VISIBLE else View.GONE
            b.setTextColor(if (i == nearest) p.accent else 0xFFFFFFFF.toInt())
            b.text = if (i == nearest) zoomText(zoom) + "×" else zoomText(zoomSteps[i])
        }
    }

    /** Lowest zoom the camera allows. Phones with a wide-angle lens report below 1; a single-lens phone such as the C71 reports 1. */
    private fun minZoom(): Float = if (android.os.Build.VERSION.SDK_INT >= 30)
        (chars?.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.lower ?: 1f).coerceIn(0.5f, 1f) else 1f

    /** Below 1x the lens itself widens (zoom ratio); from 1x up it stays the crop used so far. */
    private fun CaptureRequest.Builder.applyZoom() {
        if (zoom < 0.999f && android.os.Build.VERSION.SDK_INT >= 30) set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
        else cropFor(zoom)?.let { set(CaptureRequest.SCALER_CROP_REGION, it) }
    }

    private fun maxZoom() = (chars?.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f).coerceAtMost(8f)

    private fun setZoom(z: Float) {
        zoom = z.coerceIn(minZoom(), maxZoom()); paintZoom(); updatePreview()
    }

    private fun cropFor(z: Float): Rect? {
        val a = chars?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return null
        val zz = z.coerceAtLeast(1f)
        val w = (a.width() / zz).toInt(); val h = (a.height() / zz).toInt()
        val x = a.left + (a.width() - w) / 2; val y = a.top + (a.height() - h) / 2
        return Rect(x, y, x + w, y + h)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode == 2) {
            if (grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED) Toast.makeText(this, "Microphone access is needed for video sound", Toast.LENGTH_LONG).show()
            return
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) { openCamera(); showLastThumb() }
        else { Toast.makeText(this, "Camera access is needed to take photos", Toast.LENGTH_LONG).show(); finish() }
    }

    override fun onDestroy() { faceExec.shutdownNow(); super.onDestroy() }

    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent?): Boolean {
        if (keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP || keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event?.repeatCount == 0) onShutter()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onResume() {
        super.onResume()
        thread = HandlerThread("aos-camera").also { it.start(); handler = Handler(it.looper) }
        if (tv.isAvailable) openCamera()
        showLastThumb(); updateLevelSensor()
        active = true; tv.removeCallbacks(softFaceTick); tv.postDelayed(softFaceTick, 800); tv.removeCallbacks(peopleTick); tv.postDelayed(peopleTick, 1200); autoEvStops = 0f; tv.removeCallbacks(lightTick); tv.postDelayed(lightTick, 1500)
        val sm = getSystemService(android.hardware.SensorManager::class.java)
        sm.getDefaultSensor(android.hardware.Sensor.TYPE_GYROSCOPE)?.let { sm.registerListener(gyro, it, android.hardware.SensorManager.SENSOR_DELAY_GAME) }
    }

    override fun onPause() {
        active = false; tv.removeCallbacks(softFaceTick); tv.removeCallbacks(peopleTick); tv.removeCallbacks(lightTick); faceOverlay.set(emptyList()); peopleOverlay.set(emptyList()); faceFocus = false
        if (recorder != null) finishRecording(false)
        if (lapse != null) stopLapse()
        getSystemService(android.hardware.SensorManager::class.java).let { it.unregisterListener(gyro); it.unregisterListener(levelListener) }
        closeCamera()
        thread?.quitSafely(); thread = null; handler = null
        super.onPause()
    }

    private fun closeCamera() {
        gen++; opening = false
        try { session?.close() } catch (_: Exception) {}
        try { camera?.close() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        try { previewSurface?.release() } catch (_: Exception) {}
        session = null; camera = null; reader = null; previewSurface = null; previewTexture = null
        afState = null; aeState = null; focusRect = null; hdrFrames = null; cleanFrames = null; stackFrames = null
    }

    private fun hasFlash() = chars?.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true

    /** Only ever asks for AE / AF modes the camera lists: front cameras have no flash and are often fixed-focus, and a request with an unsupported mode is dropped. */
    private fun aeMode(want: Int): Int =
        if (want == CaptureRequest.CONTROL_AE_MODE_ON || chars?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES)?.contains(want) == true) want
        else CaptureRequest.CONTROL_AE_MODE_ON

    private fun stillAeMode() = aeMode(if (!hasFlash()) CaptureRequest.CONTROL_AE_MODE_ON else when (flashMode) {
        2 -> CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
        1 -> CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH
        else -> CaptureRequest.CONTROL_AE_MODE_ON })

    private fun previewAeMode() = aeMode(if (hasFlash() && flashMode == 1) CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH else CaptureRequest.CONTROL_AE_MODE_ON)

    private fun afMode(want: Int): Int {
        val avail = chars?.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toList().orEmpty()
        return when {
            want in avail -> want
            CaptureRequest.CONTROL_AF_MODE_AUTO in avail -> CaptureRequest.CONTROL_AF_MODE_AUTO
            else -> CaptureRequest.CONTROL_AF_MODE_OFF
        }
    }

    private fun toast(t: String) = runOnUiThread { Toast.makeText(this, t, Toast.LENGTH_SHORT).show() }

    private fun openCamera() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED || camera != null || opening || handler == null) return
        opening = true
        val myGen = gen
        try {
            val id = manager.cameraIdList.firstOrNull { manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == facing }
                ?: manager.cameraIdList.firstOrNull()
            val c = id?.let { manager.getCameraCharacteristics(it) }
            val map = c?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            if (id == null || c == null || map == null) { opening = false; toast("Camera unavailable"); return }
            chars = c
            preview = map.getOutputSizes(SurfaceTexture::class.java).filter { it.width * 3 == it.height * 4 && it.width <= 1280 }.maxByOrNull { it.width } ?: Size(1280, 960)
            // 4:3 stills of about 12 MP: the biggest sizes (30+ MP) are interpolated from the sensor and much noisier per pixel.
            val jpeg = map.getOutputSizes(ImageFormat.JPEG).filter { it.width * 3 == it.height * 4 && it.width <= (if (hiRes) 8300 else 4300) }.maxByOrNull { it.width } ?: Size(1280, 960)
            reader = ImageReader.newInstance(jpeg.width, jpeg.height, ImageFormat.JPEG, 4).apply {
                setOnImageAvailableListener({ r -> r.acquireNextImage()?.use { img ->
                    val buf = img.planes[0].buffer; val bytes = ByteArray(buf.remaining()); buf.get(bytes); onJpeg(bytes)
                } }, handler)
            }
            // The selfie viewfinder is mirrored like a mirror, the saved photo is not.
            runOnUiThread { tv.scaleX = if (facing == CameraCharacteristics.LENS_FACING_FRONT) -1f else 1f; paintFlash(); paintPro(); paintWb() }
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    if (myGen != gen) { d.close(); return }   // the screen was left while the camera was still opening
                    opening = false; camera = d; startPreview()
                }
                override fun onDisconnected(d: CameraDevice) { d.close(); if (myGen == gen) { camera = null; opening = false } }
                override fun onError(d: CameraDevice, e: Int) {
                    d.close(); if (myGen == gen) { camera = null; opening = false; toast("Camera error $e") }
                }
            }, handler)
        } catch (e: Exception) { opening = false; toast("Camera unavailable") }
    }

    private fun startPreview() {
        val cam = camera ?: return
        val st = tv.surfaceTexture ?: return
        val rd = reader ?: return
        st.setDefaultBufferSize(preview.width, preview.height)
        val surface = previewSurface?.takeIf { previewTexture === st } ?: run {
            try { previewSurface?.release() } catch (_: Exception) {}
            Surface(st).also { previewSurface = it; previewTexture = st }
        }
        try {
            @Suppress("DEPRECATION")
            cam.createCaptureSession(listOf(surface, rd.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (camera !== cam) { try { s.close() } catch (_: Exception) {}; return }
                    session = s; updatePreview()
                }
                override fun onConfigureFailed(s: CameraCaptureSession) { toast("Camera preview failed") }
                override fun onClosed(s: CameraCaptureSession) { sessionClosedAction?.let { sessionClosedAction = null; it() } }
            }, handler)
        } catch (_: Exception) { }
    }

    /** Optical stabilization when the lens has it, and electronic stabilization of the viewfinder when the camera offers it. */
    private fun stabilize(b: CaptureRequest.Builder, preview: Boolean, video: Boolean = false) {
        val c = chars ?: return
        val ois = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
        if (ois != null && ois.contains(CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON))
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
        if (!preview) return
        val eis = c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
        if (video && eis?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true) {
            // Recording: electronic stabilization of the recorded stream (the strongest mode the camera offers).
            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)
            return
        }
        when {
            android.os.Build.VERSION.SDK_INT >= 33 && eis?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION) == true ->
                b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION)
            eis?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true ->
                b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)
        }
    }

    // Steady shutter: the gyroscope tells how much the phone is moving; a shot waits (at most 0.45 s) until the hand settles.
    private var motion = 0f
    private val gyro = object : android.hardware.SensorEventListener {
        override fun onSensorChanged(e: android.hardware.SensorEvent) {
            val m = Math.sqrt((e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]).toDouble()).toFloat()
            motion = motion * 0.6f + m * 0.4f
        }
        override fun onAccuracyChanged(s: android.hardware.Sensor?, a: Int) {}
    }

    private val previewCb = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            afState = result.get(CaptureResult.CONTROL_AF_STATE); aeState = result.get(CaptureResult.CONTROL_AE_STATE)
            if (mode != 2 || proAuto) {
                result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { measuredIso = it }; result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { measuredNs = it }
                val now = android.os.SystemClock.uptimeMillis()
                if (mode == 2 && now - lastProUi > 200) { lastProUi = now; runOnUiThread { syncProFromAuto() } }
            }
            if (faceMode() != null) onHardwareFaces(result.get(CaptureResult.STATISTICS_FACES))
        }
    }

    private fun updatePreview() {
        val cam = camera ?: return; val s = session ?: return; val ps = previewSurface ?: return
        if (recording || recorder != null) return
        try {
            val b = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(ps)
                set(CaptureRequest.CONTROL_AF_MODE, afMode(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE))
                set(CaptureRequest.CONTROL_AE_MODE, previewAeMode())
                faceMode()?.let { set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, it) }
                applyZoom()
                stabilize(this, true)
                applyCommon(this, false)
            }
            s.setRepeatingRequest(b.build(), previewCb, handler)
        } catch (_: Exception) { }
    }

    private var waiting = false

    // ---- Faces and people: frames around them and focus / exposure on the biggest one -------------------------------------------
    private var active = false
    private var faceFocus = false
    private var lastFaceUpdate = 0L
    private var tapUntil = 0L
    private val faceExec = java.util.concurrent.Executors.newSingleThreadExecutor()

    /** Hardware face detection when the camera offers it (works on the front and the back camera). */
    private fun faceMode(): Int? {
        val c = chars ?: return null
        if ((c.get(CameraCharacteristics.STATISTICS_INFO_MAX_FACE_COUNT) ?: 0) <= 0) return null
        val modes = c.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES) ?: return null
        return CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE.takeIf { it in modes }
    }

    /** Where in the sensor a tap at view position ([x], [y]) lands, as a metering square; follows the zoom crop. */
    private fun meteringAt(x: Float, y: Float): android.hardware.camera2.params.MeteringRectangle? {
        val c = chars ?: return null
        val a = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return null
        val so = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val vw = tv.width.toFloat(); val vh = tv.height.toFloat()
        if (vw <= 0f || vh <= 0f) return null
        // (x, y) are in the view's own coordinates, so they already ignore the selfie mirroring.
        val nx: Float; val ny: Float
        if (so == 270) { nx = 1 - y / vh; ny = x / vw } else { nx = y / vh; ny = 1 - x / vw }
        val crop = cropFor(zoom) ?: a
        val half = (0.08f * minOf(crop.width(), crop.height())).toInt().coerceAtLeast(1)
        val sx = crop.left + nx.coerceIn(0f, 1f) * crop.width(); val sy = crop.top + ny.coerceIn(0f, 1f) * crop.height()
        val left = (sx - half).toInt().coerceIn(a.left, a.right - 2 * half); val top = (sy - half).toInt().coerceIn(a.top, a.bottom - 2 * half)
        return android.hardware.camera2.params.MeteringRectangle(left, top, 2 * half, 2 * half, 999)
    }

    private fun onHardwareFaces(faces: Array<android.hardware.camera2.params.Face>?) {
        val c = chars ?: return
        val a = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val so = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val crop = cropFor(zoom) ?: a
        val vw = tv.width.toFloat(); val vh = tv.height.toFloat()
        if (vw <= 0f || vh <= 0f) return
        fun local(sx: Int, sy: Int): android.graphics.PointF {
            val nx = (sx - crop.left).toFloat() / crop.width(); val ny = (sy - crop.top).toFloat() / crop.height()
            return if (so == 270) android.graphics.PointF(ny * vw, (1 - nx) * vh) else android.graphics.PointF((1 - ny) * vw, nx * vh)
        }
        val rects = faces.orEmpty().filter { it.score >= 40 }.map { f ->
            val p1 = local(f.bounds.left, f.bounds.top); val p2 = local(f.bounds.right, f.bounds.bottom)
            android.graphics.RectF(Math.min(p1.x, p2.x), Math.min(p1.y, p2.y), Math.max(p1.x, p2.x), Math.max(p1.y, p2.y))
        }
        handleFaces(rects)
    }

    /** [rects] are in the viewfinder's own (unmirrored) coordinates. Draws them and keeps focus and exposure on the biggest face. */
    private fun handleFaces(rects: List<android.graphics.RectF>) {
        val vw = tv.width.toFloat()
        val front = facing == CameraCharacteristics.LENS_FACING_FRONT
        val shown = rects.map { if (front) android.graphics.RectF(vw - it.right, it.top, vw - it.left, it.bottom) else it }
        runOnUiThread { faceOverlay.set(shown) }
        lastFaces = rects; lastFacesAt = android.os.SystemClock.uptimeMillis()
        if (recording) return
        val now = android.os.SystemClock.uptimeMillis()
        val big = rects.maxByOrNull { it.width() * it.height() }
        if (big != null) {
            if (!(focusRect == null || faceFocus || now > tapUntil) || now - lastFaceUpdate < 500) return
            val mr = meteringAt(big.centerX(), big.centerY()) ?: return
            val cur = focusRect
            val moved = cur == null || !faceFocus ||
                Math.hypot((mr.rect.centerX() - cur.rect.centerX()).toDouble(), (mr.rect.centerY() - cur.rect.centerY()).toDouble()) > mr.width * 0.6
            if (moved) { faceFocus = true; focusRect = mr; lastFaceUpdate = now; updatePreview() }
        } else if (faceFocus && now - lastFaceUpdate > 800) {
            faceFocus = false; focusRect = null; lastFaceUpdate = now; updatePreview()
        }
    }

    /** Cameras that cannot report faces themselves: look at a small copy of the viewfinder a couple of times a second. */
    @Volatile private var softMisses = 0
    private val softFaceTick = object : Runnable {
        override fun run() {
            if (!active) return
            if (faceMode() == null && camera != null && tv.isAvailable && !recording && tv.width > 0) {
                try {
                    val bmp = tv.getBitmap(android.graphics.Bitmap.createBitmap(192, 256, android.graphics.Bitmap.Config.RGB_565))
                    val vw = tv.width.toFloat(); val vh = tv.height.toFloat()
                    faceExec.execute {
                        try {
                            val det = android.media.FaceDetector(bmp.width, bmp.height, 4)
                            val found = arrayOfNulls<android.media.FaceDetector.Face>(4)
                            val n = det.findFaces(bmp, found)
                            val kx = vw / bmp.width; val ky = vh / bmp.height
                            val rects = (0 until n).mapNotNull { found[it] }.filter { it.confidence() > 0.4f }.map { f ->
                                val m = android.graphics.PointF(); f.getMidPoint(m); val e = f.eyesDistance()
                                android.graphics.RectF((m.x - 1.4f * e) * kx, (m.y - 1.2f * e) * ky, (m.x + 1.4f * e) * kx, (m.y + 1.7f * e) * ky)
                            }
                            softMisses = if (rects.isEmpty()) minOf(softMisses + 1, 6) else 0
                            handleFaces(rects)
                        } catch (_: Exception) { }
                    }
                } catch (_: Exception) { }
            }
            // Looks twice a second while there are faces, and backs off to once every 1.5 s when there are none (saves the weak processor).
            tv.postDelayed(this, if (softMisses >= 3) 1500L else 600L)
        }
    }

    /** Light the camera has added on its own (in stops): lifts a dark subject in front of a bright wall, or tames a blown scene. */
    @Volatile private var autoEvStops = 0f

    private fun autoEvIdx(c: CameraCharacteristics): Int {
        if (evValue != 0.5f || focusRect != null || autoEvStops == 0f) return 0
        val step = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: return 0
        if (step <= 0f) return 0
        return Math.round(autoEvStops / step)
    }

    /** Once a second: reads the brightness of the subject (a face, a person, else the middle of the frame) and nudges the exposure toward a pleasant level. */
    private val lightTick = object : Runnable {
        override fun run() {
            if (!active) return
            try {
                val c = chars
                if (c != null && camera != null && tv.isAvailable && !recording && lapse == null && tv.width > 0 && mode != 2 && evValue == 0.5f && focusRect == null) {
                    val bw = 48; val bh = 64
                    val bmp = tv.getBitmap(android.graphics.Bitmap.createBitmap(bw, bh, android.graphics.Bitmap.Config.RGB_565))
                    val px = IntArray(bw * bh); bmp.getPixels(px, 0, bw, 0, 0, bw, bh)
                    val vw = tv.width.toFloat(); val vh = tv.height.toFloat()
                    val now = android.os.SystemClock.uptimeMillis()
                    val box: android.graphics.RectF? =
                        (if (now - lastFacesAt < 2000) lastFaces.maxByOrNull { it.width() * it.height() } else null)
                            ?: (if (now - lastPeopleAt < 2500) lastPeople.maxByOrNull { it.width() * it.height() } else null)
                    val l: Int; val t: Int; val r: Int; val btm: Int
                    if (box != null) { l = (box.left / vw * bw).toInt().coerceIn(0, bw - 2); t = (box.top / vh * bh).toInt().coerceIn(0, bh - 2); r = (box.right / vw * bw).toInt().coerceIn(l + 1, bw); btm = (box.bottom / vh * bh).toInt().coerceIn(t + 1, bh) }
                    else { l = bw / 4; r = bw * 3 / 4; t = bh / 4; btm = bh * 3 / 4 }
                    var sum = 0L; var n = 0
                    for (y in t until btm) for (x in l until r) {
                        val q = px[y * bw + x]; sum += (((q shr 16) and 255) * 77 + ((q shr 8) and 255) * 150 + (q and 255) * 29) shr 8; n++
                    }
                    if (n > 0) {
                        val luma = (sum / n).toFloat().coerceAtLeast(6f)
                        val target = if (box != null) 112f else 100f
                        // Preview is already gamma-encoded, so one stop is about a 1.36x change in luma.
                        val errStops = (Math.log((target / luma).toDouble()) / Math.log(2.0) * 0.55).toFloat()
                        if (Math.abs(errStops) > 0.3f) {
                            val next = (autoEvStops + errStops * 0.6f).coerceIn(-1f, 2f)
                            val before = autoEvIdx(c)
                            autoEvStops = next
                            if (autoEvIdx(c) != before) updatePreview()
                        }
                    }
                }
            } catch (_: Exception) { }
            tv.postDelayed(this, 1000)
        }
    }

    /** Looks for whole people (not only faces) a bit more than once a second while People or Clean is on. */
    private val peopleTick = object : Runnable {
        override fun run() {
            if (!active) return
            if ((peopleOn || cleanOn) && mode == 0 && camera != null && tv.isAvailable && !recording && tv.width > 0 && peopleBusy.compareAndSet(false, true)) {
                try {
                    val bmp = tv.getBitmap(android.graphics.Bitmap.createBitmap(288, 384, android.graphics.Bitmap.Config.ARGB_8888))
                    val vw = tv.width.toFloat(); val vh = tv.height.toFloat()
                    val front = facing == CameraCharacteristics.LENS_FACING_FRONT
                    faceExec.execute {
                        try {
                            val found = CameraFx.findPeople(bmp)
                            val rects = found.map { android.graphics.RectF(it.left * vw, it.top * vh, it.right * vw, it.bottom * vh) }
                            lastPeople = rects; lastPeopleAt = android.os.SystemClock.uptimeMillis()
                            if (peopleOn) {
                                val shown = rects.map { if (front) android.graphics.RectF(vw - it.right, it.top, vw - it.left, it.bottom) else it }
                                runOnUiThread { peopleOverlay.set(shown) }
                            }
                        } catch (_: Throwable) { } finally { peopleBusy.set(false) }
                    }
                } catch (_: Throwable) { peopleBusy.set(false) }
            }
            tv.postDelayed(this, 1000)
        }
    }

    private val zoomSteps = listOf(0.6f, 1f, 2f, 3f, 5f)
    private var zoomAnim: android.animation.ValueAnimator? = null

    private fun zoomText(z: Float) = "%.1f".format(Locale.US, z).removeSuffix(".0")

    private fun animateZoom(to: Float) {
        zoomAnim?.cancel()
        zoomAnim = android.animation.ValueAnimator.ofFloat(zoom, to.coerceIn(minZoom(), maxZoom())).apply {
            duration = 220; addUpdateListener { setZoom(it.animatedValue as Float) }; start()
        }
    }

    /** White balance presets the camera offers. Auto is chosen explicitly, and the others fix a colour cast, e.g. Bulb takes the yellow out of warm lamps. */
    private fun wbModes(): List<Int> {
        val avail = chars?.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)?.toList().orEmpty()
        return listOf(CaptureRequest.CONTROL_AWB_MODE_AUTO, CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT, CaptureRequest.CONTROL_AWB_MODE_WARM_FLUORESCENT,
            CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT, CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT, CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT,
            CaptureRequest.CONTROL_AWB_MODE_SHADE).filter { it == CaptureRequest.CONTROL_AWB_MODE_AUTO || it in avail }
    }

    private fun awbMode(): Int = wbModes().getOrElse(wbIdx) { CaptureRequest.CONTROL_AWB_MODE_AUTO }

    private fun paintWb() {
        val m = awbMode()
        wbChip.text = when (m) {
            CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT -> "WB Bulb"
            CaptureRequest.CONTROL_AWB_MODE_WARM_FLUORESCENT -> "WB Warm tube"
            CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT -> "WB Tube"
            CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT -> "WB Daylight"
            CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT -> "WB Cloudy"
            CaptureRequest.CONTROL_AWB_MODE_SHADE -> "WB Shade"
            else -> "WB Auto"
        }
        wbChip.background = shape(if (m == CaptureRequest.CONTROL_AWB_MODE_AUTO) 0x66000000 else p.accent, 16)
        wbChip.setTextColor(if (m == CaptureRequest.CONTROL_AWB_MODE_AUTO) 0xFFFFFFFF.toInt() else p.onAccent)
    }

    /** The live filter is a colour matrix on the viewfinder itself (the camera's own effect modes are missing on many phones). */
    private fun applyFilterPreview() {
        val m = CameraFx.filterMatrix(effectIdx)
        tv.setLayerPaint(Paint().apply { if (m != null) colorFilter = android.graphics.ColorMatrixColorFilter(m) })
    }

    private fun updateLevelSensor() {
        val sm = getSystemService(android.hardware.SensorManager::class.java)
        sm.unregisterListener(levelListener)
        levelView.visibility = if (levelOn) View.VISIBLE else View.GONE
        if (!levelOn) return
        val sensor = sm.getDefaultSensor(android.hardware.Sensor.TYPE_GRAVITY) ?: sm.getDefaultSensor(android.hardware.Sensor.TYPE_ACCELEROMETER)
        if (sensor == null) { Toast.makeText(this, "No tilt sensor on this phone", Toast.LENGTH_SHORT).show(); levelOn = false; levelView.visibility = View.GONE; paintTools(); return }
        sm.registerListener(levelListener, sensor, android.hardware.SensorManager.SENSOR_DELAY_UI)
    }

    private fun paintTools() {
        fun on(v: TextView, active: Boolean) { v.background = shape(if (active) p.accent else 0x33FFFFFF, 16); v.setTextColor(if (active) p.onAccent else 0xFFFFFFFF.toInt()) }
        on(toolGrid, gridOn); on(toolHdr, hdrOn); on(toolFilter, effectIdx > 0); on(toolLevel, levelOn); on(toolClean, cleanOn); on(toolLook, CameraFx.lookOn); toolLook.text = if (CameraFx.lookOn && CameraFx.preset == 1) "Pro" else "Look"; on(toolPeople, peopleOn); on(toolPortrait, CameraFx.portraitOn); on(toolDoc, CameraFx.docOn); on(toolRtx, CameraFx.rtxOn); on(toolRes, hiRes); toolRes.text = if (hiRes) "Max" else "12MP"; on(toolStab, stabOn)
        val vid = mode == 1
        for (v in listOf(toolHdr, toolFilter, toolClean, toolLook, toolPeople, toolPortrait, toolDoc, toolRtx, toolFix, toolRes)) v.visibility = if (vid) View.GONE else View.VISIBLE
        toolStab.visibility = if (vid) View.VISIBLE else View.GONE
        secPhoto.visibility = if (vid) View.GONE else View.VISIBLE; secVideo.visibility = if (vid) View.VISIBLE else View.GONE; toolVid.visibility = if (vid) View.VISIBLE else View.GONE; toolLapse.visibility = if (vid) View.VISIBLE else View.GONE; toolLapse.text = if (lapseSec == 0) "Lapse off" else "Lapse ${lapseSec}s"; on(toolLapse, lapseSec > 0); toolVid.text = currentVid()?.third ?: "1080p30"
        toolFilter.text = CameraFx.filterNames[effectIdx]
        gridView.visibility = if (gridOn) View.VISIBLE else View.GONE
    }

    private fun isoRange(): Pair<Int, Int>? = chars?.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.let { it.lower to minOf(it.upper, 3200) }

    private fun expRange(): Pair<Double, Double>? = chars?.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let {
        maxOf(it.lower, 100_000L).toDouble() to minOf(it.upper, 250_000_000L).toDouble()
    }

    private fun minFocus() = chars?.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f

    /** While exposure is automatic the sliders show what the camera chose, so a manual change starts from a picture that looks right. */
    private fun syncProFromAuto() {
        if (!proAuto) return
        val ir = isoRange(); val er = expRange()
        if (ir != null && measuredIso > 0) proIso = ((measuredIso - ir.first).toFloat() / (ir.second - ir.first)).coerceIn(0f, 1f)
        if (er != null && measuredNs > 0) proShutter = (Math.log(measuredNs / er.first) / Math.log(er.second / er.first)).toFloat().coerceIn(0f, 1f)
        paintPro()
    }

    private fun leaveAuto() { if (proAuto) { syncProFromAuto(); proAuto = false } }

    private fun paintPro() {
        isoBar.value = proIso; shutterBar.value = proShutter; focusBar.value = proFocus
        val ir = isoRange()
        val iso = ir?.let { (it.first + (it.second - it.first) * proIso).toInt() }
        proIsoText.text = (if (proAuto) "ISO A " else "ISO ") + (iso ?: "")
        val er = expRange()
        proShutterText.text = (if (proAuto) "A " else "") + (er?.let {
            val ns = it.first * Math.pow(it.second / it.first, proShutter.toDouble())
            if (ns >= 1e9 / 2) "%.1f s".format(Locale.US, ns / 1e9) else "1/" + Math.round(1e9 / ns)
        } ?: "Shutter")
        val mf = minFocus()
        focusRow.visibility = if (mf > 0f) View.VISIBLE else View.GONE
        proFocusText.text = if (!proFocusManual) "AF" else if (proFocus < 0.02f) "MF ∞" else "MF %.1f m".format(Locale.US, 1f / (proFocus * mf))
        proAutoChip.background = shape(if (proAuto && !proFocusManual) p.accent else 0x33FFFFFF, 16)
        proAutoChip.setTextColor(if (proAuto && !proFocusManual) p.onAccent else 0xFFFFFFFF.toInt())
    }

    /** Tap to focus: a ring where you tapped, the camera meters and focuses there, and an exposure slider appears at the side. */
    private fun focusAt(x: Float, y: Float) {
        val c = chars ?: return
        val vw = tv.width.toFloat()
        focusRect = meteringAt(x, y) ?: return
        faceFocus = false; tapUntil = android.os.SystemClock.uptimeMillis() + 4000
        val shownX = if (facing == CameraCharacteristics.LENS_FACING_FRONT) vw - x else x
        focusRing.animate().cancel()
        focusRing.visibility = View.VISIBLE
        focusRing.x = shownX - dp(32) + (tv.parent as View).left; focusRing.y = y - dp(32)
        focusRing.scaleX = 1.5f; focusRing.scaleY = 1.5f; focusRing.alpha = 1f
        focusRing.animate().scaleX(1f).scaleY(1f).setStartDelay(0).setDuration(180).withEndAction { focusRing.animate().alpha(0f).setStartDelay(900).setDuration(300).withEndAction { focusRing.visibility = View.GONE; focusRing.alpha = 1f }.start() }.start()
        evSlider.visibility = View.VISIBLE; evSlider.alpha = 1f
        evSlider.animate().cancel(); evSlider.animate().alpha(0f).setStartDelay(3500).setDuration(400).withEndAction { evSlider.visibility = View.GONE }.start()
        updatePreview()
        val af = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toList().orEmpty()
        if (CaptureRequest.CONTROL_AF_MODE_AUTO !in af || (c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) <= 0) return
        try {
            val cam = camera ?: return; val ps = previewSurface ?: return
            val b = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(ps); set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                applyZoom()
                set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(focusRect)); set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(focusRect))
                set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
            }
            session?.capture(b.build(), previewCb, handler)
        } catch (_: Exception) { }
    }

    /** Settings shared by the viewfinder and the photo: exposure compensation, HDR, filter, focus point and Pro manual exposure. */
    private fun applyCommon(b: CaptureRequest.Builder, still: Boolean) {
        val c = chars ?: return
        b.set(CaptureRequest.CONTROL_AWB_MODE, awbMode())
        val mf = minFocus()
        if (mode == 2 && proFocusManual && mf > 0f) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, proFocus * mf)   // diopters: 0 is infinity, the maximum is the closest focus
        }
        if (mode == 2 && !proAuto) {
            val isoR = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE); val expR = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            if (isoR != null && expR != null) {
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                b.set(CaptureRequest.SENSOR_SENSITIVITY, (isoR.lower + (minOf(isoR.upper, 3200) - isoR.lower) * proIso).toInt())
                val lo = maxOf(expR.lower, 100_000L).toDouble(); val hi = minOf(expR.upper, 250_000_000L).toDouble()
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, (lo * Math.pow(hi / lo, proShutter.toDouble())).toLong())
            }
            return
        }
        val ev = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        if (ev != null) {
            val t = (evValue - 0.5f) * 2f
            val user = (if (t >= 0) t * ev.upper else t * -ev.lower).toInt()
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, (user + autoEvIdx(c)).coerceIn(ev.lower, ev.upper))
        }
        val scenes = c.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES)
        if (hdrOn && scenes?.contains(CameraMetadata.CONTROL_SCENE_MODE_HDR) == true) {
            b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_USE_SCENE_MODE); b.set(CaptureRequest.CONTROL_SCENE_MODE, CameraMetadata.CONTROL_SCENE_MODE_HDR)
        }
        if (!still) focusRect?.let {
            if ((c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0) b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(it))
            if ((c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0) > 0) b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(it))
        }
    }

    private fun setMode(m: Int) {
        if (recording || lapse != null || m == mode) return
        mode = m
        photoLabel.setTextColor(if (m == 0) p.accent else 0xFFFFFFFF.toInt())
        videoLabel.setTextColor(if (m == 1) p.accent else 0xFFFFFFFF.toInt())
        proLabel.setTextColor(if (m == 2) p.accent else 0xFFFFFFFF.toInt())
        proBox.visibility = if (m == 2) View.VISIBLE else View.GONE
        if (m == 2) { proAuto = true; proFocusManual = false; syncProFromAuto() }
        paintTools()
        paintPro(); updatePreview()
        shutterDisc.background = circle(if (m == 1) 0xFFE5484D.toInt() else 0xFFFFFFFF.toInt())
        if (m == 1 && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2)
    }

    private fun onShutter() {
        if (mode == 1) {
            if (lapse != null) { stopLapse(); return }
            if (lapseSec > 0 && !recording) { startWithTimer { startLapse() }; return }
            if (recording) stopVideo() else startWithTimer { startVideo() }; return
        }
        startWithTimer { takePhoto() }
    }

    /** Self-timer: shows a big countdown, then runs [go]. */
    private fun startWithTimer(go: () -> Unit) {
        if (timerSec == 0) { go(); return }
        var left = timerSec
        countdown.visibility = View.VISIBLE
        val tick = object : Runnable {
            override fun run() {
                if (left <= 0) { countdown.visibility = View.GONE; go(); return }
                countdown.text = left.toString(); left--
                tv.postDelayed(this, 1000)
            }
        }
        tick.run()
    }

    private fun takePhoto() {
        if (waiting) return
        waiting = true
        val t0 = android.os.SystemClock.uptimeMillis()
        // Steady shutter: wait for the hand to settle, but never longer than a quarter of a second.
        val poll = object : Runnable {
            override fun run() {
                if (motion < 0.12f || android.os.SystemClock.uptimeMillis() - t0 > 250) prepareShot()
                else tv.postDelayed(this, 25)
            }
        }
        poll.run()
    }

    /** Waits for the autofocus to settle (it usually already has) and, when the flash may fire, for the flash metering, then shoots. */
    private fun prepareShot() {
        if (camera == null || session == null || previewSurface == null) { waiting = false; return }
        val needFlash = hasFlash() && flashMode != 0 && mode != 2
        val t0 = android.os.SystemClock.uptimeMillis()
        var phase = 0; var t1 = 0L
        val tick = object : Runnable {
            override fun run() {
                if (camera == null || session == null) { waiting = false; return }
                val now = android.os.SystemClock.uptimeMillis()
                if (phase == 0) {
                    val st = afState
                    val settled = st == null || st == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED || st == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                        st == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED || st == CaptureResult.CONTROL_AF_STATE_INACTIVE
                    if (!settled && now - t0 < 700) { tv.postDelayed(this, 30); return }
                    if (needFlash) { precapture(); phase = 1; t1 = now; tv.postDelayed(this, 150); return }
                } else if (aeState == CaptureResult.CONTROL_AE_STATE_PRECAPTURE && now - t1 < 1500) { tv.postDelayed(this, 30); return }
                waiting = false
                handler?.post { shoot() }
            }
        }
        tick.run()
    }

    /** Lets the camera meter for the flash (pre-flash) before a flash photo; without it flash shots come out dark or burnt. */
    private fun precapture() {
        val cam = camera ?: return; val s = session ?: return; val ps = previewSurface ?: return
        try {
            val b = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(ps)
                set(CaptureRequest.CONTROL_AF_MODE, afMode(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE))
                set(CaptureRequest.CONTROL_AE_MODE, stillAeMode())
                applyZoom()
                set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START)
            }
            s.capture(b.build(), previewCb, handler)
        } catch (_: Exception) { }
    }

    /** The video formats this camera really offers: every 16:9 size from 720p up, at 30 fps and, where the camera can do it, 60 fps. */
    private fun videoOptions(): List<Triple<Size, Int, String>> {
        val c = chars ?: return emptyList()
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return emptyList()
        val maxAe = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.maxOfOrNull { it.upper } ?: 30
        val out = ArrayList<Triple<Size, Int, String>>()
        val sizes = map.getOutputSizes(android.media.MediaRecorder::class.java)?.filter { it.width * 9 == it.height * 16 && it.width in 1280..3840 }?.sortedByDescending { it.width } ?: emptyList()
        for (sz in sizes) {
            val dur = try { map.getOutputMinFrameDuration(android.media.MediaRecorder::class.java, sz) } catch (_: Exception) { 0L }
            val maxFps = if (dur > 0) (1_000_000_000L / dur).toInt() else 30
            val label = when { sz.width >= 3840 -> "4K"; sz.width >= 2560 -> "2K"; sz.width >= 1920 -> "1080p"; else -> "720p" }
            if (maxFps >= 58 && maxAe >= 60) out.add(Triple(sz, 60, label + "60"))
            out.add(Triple(sz, 30, label + "30"))
        }
        return out.distinctBy { it.third }
    }

    private fun currentVid(): Triple<Size, Int, String>? {
        val o = videoOptions()
        return o.firstOrNull { it.third == vidSel } ?: o.firstOrNull { it.third == "1080p30" } ?: o.firstOrNull()
    }

    private fun startVideo() {
        val cam = camera ?: return
        if (recorder != null) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2); return }
        val sensors = getSystemService(android.hardware.SensorManager::class.java)
        val opt = currentVid()
        val fps = opt?.second ?: 30
        val heavy = fps > 30 || (opt?.first?.width ?: 0) > 1920   // the gyro pipeline is only used up to 1080p30
        if (stabOn && heavy) toast("Stabilization works up to 1080p30")
        val useStab = !heavy && stabOn && sensors.getDefaultSensor(android.hardware.Sensor.TYPE_GYROSCOPE) != null && tv.surfaceTexture != null && tv.width > 0 && previewSurface != null
        try {
            val map = chars?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
            val vs = opt?.first ?: map.getOutputSizes(android.media.MediaRecorder::class.java).filter { it.width * 9 == it.height * 16 && it.width <= 1920 }.maxByOrNull { it.width } ?: Size(1280, 720)
            recFps = fps
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, "AOS_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4")
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4"); put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/Camera")
            }
            val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return
            recUri = uri
            val fd = contentResolver.openFileDescriptor(uri, "w")
            if (fd == null) { try { contentResolver.delete(uri, null, null) } catch (_: Exception) {}; recUri = null; return }
            videoFd = fd
            // With gyro stabilisation the frames are drawn upright by us (portrait), without it the camera writes them sideways and a hint turns them.
            val rec = android.media.MediaRecorder(this).apply {
                setAudioSource(android.media.MediaRecorder.AudioSource.MIC)
                setVideoSource(android.media.MediaRecorder.VideoSource.SURFACE)
                setOutputFormat(android.media.MediaRecorder.OutputFormat.MPEG_4)
                setOutputFile(fd.fileDescriptor)
                setVideoEncodingBitRate(when { vs.width >= 3840 -> 45_000_000; vs.width >= 2560 -> 25_000_000; vs.width >= 1920 -> if (fps > 30) 22_000_000 else 14_000_000; else -> 8_000_000 }); setVideoFrameRate(fps)
                if (useStab) setVideoSize(vs.height, vs.width) else { setVideoSize(vs.width, vs.height); setOrientationHint(chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90) }
                setVideoEncoder(android.media.MediaRecorder.VideoEncoder.H264)
                setAudioEncoder(android.media.MediaRecorder.AudioEncoder.AAC); setAudioEncodingBitRate(128_000); setAudioSamplingRate(44100)
                prepare()
            }
            recorder = rec
            if (useStab) startStabilized(cam, rec, vs.height, vs.width) else startDirect(cam, rec)
        } catch (e: Exception) {
            toast("Video failed: ${e.message}")
            finishRecording(true)
        }
    }

    /** The camera writes straight into the recorder (and the hardware stabilisation, if the camera has any, is used). */
    private fun startDirect(cam: CameraDevice, rec: android.media.MediaRecorder) {
        val ps = previewSurface ?: return
        try { session?.close() } catch (_: Exception) {}
        @Suppress("DEPRECATION")
        cam.createCaptureSession(listOf(ps, rec.surface), object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                // Stop was tapped, or the screen was left, while the session was still being set up.
                if (recorder !== rec || camera !== cam) { try { s.close() } catch (_: Exception) {}; return }
                session = s
                try {
                    val b = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                        addTarget(ps); addTarget(rec.surface)
                        set(CaptureRequest.CONTROL_AF_MODE, afMode(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)); set(CaptureRequest.CONTROL_AWB_MODE, awbMode())
                        applyZoom()
                        if (recFps > 30) set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, android.util.Range(recFps, recFps))
                        stabilize(this, true, video = true)
                    }
                    s.setRepeatingRequest(b.build(), null, handler)
                    rec.start(); recording = true
                    runOnUiThread { shutterDisc.background = shape(0xFFE5484D.toInt(), 8); shutterDisc.scaleX = 0.6f; shutterDisc.scaleY = 0.6f }
                } catch (e: Exception) { toast("Video failed: ${e.message}"); finishRecording(true) }
            }
            override fun onConfigureFailed(s: CameraCaptureSession) { toast("Video failed"); finishRecording(true) }
        }, handler)
    }

    /** Gyro stabilisation: camera -> [GyroStabilizer] (OpenGL) -> recorder and viewfinder. */
    private fun startStabilized(cam: CameraDevice, rec: android.media.MediaRecorder, recW: Int, recH: Int) {
        val c = chars ?: return
        val st = tv.surfaceTexture ?: return
        val view = previewSurface ?: return
        st.setDefaultBufferSize(tv.width, tv.height)
        val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 4.5f
        val phys = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val shortSide = phys?.let { minOf(it.width, it.height) }?.takeIf { it > 0f } ?: 3.6f
        val kx = 2f * focal / shortSide * zoom
        val sameClock = c.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) == CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        val front = facing == CameraCharacteristics.LENS_FACING_FRONT
        val so = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val build = {
            val stab = GyroStabilizer(this, front, so, preview.width, preview.height, kx, kx * 0.75f, sameClock, view, tv.width, tv.height, rec.surface, recW, recH)
            stabilizer = stab
            stab.start({ camSurface ->
                try {
                    @Suppress("DEPRECATION")
                    cam.createCaptureSession(listOf(camSurface), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            if (recorder !== rec || camera !== cam) { try { s.close() } catch (_: Exception) {}; return }
                            session = s
                            try {
                                val b = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                    addTarget(camSurface)
                                    set(CaptureRequest.CONTROL_AF_MODE, afMode(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)); set(CaptureRequest.CONTROL_AWB_MODE, awbMode())
                                    applyZoom()
                                    stabilize(this, false)   // optical stabilisation only; the gyro does the rest
                                }
                                s.setRepeatingRequest(b.build(), null, handler)
                                rec.start(); recording = true
                                runOnUiThread { shutterDisc.background = shape(0xFFE5484D.toInt(), 8); shutterDisc.scaleX = 0.6f; shutterDisc.scaleY = 0.6f }
                            } catch (e: Exception) { stabFailed(e.message) }
                        }
                        override fun onConfigureFailed(s: CameraCaptureSession) { stabFailed("camera session") }
                    }, handler)
                } catch (e: Exception) { stabFailed(e.message) }
            }, { why -> stabFailed(why) })
        }
        sessionClosedAction = { build() }
        val old = session; session = null
        if (old == null) { val a = sessionClosedAction; sessionClosedAction = null; a?.invoke() }
        else {
            try { old.close() } catch (_: Exception) {}
            // normally onClosed starts it; this is only for a camera that never reports the close
            handler?.postDelayed({ val a = sessionClosedAction; sessionClosedAction = null; a?.invoke() }, 800)
        }
    }

    /** The stabiliser could not start: give up this recording, and switch stabilisation off so the next one works the normal way. */
    private fun stabFailed(why: String?) {
        stabOn = false
        runOnUiThread { paintTools() }
        toast("Stabilization failed (${why ?: "unknown"}), try again without it")
        // not on the stabiliser's own thread: finishing waits for that thread to shut down
        handler?.post { finishRecording(true) } ?: finishRecording(true)
    }

    private fun stopVideo() = finishRecording(true)

    /** Time-lapse: grabs a frame of the viewfinder every [lapseSec] seconds and builds the film while shooting. */
    private fun startLapse() {
        if (lapse != null || recording) return
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "AOS_LAPSE_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4"); put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/Camera")
        }
        val uri = try { contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) } catch (_: Exception) { null } ?: run { toast("Could not save the video"); return }
        val fd = try { contentResolver.openFileDescriptor(uri, "w") } catch (_: Exception) { null }
        if (fd == null) { try { contentResolver.delete(uri, null, null) } catch (_: Exception) {}; toast("Could not save the video"); return }
        val t = try { TimeLapse(fd.fileDescriptor, 720, 960) } catch (e: Exception) {
            try { fd.close() } catch (_: Exception) {}; try { contentResolver.delete(uri, null, null) } catch (_: Exception) {}
            toast("Time-lapse failed: ${e.message}"); return
        }
        val ht = android.os.HandlerThread("lapse").also { it.start() }
        lapse = t; lapseFd = fd; lapseUri = uri; lapseThread = ht; lapseHandler = android.os.Handler(ht.looper)
        shutterDisc.background = shape(0xFFE5484D.toInt(), 8); shutterDisc.scaleX = 0.6f; shutterDisc.scaleY = 0.6f
        val tick = object : Runnable {
            override fun run() {
                val l = lapse ?: return
                val bmp = try { tv.getBitmap(720, 960) } catch (_: Exception) { null }
                if (bmp != null) lapseHandler?.post { try { l.add(bmp) } catch (_: Exception) { } finally { bmp.recycle() } }
                tv.postDelayed(this, lapseSec * 1000L)
            }
        }
        tick.run()
    }

    private fun stopLapse() {
        val l = lapse ?: return
        val fd = lapseFd; val uri = lapseUri; val ht = lapseThread; val lh = lapseHandler
        lapse = null; lapseFd = null; lapseUri = null; lapseThread = null; lapseHandler = null
        shutterDisc.background = circle(0xFFE5484D.toInt()); shutterDisc.scaleX = 1f; shutterDisc.scaleY = 1f
        lh?.post {
            val n = l.frames
            try { l.finish() } catch (_: Exception) { }
            try { fd?.close() } catch (_: Exception) { }
            ht?.quitSafely()
            if (uri != null) {
                if (n < 2) { try { contentResolver.delete(uri, null, null) } catch (_: Exception) {}; toast("Time-lapse too short, nothing saved") }
                else { toast("Time-lapse saved ($n frames)"); showThumb(uri) }
            }
        }
    }

    /** Stops and saves the video (or drops a broken one). Also used when the screen is left mid-recording, so the viewfinder never stays frozen. */
    private fun finishRecording(restartPreview: Boolean) {
        val rec = recorder
        val wasRecording = recording
        recording = false
        // Gyro stabilisation: first stop the camera and the drawing, so nothing writes into the recorder while it is being finished.
        stabilizer?.let { stab ->
            try { session?.close() } catch (_: Exception) {}
            session = null
            stab.stop(); stabilizer = null
        }
        var ok = wasRecording
        try { rec?.stop() } catch (_: Exception) { ok = false }
        try { rec?.release() } catch (_: Exception) {}
        recorder = null
        try { videoFd?.close() } catch (_: Exception) {}
        videoFd = null
        val uri = recUri; recUri = null
        if (uri != null) {
            if (ok) lastUri = uri else try { contentResolver.delete(uri, null, null) } catch (_: Exception) {}
        }
        runOnUiThread {
            shutterDisc.scaleX = 1f; shutterDisc.scaleY = 1f; shutterDisc.background = circle(if (mode == 1) 0xFFE5484D.toInt() else 0xFFFFFFFF.toInt())
            if (ok) Toast.makeText(this, "Video saved to DCIM/Camera", Toast.LENGTH_SHORT).show()
        }
        if (restartPreview && camera != null) { try { session?.close() } catch (_: Exception) {}; session = null; startPreview() }
        if (ok && uri != null) showThumb(uri)
    }

    private fun stillBuilder(cam: CameraDevice, r: ImageReader): CaptureRequest.Builder {
        val c = chars
        return cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(r.surface)
            set(CaptureRequest.CONTROL_AF_MODE, afMode(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE))
            set(CaptureRequest.JPEG_QUALITY, 97.toByte())
            // Best noise reduction and sharpening when the camera supports them (the default is a fast, softer pass).
            if (c?.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)?.contains(CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY) == true)
                set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
            set(CaptureRequest.CONTROL_AE_MODE, stillAeMode())
            if (flashMode == 0 && hasFlash()) set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
            set(CaptureRequest.JPEG_ORIENTATION, c?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90)
            applyZoom()
            stabilize(this, false)
            applyCommon(this, true)
        }
    }

    private fun hardwareHdr() = chars?.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES)?.contains(CameraMetadata.CONTROL_SCENE_MODE_HDR) == true

    private fun shoot() {
        CameraFx.sharp = if (zoom >= 1.8f && mode == 0) 0.8f else 0.3f
        CameraFx.noise = if (measuredIso >= 800) 1f else if (measuredIso >= 400) 0.75f else if (measuredIso >= 200) 0.5f else 0.3f
        if (cleanOn && mode == 0 && cleanFrames == null) { shootClean(); return }
        // Auto HDR: a scene with deep shadows and bright areas at once (sunny street, window) is shot as three exposures.
        val autoHdr = !hdrOn && mode == 0 && hdrFrames == null && stackFrames == null && highContrast()
        if (autoHdr) toast("Auto HDR: high-contrast scene")
        val night = if (autoHdr) 0 else nightShots()
        if (night > 0 && stackFrames == null && hdrFrames == null) { shootStack(night); return }
        val c = chars
        val range = c?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        if ((hdrOn || autoHdr) && mode == 0 && !hardwareHdr() && range != null && range.upper > 0 && range.lower < 0 && hdrFrames == null) shootHdr() else shootOnce()
    }

    /** Five shots 0.4 s apart; [CameraFx.cleanMedian] then removes whoever moved. The biggest face is treated as the main person and kept intact. */
    private fun shootClean() {
        val cam = camera ?: return; val s = session ?: return; val r = reader ?: return
        val vw = tv.width.toFloat(); val vh = tv.height.toFloat()
        val faces = lastFaces
        val now = android.os.SystemClock.uptimeMillis()
        val people = if (now - lastPeopleAt < 2500) lastPeople else emptyList()
        // The main person: the biggest face if there is one (its person frame grows it to the whole body); else the biggest whole person.
        val face = if (now - lastFacesAt < 1500 && vw > 0f) faces.maxByOrNull { it.width() * it.height() } else null
        val body = if (face != null) people.filter { it.contains(face.centerX(), face.centerY()) }.maxByOrNull { it.width() * it.height() } else people.maxByOrNull { it.width() * it.height() }
        cleanProtect = when {
            body != null && vw > 0f -> android.graphics.RectF(((body.left - body.width() * 0.05f) / vw).coerceIn(0f, 1f), ((body.top - body.height() * 0.05f) / vh).coerceIn(0f, 1f),
                ((body.right + body.width() * 0.05f) / vw).coerceIn(0f, 1f), ((body.bottom + body.height() * 0.05f) / vh).coerceIn(0f, 1f))
            face != null -> { val half = face.width() * 1.6f
                android.graphics.RectF(((face.centerX() - half) / vw).coerceIn(0f, 1f), ((face.top - face.height() * 0.4f) / vh).coerceIn(0f, 1f), ((face.centerX() + half) / vw).coerceIn(0f, 1f), 1f) }
            else -> null
        }
        val main = cleanProtect
        val others = if (body != null) people.size - 1 else if (face != null) faces.size - 1 else 0
        cleanFrames = ArrayList()
        toast(if (others > 0) "Clean: $others other people in the frame, hold still for 2 s" else "Clean: hold still for 2 s")
        runOnUiThread { shutterRing.animate().scaleX(1.12f).scaleY(1.12f).setDuration(90).withEndAction { shutterRing.animate().scaleX(1f).scaleY(1f).setDuration(120).start() }.start() }
        var n = 0
        val step = object : Runnable {
            override fun run() {
                if (cleanFrames == null || camera == null) return
                try {
                    val b = stillBuilder(cam, r)
                    b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    s.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) { cleanFrames = null; toast("Clean failed, try again") }
                    }, handler)
                } catch (_: Exception) { cleanFrames = null; return }
                n++
                if (n < 5) handler?.postDelayed(this, 400)
            }
        }
        step.run()
    }

    /** True when a good part of the viewfinder is very dark and another good part very bright (the camera cannot hold both). */
    private fun highContrast(): Boolean {
        return try {
            val bmp = tv.getBitmap(android.graphics.Bitmap.createBitmap(64, 86, android.graphics.Bitmap.Config.ARGB_8888))
            val px = IntArray(64 * 86); bmp.getPixels(px, 0, 64, 0, 0, 64, 86)
            var dark = 0; var bright = 0
            for (c in px) {
                val l = (0.299f * ((c shr 16) and 255) + 0.587f * ((c shr 8) and 255) + 0.114f * (c and 255))
                if (l < 40f) dark++ else if (l > 200f) bright++
            }
            dark > px.size * 0.15f && bright > px.size * 0.08f
        } catch (_: Throwable) { false }
    }

    /** How many shots to average: more when the camera had to push the ISO up (night, indoors); 0 for a normal bright photo. */
    private fun nightShots(): Int {
        if (mode != 0 || hdrOn || flashMode == 2) return 0
        val iso = measuredIso
        val byIso = if (iso >= 1200) 7 else if (iso >= 400) 5 else if (iso >= 220) 3 else 0
        // Zoom+: a zoomed photo is a stretched crop, so merging several shots of it gives a cleaner, slightly sharper picture.
        return if (zoom >= 1.8f) maxOf(byIso, 5) else byIso
    }

    /** Several identical shots in a burst; [CameraFx.stackMean] lines them up and averages them, which removes most of the noise. */
    private fun shootStack(n: Int) {
        val cam = camera ?: return; val s = session ?: return; val r = reader ?: return
        try {
            val list = ArrayList<CaptureRequest>()
            for (i in 0 until n) {
                val b = stillBuilder(cam, r)
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)   // no flash: the shots are added together instead
                list.add(b.build())
            }
            stackN = n; stackFrames = ArrayList()
            s.captureBurst(list, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) { stackFrames = null; toast("Night shot failed, try again") }
            }, handler)
            toast("Night: $n shots, hold still")
            runOnUiThread { shutterRing.animate().scaleX(1.12f).scaleY(1.12f).setDuration(90).withEndAction { shutterRing.animate().scaleX(1f).scaleY(1f).setDuration(120).start() }.start() }
        } catch (_: Exception) { stackFrames = null; shootOnce() }
    }

    private fun shootOnce() {
        val cam = camera ?: return; val s = session ?: return; val r = reader ?: return
        try {
            s.capture(stillBuilder(cam, r).build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) { toast("Photo failed, try again") }
            }, handler)
            // This runs on the camera thread, views may only be touched on the UI thread.
            runOnUiThread { shutterRing.animate().scaleX(1.12f).scaleY(1.12f).setDuration(90).withEndAction { shutterRing.animate().scaleX(1f).scaleY(1f).setDuration(120).start() }.start() }
        } catch (_: Exception) { toast("Photo failed, try again") }
    }

    /** HDR for cameras without an HDR mode: a quick burst of a dark, a normal and a bright frame, merged in [CameraFx.fuseHdr]. */
    private fun shootHdr() {
        val cam = camera ?: return; val s = session ?: return; val r = reader ?: return
        val range = chars?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: return
        val step = chars?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat()?.takeIf { it > 0f } ?: 0.33f
        val span = Math.round(2f / step)
        try {
            val list = ArrayList<CaptureRequest>()
            for (m in intArrayOf(-1, 0, 1)) {
                val b = stillBuilder(cam, r)
                val base = b.get(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION) ?: 0
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, (base + m * span).coerceIn(range.lower, range.upper))
                list.add(b.build())
            }
            hdrFrames = ArrayList()
            s.captureBurst(list, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) { hdrFrames = null; toast("HDR failed, try again") }
            }, handler)
            toast("HDR: hold still")
            runOnUiThread { shutterRing.animate().scaleX(1.12f).scaleY(1.12f).setDuration(90).withEndAction { shutterRing.animate().scaleX(1f).scaleY(1f).setDuration(120).start() }.start() }
        } catch (_: Exception) { hdrFrames = null; shootOnce() }
    }

    /** Every JPEG the camera delivers comes here: normal photos are saved, HDR frames are collected until all three are in. */
    private fun onJpeg(bytes: ByteArray) {
        val cf = cleanFrames
        if (cf != null) {
            cf.add(bytes)
            if (cf.size >= 5) {
                cleanFrames = null
                val all = ArrayList(cf); val prot = cleanProtect
                toast("Clean: merging…")
                mergeAsync(all, "Clean") { CameraFx.cleanMedian(all, prot, CameraFx.filterMatrix(effectIdx)) }
            }
            return
        }
        val sf = stackFrames
        if (sf != null) {
            sf.add(bytes)
            if (sf.size >= stackN) {
                stackFrames = null
                val all = ArrayList(sf)
                mergeAsync(all, "Night") { CameraFx.stackMean(all, CameraFx.filterMatrix(effectIdx)) }
            }
            return
        }
        val frames = hdrFrames
        if (frames == null) { save(bytes); return }
        frames.add(bytes)
        if (frames.size < 3) return
        hdrFrames = null
        val all = ArrayList(frames)
        mergeAsync(all, "HDR") { CameraFx.fuseHdr(all, CameraFx.filterMatrix(effectIdx)) }
    }

    /**
     * The middle shot is saved at once (so the photo is never lost and you can keep shooting); the merged version is made in the
     * background and then replaces it in the same file.
     */
    private fun mergeAsync(frames: List<ByteArray>, label: String, merge: () -> ByteArray?) {
        Thread {
            val quick = store(frames[frames.size / 2], false)
            toast("$label: saved, improving it in the background…")
            val out = try { merge() } catch (_: Throwable) { null }
            if (out == null) { toast("$label merge failed, kept the single shot"); return@Thread }
            if (quick != null) {
                try {
                    contentResolver.openOutputStream(quick, "wt")?.use { it.write(out) }
                    runOnUiThread { Toast.makeText(this, "$label: improved photo ready", Toast.LENGTH_SHORT).show() }
                    showThumb(quick, out, true)
                } catch (_: Exception) { store(out, true) }
            } else store(out, true)
        }.start()
    }

    private fun save(bytes: ByteArray) {
        val m = CameraFx.filterMatrix(effectIdx)
        if (m != null || CameraFx.lookOn || CameraFx.rtxOn) {
            Thread {
                val f = try { CameraFx.filterJpeg(bytes, m) } catch (_: Throwable) { null }
                if (f != null) store(f, true) else store(bytes, false)
            }.start()
            return
        }
        store(bytes, false)
    }

    /** Writes a JPEG to DCIM/Camera; [upright] is true when its pixels are already turned the right way up (no EXIF rotation). */
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode == 7 && resultCode == RESULT_OK && uri != null) {
            Toast.makeText(this, "Fixing the photo, a few seconds…", Toast.LENGTH_SHORT).show()
            Thread { enhancePicked(uri) }.start()
        }
    }

    /** Opens a photo picked from the gallery, repairs it with the camera's own algorithms and saves the result as a new photo (the original stays). */
    private fun enhancePicked(uri: android.net.Uri) {
        try {
            val deg = try {
                contentResolver.openInputStream(uri)?.use { ins ->
                    when (android.media.ExifInterface(ins).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) {
                        android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90
                        android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180
                        android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270
                        else -> 0
                    }
                } ?: 0
            } catch (_: Exception) { 0 }
            val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, b) }
            if (b.outWidth <= 0) { toast("Could not open that photo"); return }
            var sample = 1
            while ((b.outWidth / sample).toLong() * (b.outHeight / sample) > 10_000_000L) sample *= 2
            val bmp = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888 }) }
            if (bmp == null) { toast("Could not open that photo"); return }
            val out = try { CameraFx.enhance(bmp, deg) } finally { bmp.recycle() }
            store(out, true)
            runOnUiThread { Toast.makeText(this, "Fixed copy saved to DCIM/Camera", Toast.LENGTH_SHORT).show() }
        } catch (_: OutOfMemoryError) { toast("Photo is too big to fix on this phone")
        } catch (_: Throwable) { toast("Could not fix that photo") }
    }

    private fun store(bytes: ByteArray, upright: Boolean): android.net.Uri? {
        val name = "AOS_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date()) + ".jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name); put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Camera"); put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
        }
        val uri = try { contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) } catch (_: Exception) { null }
        if (uri == null) { toast("Could not save the photo"); return null }
        try { contentResolver.openOutputStream(uri)?.use { it.write(bytes) } } catch (_: Exception) { toast("Could not save the photo"); return null }
        lastUri = uri
        runOnUiThread { Toast.makeText(this, "Saved to DCIM/Camera", Toast.LENGTH_SHORT).show() }
        showThumb(uri, bytes, upright)
        return uri
    }

    /** The gallery thumbnail, upright: the system thumbnail honours the photo's rotation, which a plain decode of the JPEG does not. */
    private fun showThumb(uri: android.net.Uri, jpeg: ByteArray? = null, upright: Boolean = false) {
        val bmp = try { contentResolver.loadThumbnail(uri, Size(320, 320), null) } catch (_: Exception) {
            jpeg?.let {
                val raw = BitmapFactory.decodeByteArray(it, 0, it.size, BitmapFactory.Options().apply { inSampleSize = 8 })
                val deg = if (upright) 0 else chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                if (raw == null) null else android.graphics.Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, android.graphics.Matrix().apply { postRotate(deg.toFloat()) }, true)
            }
        }
        if (bmp != null) runOnUiThread { thumb.setImageBitmap(bmp) }
    }

    /** On opening, shows the newest photo or video in DCIM/Camera instead of an empty box. */
    private fun showLastThumb() {
        Thread {
            try {
                var bestUri: android.net.Uri? = null; var bestTime = -1L
                for (base in listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)) {
                    contentResolver.query(base, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATE_ADDED),
                        "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?", arrayOf("DCIM/Camera%"), "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { cur ->
                        if (cur.moveToFirst() && cur.getLong(1) > bestTime) { bestTime = cur.getLong(1); bestUri = ContentUris.withAppendedId(base, cur.getLong(0)) }
                    }
                }
                bestUri?.let { showThumb(it) }
            } catch (_: Exception) { }
        }.start()
    }
}

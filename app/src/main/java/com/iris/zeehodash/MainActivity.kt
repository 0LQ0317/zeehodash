package com.iris.zeehodash

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowInsets
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * ZeehoDash 主界面：连接极核 AE4 SE+ 升级版 5 寸仪表（800×480，C-LinkOS 2.0），
 * 通过 PXC 协议推流自绘仪表盘。
 */
class MainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private val state = DashState()
    private val renderer = DashboardRenderer()

    private lateinit var ipInput: EditText
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private lateinit var gpsCheck: CheckBox
    private lateinit var statusText: TextView
    private lateinit var logText: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var preview: PreviewView

    private val logLines = ArrayDeque<String>()
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Volatile
    private var client: PxcClient? = null
    private var sessionId = 0

    // 推流侧状态（视频线程串行调用；与 closeEncoder 共用 frameLock）
    private val frameLock = Any()
    private var encoder: H264Encoder? = null
    private var frameBitmap: Bitmap? = null
    private var frameCanvas: Canvas? = null
    private var frameW = 0
    private var frameH = 0

    // GPS 测速（可选）
    @Volatile
    private var gpsEnabled = false
    @Volatile
    private var gpsSpeedKmh: Float? = null
    private var locationManager: LocationManager? = null
    private var locationListener: LocationListener? = null

    private val ticker = object : Runnable {
        override fun run() {
            val speed = if (gpsEnabled) gpsSpeedKmh else null
            state.tick(System.currentTimeMillis(), speed)
            preview.invalidate()
            handler.postDelayed(this, 500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        handler.post(ticker)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        stopStreaming()
        stopGps()
        super.onDestroy()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val pad = dp(14)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(Color.rgb(10, 10, 12))
            setOnApplyWindowInsetsListener { v, insets ->
                val top: Int
                val bottom: Int
                if (Build.VERSION.SDK_INT >= 30) {
                    val bars = insets.getInsets(
                        WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                    )
                    top = bars.top
                    bottom = bars.bottom
                } else {
                    @Suppress("DEPRECATION")
                    top = insets.systemWindowInsetTop
                    @Suppress("DEPRECATION")
                    bottom = insets.systemWindowInsetBottom
                }
                v.setPadding(pad, pad + top, pad, pad + bottom)
                insets
            }
        }

        val title = TextView(this).apply {
            text = "ZeehoDash · AE4 SE+ 5″ 800×480 · PXC 推流"
            setTextColor(Color.WHITE)
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
        }
        root.addView(title)

        val ipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        ipInput = EditText(this).apply {
            hint = "仪表 IP（留空自动发现）"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            textSize = 14f
            setSingleLine(true)
        }
        ipRow.addView(ipInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        startButton = Button(this).apply {
            text = "开始投屏"
            setOnClickListener { startStreaming() }
        }
        ipRow.addView(startButton)
        root.addView(ipRow)

        val ctrlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        gpsCheck = CheckBox(this).apply {
            text = "GPS 测速（可选）"
            setTextColor(Color.LTGRAY)
            textSize = 12f
            setOnCheckedChangeListener { _, checked -> toggleGps(checked) }
        }
        ctrlRow.addView(gpsCheck)
        ctrlRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        stopButton = Button(this).apply {
            text = "停止"
            isEnabled = false
            setOnClickListener { stopStreaming() }
        }
        ctrlRow.addView(stopButton)
        root.addView(ctrlRow)

        statusText = TextView(this).apply {
            text = "待机：连上仪表 Wi-Fi 后点「开始投屏」"
            setTextColor(Color.rgb(120, 220, 255))
            textSize = 12f
            setPadding(0, dp(6), 0, dp(6))
        }
        root.addView(statusText)

        preview = PreviewView(this)
        root.addView(
            preview,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(200)
            )
        )

        logScroll = ScrollView(this).apply { setPadding(0, dp(8), 0, 0) }
        logText = TextView(this).apply {
            setTextColor(Color.rgb(180, 180, 185))
            textSize = 10f
            setTypeface(Typeface.MONOSPACE)
        }
        logScroll.addView(logText)
        root.addView(
            logScroll,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        setContentView(root)
    }

    // ---------- 推流 ----------

    private fun startStreaming() {
        client?.stop()
        val id = ++sessionId
        closeEncoder()

        val ip = ipInput.text.toString().trim()
        startButton.isEnabled = false
        stopButton.isEnabled = true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        statusText.text = if (ip.isEmpty()) "正在自动发现仪表…" else "正在连接 $ip…"
        appendLog("开始投屏：${if (ip.isEmpty()) "自动发现" else ip}")

        val c = PxcClient(applicationContext, ip, Listener(id))
        c.frameProvider = FrameProvider { w, h -> produceFrame(w, h) }
        client = c
        c.start()
    }

    private fun stopStreaming() {
        sessionId++
        val c = client
        client = null
        c?.stop()
        closeEncoder()
        if (::startButton.isInitialized) {
            startButton.isEnabled = true
            stopButton.isEnabled = false
            statusText.text = "已停止"
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    /** 视频线程在仪表每次 0x72 拉帧时同步调用：绘制 → 编码 → 返回 Annex B 访问单元。 */
    private fun produceFrame(w: Int, h: Int): ByteArray? {
        synchronized(frameLock) {
            if (frameW != w || frameH != h || frameBitmap == null || encoder == null) {
                encoder?.close()
                encoder = null
                frameBitmap?.recycle()
                frameBitmap = null
                frameCanvas = null
                val bmp = try {
                    Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                } catch (e: Throwable) {
                    appendLog("创建画面失败 ${w}x$h: ${e.message}")
                    return null
                }
                frameBitmap = bmp
                frameCanvas = Canvas(bmp)
                frameW = w
                frameH = h
                encoder = try {
                    H264Encoder(w, h)
                } catch (e: Throwable) {
                    appendLog("编码器初始化失败: ${e.message}")
                    frameBitmap?.recycle()
                    frameBitmap = null
                    frameCanvas = null
                    return null
                }
                appendLog("编码器就绪 ${w}x$h")
            }
            val bmp = frameBitmap ?: return null
            val canvas = frameCanvas ?: return null
            val speed = if (gpsEnabled) gpsSpeedKmh else null
            state.tick(System.currentTimeMillis(), speed)
            renderer.draw(canvas, w, h, state)
            return try {
                encoder?.encode(bmp)
            } catch (e: Throwable) {
                appendLog("编码异常: ${e.message}")
                null
            }
        }
    }

    private fun closeEncoder() {
        synchronized(frameLock) {
            try {
                encoder?.close()
            } catch (_: Throwable) {
            }
            encoder = null
            frameBitmap?.recycle()
            frameBitmap = null
            frameCanvas = null
            frameW = 0
            frameH = 0
        }
    }

    // ---------- PXC 回调 ----------

    private inner class Listener(private val id: Int) : PxcListener {
        private fun active() = id == sessionId

        override fun onLog(line: String) {
            if (!active()) return
            runOnUiThread { if (active()) appendLog(line) }
        }

        override fun onStatus(status: String) {
            if (!active()) return
            runOnUiThread { if (active()) statusText.text = status }
        }

        override fun onReady(width: Int, height: Int) {
            if (!active()) return
            runOnUiThread {
                if (!active()) return@runOnUiThread
                statusText.text = "已连接 · 媒体协商 $width×$height · 等待拉帧"
                appendLog("媒体协商完成 ${width}x$height")
            }
        }

        override fun onKey(code: Int, type: Int) {
            if (!active()) return
            runOnUiThread {
                if (!active()) return@runOnUiThread
                state.handleKey(code, type)
                appendLog(String.format(Locale.US, "按键 0x%04X type=%d", code, type))
            }
        }

        override fun onTouch(x: Int, y: Int, slot: Int, down: Boolean) {
            if (!active()) return
            runOnUiThread {
                if (!active()) return@runOnUiThread
                appendLog("触摸 x=$x y=$y slot=$slot down=$down")
            }
        }

        override fun onStopped(error: String?) {
            if (!active()) return
            runOnUiThread {
                if (!active()) return@runOnUiThread
                statusText.text = if (error == null) "已停止" else "已断开：$error"
                if (error != null) appendLog("会话结束：$error")
                startButton.isEnabled = true
                stopButton.isEnabled = false
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                closeEncoder()
            }
        }
    }

    // ---------- GPS（可选） ----------

    private fun toggleGps(enabled: Boolean) {
        if (!enabled) {
            stopGps()
            return
        }
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), REQUEST_LOCATION)
            return
        }
        startGps()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_LOCATION) return
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        if (granted) {
            gpsCheck.isChecked = true
            startGps()
        } else {
            gpsCheck.isChecked = false
            appendLog("未授予定位权限，继续用演示数据")
        }
    }

    private fun startGps() {
        stopGps()
        val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                if (location.hasSpeed()) {
                    gpsSpeedKmh = location.speed * 3.6f
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {
            }

            override fun onProviderEnabled(provider: String) {
            }

            override fun onProviderDisabled(provider: String) {
            }
        }
        try {
            if (!lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                appendLog("GPS 未开启，继续用演示数据")
                gpsCheck.isChecked = false
                return
            }
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener)
            locationManager = lm
            locationListener = listener
            gpsEnabled = true
            appendLog("GPS 测速已开启")
        } catch (e: SecurityException) {
            appendLog("定位权限不可用：${e.message}")
            gpsCheck.isChecked = false
        }
    }

    private fun stopGps() {
        gpsEnabled = false
        gpsSpeedKmh = null
        val lm = locationManager
        val listener = locationListener
        if (lm != null && listener != null) {
            try {
                lm.removeUpdates(listener)
            } catch (_: Throwable) {
            }
        }
        locationManager = null
        locationListener = null
    }

    // ---------- 日志 ----------

    private fun appendLog(line: String) {
        if (!::logText.isInitialized) return
        val stamp = timeFormat.format(Date())
        logLines.addLast("$stamp  $line")
        while (logLines.size > 200) logLines.removeFirst()
        logText.text = logLines.joinToString("\n")
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    // ---------- 本地预览 ----------

    private inner class PreviewView(context: Context) : View(context) {
        private var previewBitmap: Bitmap? = null
        private var previewCanvas: Canvas? = null
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val dst = Rect()

        override fun onDraw(canvas: Canvas) {
            canvas.drawColor(Color.BLACK)
            val vw = width
            val vh = height
            if (vw <= 0 || vh <= 0) return

            var bmp = previewBitmap
            if (bmp == null) {
                bmp = Bitmap.createBitmap(800, 480, Bitmap.Config.ARGB_8888)
                previewBitmap = bmp
                previewCanvas = Canvas(bmp)
            }
            previewCanvas?.let { renderer.draw(it, bmp.width, bmp.height, state) }

            val scale = minOf(vw.toFloat() / bmp.width, vh.toFloat() / bmp.height)
            val dw = (bmp.width * scale).toInt()
            val dh = (bmp.height * scale).toInt()
            val left = (vw - dw) / 2
            val top = (vh - dh) / 2
            dst.set(left, top, left + dw, top + dh)
            canvas.drawBitmap(bmp, null, dst, paint)
        }
    }

    companion object {
        private const val REQUEST_LOCATION = 1001
    }
}

package com.overdrive.app.roadsense.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import com.overdrive.app.R
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Thin app-side touch strip for the native blind-spot lane.
 *
 * Video stays daemon-side in the SurfaceControl layer. This service only shows
 * buttons during reverse/debug sessions and forwards taps to the daemon's
 * loopback blind-spot API surface.
 */
class BlindSpotControlStripService : Service() {
    private val tag = "BlindSpot/Controls"

    private lateinit var windowManager: WindowManager
    private var overlayView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private var ioThread: HandlerThread? = null
    private var ioHandler: Handler? = null
    private val main = Handler(android.os.Looper.getMainLooper())
    private var pollRunnable: Runnable? = null

    private val buttons = linkedMapOf<String, ImageButton>()
    private var currentView = 3
    private var manualOverride = false
    private var reverseActive = false
    private var odAvailable = false

    override fun onCreate() {
        super.onCreate()
        Log.i(tag, "control strip created")
        createChannel()
        startForegroundCompat()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        ioThread = HandlerThread("blindspot-control-strip").also { it.start() }
        ioHandler = Handler(ioThread!!.looper)
        createOverlay()
        startPolling()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.i(tag, "control strip destroyed")
        pollRunnable?.let { ioHandler?.removeCallbacks(it) }
        ioThread?.quitSafely()
        ioThread = null
        ioHandler = null
        removeOverlay()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createOverlay() {
        if (overlayView != null) return
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(0xD0000000.toInt())
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(12, 12, 12, 12)
            gravity = Gravity.CENTER
        }
        overlayView = scroll
        scroll.addView(row)

        val leftCol = newColumn()
        val centerCol = newColumn()
        val rightCol = newColumn()

        addIconButton(leftCol, "wheelLf", R.drawable.ic_wheel_fl, "Left front wheel preset")
        addIconButton(leftCol, "left", R.drawable.ic_quadrant_left, "Left camera")
        addIconButton(leftCol, "wheelLr", R.drawable.ic_wheel_rl, "Left rear wheel preset")

        addIconButton(centerCol, "front", R.drawable.ic_quadrant_front, "Front camera")
        addIconButton(centerCol, "auto", R.drawable.ic_route, "Auto view")
        addIconButton(centerCol, "rear", R.drawable.ic_quadrant_rear, "Rear camera")

        addIconButton(rightCol, "wheelRf", R.drawable.ic_wheel_fr, "Right front wheel preset")
        addIconButton(rightCol, "right", R.drawable.ic_quadrant_right, "Right camera")
        addIconButton(rightCol, "wheelRr", R.drawable.ic_wheel_rr, "Right rear wheel preset")

        row.addView(leftCol, columnLayoutParams())
        row.addView(centerCol, columnLayoutParams())
        row.addView(rightCol, columnLayoutParams())

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        )
        lp.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        lp.y = 48
        layoutParams = lp
        try {
            windowManager.addView(scroll, lp)
            scroll.visibility = View.GONE
        } catch (_: Exception) {
            overlayView = null
        }
    }

    private fun removeOverlay() {
        overlayView?.let {
            try { windowManager.removeView(it) } catch (_: Exception) {}
        }
        overlayView = null
        buttons.clear()
    }

    private fun newColumn(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
    }

    private fun columnLayoutParams(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = 8; marginEnd = 8 }

    private fun addIconButton(parent: LinearLayout, key: String, iconRes: Int, contentDescription: String) {
        val button = ImageButton(this).apply {
            setImageResource(iconRes)
            setColorFilter(Color.WHITE)
            this.contentDescription = contentDescription
            scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
            setBackgroundColor(0xFF444444.toInt())
            setOnClickListener { onButton(key) }
            setPadding(16, 16, 16, 16)
        }
        val lp = LinearLayout.LayoutParams(
            dp(56),
            dp(56),
        )
        lp.topMargin = 6
        lp.bottomMargin = 6
        parent.addView(button, lp)
        buttons[key] = button
    }

    private fun onButton(key: String) {
        Log.i(tag, "button pressed: $key")
        when (key) {
            "auto" -> post("/api/bs/auto")
            "rear" -> post("/api/bs/view/3")
            "left" -> post("/api/bs/view/4")
            "right" -> post("/api/bs/view/2")
            "front" -> post("/api/bs/view/1")
            "wheelLf" -> post("/api/bs/view/9")
            "wheelLr" -> post("/api/bs/view/10")
            "wheelRf" -> post("/api/bs/view/11")
            "wheelRr" -> post("/api/bs/view/12")
        }
    }

    private fun startPolling() {
        if (pollRunnable != null) return
        pollRunnable = object : Runnable {
            override fun run() {
                val state = fetchState()
                if (state != null) {
                    main.post { applyState(state) }
                }
                ioHandler?.postDelayed(this, POLL_MS)
            }
        }
        ioHandler?.post(pollRunnable!!)
    }

    private fun fetchState(): JSONObject? {
        return try {
            val req = Request.Builder().url("$BASE_URL/api/bs/state").build()
            HTTP.newCall(req).execute().use { resp ->
                val body = resp.body?.string() ?: return null
                JSONObject(body)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun applyState(state: JSONObject) {
        val previousView = currentView
        val previousManual = manualOverride
        val previousReverse = reverseActive
        currentView = state.optInt("currentView", currentView)
        manualOverride = state.optBoolean("manualOverride", false)
        reverseActive = state.optBoolean("reverseActive", false)
        val triggerSource = state.optString("triggerSource", "none")
        val show = reverseActive || triggerSource == "debug"
        if (previousView != currentView || previousManual != manualOverride || previousReverse != reverseActive) {
            Log.i(tag, "state view=$currentView manual=$manualOverride reverse=$reverseActive trigger=$triggerSource")
        }
        overlayView?.visibility = if (show) View.VISIBLE else View.GONE
        updateButtonState()
    }

    private fun updateButtonState() {
        val activeBg = 0xFF2D6CDF.toInt()
        val idleBg = 0xFF444444.toInt()
        buttons.forEach { (key, button) ->
            val active = when (key) {
                "auto" -> reverseActive && !manualOverride
                "rear" -> manualOverride && currentView == 3
                "left" -> manualOverride && currentView == 4
                "right" -> manualOverride && currentView == 2
                "front" -> manualOverride && currentView == 1
                "wheelLf" -> manualOverride && currentView == 9
                "wheelLr" -> manualOverride && currentView == 10
                "wheelRf" -> manualOverride && currentView == 11
                "wheelRr" -> manualOverride && currentView == 12
                else -> false
            }
            button.setBackgroundColor(if (active) activeBg else idleBg)
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun post(path: String) {
        ioHandler?.post {
            try {
                val req = Request.Builder()
                    .url("$BASE_URL$path")
                    .post(RequestBody.create(null, ByteArray(0)))
                    .build()
                HTTP.newCall(req).execute().use { it.body?.string() }
            } catch (t: Throwable) {
                Log.w(tag, "post $path failed: ${t.message}")
            }
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Blind Spot Controls",
            NotificationManager.IMPORTANCE_MIN,
        )
        nm.createNotificationChannel(channel)
    }

    private fun startForegroundCompat() {
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setContentTitle("OverDrive blind-spot controls")
            .setContentText("Reverse camera controls ready")
            .build()
        startForeground(NOTIFICATION_ID, notification)
    }

    companion object {
        private const val CHANNEL_ID = "blindspot_controls"
        private const val NOTIFICATION_ID = 43012
        private const val BASE_URL = "http://127.0.0.1:8080"
        private const val POLL_MS = 300L

        private val HTTP: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(2, TimeUnit.SECONDS)
                .readTimeout(2, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .build()
        }

        @JvmStatic
        fun hasOverlayPermission(context: Context): Boolean = Settings.canDrawOverlays(context)

        @JvmStatic
        fun startIfPermitted(context: Context) {
            if (!hasOverlayPermission(context)) return
            val intent = Intent(context, BlindSpotControlStripService::class.java)
            context.startForegroundService(intent)
        }

        @JvmStatic
        fun stop(context: Context) {
            context.stopService(Intent(context, BlindSpotControlStripService::class.java))
        }
    }
}

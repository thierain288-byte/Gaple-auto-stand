package com.gaple.autostand

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import java.nio.ByteBuffer
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlin.math.abs

private const val PREFS_NAME = "gaple_autostand_prefs"
private const val KEY_MIN_ENEMIES = "min_enemies"
private const val KEY_CONFIRM_DELAY_MS = "confirm_delay_ms_v13"
private const val KEY_COIN_X = "coin_x_v2"
private const val KEY_COIN_Y = "coin_y_v2"

private const val ACTION_START = "com.gaple.autostand.ACTION_START"
private const val ACTION_STOP = "com.gaple.autostand.ACTION_STOP"
private const val ACTION_TOGGLE = "com.gaple.autostand.ACTION_TOGGLE"
private const val ACTION_CONFIG_CHANGED = "com.gaple.autostand.ACTION_CONFIG_CHANGED"

private const val EXTRA_RESULT_CODE = "result_code"
private const val EXTRA_RESULT_DATA = "result_data"

private const val STAND_COOLDOWN_MS = 280L
private const val TAP_DURATION_MS = 50L

private fun pollIntervalForDelay(confirmDelayMs: Long): Long = when {
    confirmDelayMs <= 100L -> 60L
    confirmDelayMs <= 250L -> 70L
    confirmDelayMs <= 500L -> 110L
    confirmDelayMs <= 1000L -> 160L
    else -> 220L
}

private fun requiredHitsForDelay(confirmDelayMs: Long): Int = when {
    confirmDelayMs <= 100L -> 1
    confirmDelayMs <= 250L -> 2
    confirmDelayMs <= 500L -> 3
    confirmDelayMs <= 1000L -> 4
    else -> 6
}

object AutoStandState {
    @Volatile
    var isRunning: Boolean = false

    @Volatile
    var isAutoEnabled: Boolean = true

    @Volatile
    var lastEnemies: Int = 0

    @Volatile
    var lastStandVisible: Boolean = false

    @Volatile
    var lastStatus: String = "Belum aktif"

    @Volatile
    var totalStands: Int = 0
}

class AutoStandTapService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Tidak perlu membaca event teks/aplikasi lain.
    }

    override fun onInterrupt() {
        // Tidak ada aksi tambahan.
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    companion object {
        @Volatile
        private var instance: AutoStandTapService? = null

        fun isConnected(): Boolean = instance != null

        fun tap(x: Float, y: Float, durationMs: Long = TAP_DURATION_MS): Boolean {
            val svc = instance ?: return false
            val path = Path().apply {
                moveTo(x, y)
                lineTo(x + 0.5f, y + 0.5f)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            return try {
                svc.dispatchGesture(gesture, null, null)
            } catch (_: Exception) {
                false
            }
        }
    }
}

class MainActivity : AppCompatActivity() {

    private lateinit var accStatusText: TextView
    private lateinit var serviceStatusText: TextView
    private lateinit var thresholdGroup: RadioGroup
    private lateinit var delayGroup: RadioGroup
    private lateinit var startBtn: Button
    private lateinit var stopBtn: Button

    private val mainHandler = Handler(Looper.getMainLooper())
    private val statusTicker = object : Runnable {
        override fun run() {
            refreshStatusLabels()
            mainHandler.postDelayed(this, 600L)
        }
    }

    private val notificationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        continueStartFlow()
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, AutoStandScreenService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, result.resultCode)
                putExtra(EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            Toast.makeText(
                this,
                "Auto Stand aktif! Buka Gaple PKV lalu duduk di meja.",
                Toast.LENGTH_LONG
            ).show()
            moveTaskToBack(true)
        } else {
            Toast.makeText(this, "Izin rekam layar dibatalkan.", Toast.LENGTH_SHORT).show()
        }
        refreshStatusLabels()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedMinEnemies = prefs.getInt(KEY_MIN_ENEMIES, 2).coerceIn(1, 3)
        val savedDelayMs = prefs.getLong(KEY_CONFIRM_DELAY_MS, 60L)

        val dp = { v: Int -> (v * resources.displayMetrics.density).toInt() }

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0B1117"))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(22), dp(20), dp(28))
        }
        scroll.addView(root)

        val title = TextView(this).apply {
            text = "Gaple Auto Stand v1.3 Turbo"
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F8FAFC"))
        }
        root.addView(title)

        val subtitle = TextView(this).apply {
            text = "100% lokal di HP (tanpa server, tanpa kode kamar, tanpa login). Otomatis tekan tombol STAND saat musuh masuk meja Gaple PKV."
            textSize = 13f
            setTextColor(Color.parseColor("#7DD3FC"))
            setPadding(0, dp(4), 0, dp(16))
        }
        root.addView(subtitle)

        val thresholdCard = makeCard(dp)
        thresholdCard.addView(TextView(this).apply {
            text = "Berdiri Otomatis Saat Musuh:"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(6))
        })

        thresholdGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
        }
        val rb1 = makeRadio(1, "Minimal 1 musuh (1, 2, atau 3 musuh)")
        val rb2 = makeRadio(2, "Minimal 2 musuh (Rekomendasi · 1 musuh tetap main)")
        val rb3 = makeRadio(3, "3 musuh penuh (1-2 musuh tetap main)")
        thresholdGroup.addView(rb1)
        thresholdGroup.addView(rb2)
        thresholdGroup.addView(rb3)
        thresholdGroup.check(savedMinEnemies)
        thresholdGroup.setOnCheckedChangeListener { _, checkedId ->
            val value = checkedId.coerceIn(1, 3)
            prefs.edit().putInt(KEY_MIN_ENEMIES, value).apply()
            notifyConfigChanged()
        }
        thresholdCard.addView(thresholdGroup)
        root.addView(thresholdCard, cardParams(dp))

        val delayCard = makeCard(dp)
        delayCard.addView(TextView(this).apply {
            text = "Kecepatan Konfirmasi Sebelum STAND:"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(6))
        })

        delayGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
        }
        val rbTurbo = makeRadio(60, "Turbo (~0.06 dtk · 1× cek · Paling Cepat · Rekomendasi)")
        val rbKilat = makeRadio(200, "Kilat (~0.14 dtk · 2× cek)")
        val rbFast = makeRadio(400, "Instan (~0.33 dtk · 3× cek)")
        val rbSafe = makeRadio(800, "Aman (~0.64 dtk · 4× cek)")
        val rbRelax = makeRadio(1500, "Santai (~1.3 dtk · 6× cek)")
        delayGroup.addView(rbTurbo)
        delayGroup.addView(rbKilat)
        delayGroup.addView(rbFast)
        delayGroup.addView(rbSafe)
        delayGroup.addView(rbRelax)
        val initialDelayId = when {
            savedDelayMs <= 100L -> 60
            savedDelayMs <= 250L -> 200
            savedDelayMs <= 500L -> 400
            savedDelayMs >= 1200L -> 1500
            else -> 800
        }
        delayGroup.check(initialDelayId)
        delayGroup.setOnCheckedChangeListener { _, checkedId ->
            val ms = when (checkedId) {
                60 -> 60L
                200 -> 200L
                400 -> 400L
                1500 -> 1500L
                else -> 800L
            }
            prefs.edit().putLong(KEY_CONFIRM_DELAY_MS, ms).apply()
            notifyConfigChanged()
        }
        delayCard.addView(delayGroup)
        root.addView(delayCard, cardParams(dp))

        val statusCard = makeCard(dp)
        accStatusText = TextView(this).apply {
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(6))
        }
        serviceStatusText = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#CBD5E1"))
        }
        statusCard.addView(accStatusText)
        statusCard.addView(serviceStatusText)
        root.addView(statusCard, cardParams(dp))

        val accBtn = makeButton(
            label = "1. AKTIFKAN AUTO-TAP (AKSESIBILITAS)",
            bgHex = "#1E293B",
            textHex = "#E2E8F0",
            dp = dp
        )
        accBtn.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (_: Exception) {
                Toast.makeText(this, "Buka Pengaturan -> Aksesibilitas -> Gaple Auto Stand", Toast.LENGTH_LONG).show()
            }
        }
        root.addView(accBtn, btnParams(dp))

        startBtn = makeButton(
            label = "2. MULAI PANTAU AUTO STAND",
            bgHex = "#0EA5E9",
            textHex = "#020617",
            dp = dp
        )
        startBtn.setOnClickListener {
            beginStartFlow()
        }
        root.addView(startBtn, btnParams(dp))

        stopBtn = makeButton(
            label = "BERHENTI",
            bgHex = "#7F1D1D",
            textHex = "#FEE2E2",
            dp = dp
        )
        stopBtn.setOnClickListener {
            val intent = Intent(this, AutoStandScreenService::class.java).apply {
                action = ACTION_STOP
            }
            startService(intent)
            AutoStandState.isRunning = false
            AutoStandState.lastStatus = "Dihentikan"
            refreshStatusLabels()
        }
        root.addView(stopBtn, btnParams(dp))

        val infoNote = TextView(this).apply {
            text = "Tips pakai:\n" +
                "• Mode Turbo memindai tiap 0.06 dtk & langsung tekan STAND (1× cek) + coba ulang tiap 0.28 dtk.\n" +
                "• Jika terasa terlalu sensitif, pindah ke Kilat (~0.14 dtk · 2× cek) tanpa perlu build ulang.\n" +
                "• Bulatan melayang bisa digeser. Ketuk bulatan untuk Pause (OFF) / Aktif (ON).\n" +
                "• Warna bulatan: Hijau 0M = sendiri, Kuning 1M = 1 musuh, Merah STAND! = langsung keluar, Oranye WAIT = ronde sudah jalan (tombol STAND disembunyikan PKV).\n" +
                "• Android 13+: jika Aksesibilitas terkunci ('Pengaturan terbatas'), buka Info Aplikasi -> titik 3 kanan atas -> Izinkan pengaturan terbatas."
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(10), 0, 0)
        }
        root.addView(infoNote)

        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        refreshStatusLabels()
        mainHandler.removeCallbacks(statusTicker)
        mainHandler.post(statusTicker)
    }

    override fun onPause() {
        mainHandler.removeCallbacks(statusTicker)
        super.onPause()
    }

    private fun makeCard(dp: (Int) -> Int): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#131C26"))
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), Color.parseColor("#243447"))
            }
        }
    }

    private fun cardParams(dp: (Int) -> Int): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = dp(12)
        }
    }

    private fun btnParams(dp: (Int) -> Int): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = dp(10)
        }
    }

    private fun makeRadio(idValue: Int, label: String): RadioButton {
        return RadioButton(this).apply {
            id = idValue
            text = label
            textSize = 13f
            setTextColor(Color.parseColor("#E2E8F0"))
            buttonTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#38BDF8"))
        }
    }

    private fun makeButton(
        label: String,
        bgHex: String,
        textHex: String,
        dp: (Int) -> Int
    ): Button {
        return Button(this).apply {
            text = label
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            setTextColor(Color.parseColor(textHex))
            minimumHeight = dp(48)
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = dp(12).toFloat()
            }
        }
    }

    private fun notifyConfigChanged() {
        sendBroadcast(Intent(ACTION_CONFIG_CHANGED).setPackage(packageName))
    }

    private fun beginStartFlow() {
        if (!AutoStandTapService.isConnected()) {
            Toast.makeText(
                this,
                "Aktifkan dulu izin Aksesibilitas (tombol 1)!",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        continueStartFlow()
    }

    private fun continueStartFlow() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(
                this,
                "Izinkan 'Tampilkan di atas aplikasi lain' lalu tekan tombol 2 lagi.",
                Toast.LENGTH_LONG
            ).show()
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (_: Exception) {
                // Abaikan jika ROM tidak membuka intent langsung
            }
            return
        }
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun refreshStatusLabels() {
        val accOk = AutoStandTapService.isConnected()
        if (accOk) {
            accStatusText.text = "Izin Auto-Tap (Aksesibilitas): AKTIF"
            accStatusText.setTextColor(Color.parseColor("#34D399"))
        } else {
            accStatusText.text = "Izin Auto-Tap (Aksesibilitas): BELUM AKTIF"
            accStatusText.setTextColor(Color.parseColor("#FB7185"))
        }

        val stateLabel = if (AutoStandState.isRunning) {
            if (AutoStandState.isAutoEnabled) "BERJALAN (ON)" else "DIJEDA (OFF)"
        } else {
            "BELUM MULAI"
        }
        val standText = if (AutoStandState.lastStandVisible) "Ada" else "Tidak"
        serviceStatusText.text =
            "Status: $stateLabel · Musuh: ${AutoStandState.lastEnemies} · STAND: $standText · Total Stand: ${AutoStandState.totalStands}x"
        stopBtn.visibility = if (AutoStandState.isRunning) View.VISIBLE else View.GONE
    }
}

class AutoStandScreenService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var projectionCallback: MediaProjection.Callback? = null

    private var windowManager: WindowManager? = null
    private var coinView: TextView? = null
    private var coinParams: WindowManager.LayoutParams? = null

    private var realScreenW = 720
    private var realScreenH = 1600
    private var captureW = 720
    private var captureH = 1600

    private var minEnemies = 2
    private var confirmDelayMs = 60L

    private var hitStreak = 0
    private var lastSeatMask = 0
    private var lastStandTapAt = 0L
    private var lastStandToastAt = 0L
    private var isProcessing = false
    private var isStopping = false
    private var pollScheduled = false

    private val configReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            loadConfig()
            hitStreak = 0
            lastSeatMask = 0
            updateCoinUi(AutoStandState.lastEnemies, false)
        }
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (isStopping || !AutoStandState.isRunning) {
                pollScheduled = false
                return
            }
            if (!isProcessing) {
                captureAndAnalyze()
            }
            mainHandler.postDelayed(this, pollIntervalForDelay(confirmDelayMs))
        }
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        loadConfig()
        createNotificationChannel()
        val filter = IntentFilter(ACTION_CONFIG_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(configReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(configReceiver, filter)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopAllAndSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE -> {
                AutoStandState.isAutoEnabled = !AutoStandState.isAutoEnabled
                hitStreak = 0
                updateCoinUi(AutoStandState.lastEnemies, false)
                updateNotification()
                return START_STICKY
            }
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    stopAllAndSelf()
                    return START_NOT_STICKY
                }
                loadConfig()
                startForegroundWithType()
                setupCapture(resultCode, resultData)
                showCoinOverlay()
                AutoStandState.isRunning = true
                AutoStandState.isAutoEnabled = true
                AutoStandState.totalStands = 0
                hitStreak = 0
                startPolling()
                updateNotification()
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        try {
            unregisterReceiver(configReceiver)
        } catch (_: Exception) {
            // Abaikan
        }
        cleanupResources()
        super.onDestroy()
    }

    private fun loadConfig() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        minEnemies = prefs.getInt(KEY_MIN_ENEMIES, 2).coerceIn(1, 3)
        confirmDelayMs = prefs.getLong(KEY_CONFIRM_DELAY_MS, 60L).coerceIn(50L, 3000L)
    }

    private fun startForegroundWithType() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Gaple Auto Stand",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val toggleIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, AutoStandScreenService::class.java).apply { action = ACTION_TOGGLE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, AutoStandScreenService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stateText = if (AutoStandState.isAutoEnabled) "ON (≥ $minEnemies musuh)" else "DIJEDA (OFF)"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("Gaple Auto Stand · $stateText")
            .setContentText("Musuh terdeteksi: ${AutoStandState.lastEnemies} · Total STAND: ${AutoStandState.totalStands}x")
            .setOngoing(true)
            .setContentIntent(openAppIntent)
            .addAction(
                0,
                if (AutoStandState.isAutoEnabled) "Jeda" else "Aktifkan",
                toggleIntent
            )
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    private fun updateNotification() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification())
        } catch (_: Exception) {
            // Abaikan
        }
    }

    private fun refreshDisplaySize() {
        val wm = windowManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            realScreenW = bounds.width().coerceAtLeast(360)
            realScreenH = bounds.height().coerceAtLeast(640)
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            realScreenW = metrics.widthPixels.coerceAtLeast(360)
            realScreenH = metrics.heightPixels.coerceAtLeast(640)
        }
        val portraitW = minOf(realScreenW, realScreenH)
        val portraitH = maxOf(realScreenW, realScreenH)
        // Gaple PKV selalu portrait: kunci koordinat tap ke orientasi portrait
        realScreenW = portraitW
        realScreenH = portraitH
        val scale = if (portraitW > 720) 720f / portraitW.toFloat() else 1f
        captureW = ((portraitW * scale).toInt() / 2) * 2
        captureH = ((portraitH * scale).toInt() / 2) * 2
    }

    private fun setupCapture(resultCode: Int, resultData: Intent) {
        cleanupCaptureOnly()
        refreshDisplaySize()

        val thread = HandlerThread("AutoStandCapture").apply { start() }
        captureThread = thread
        captureHandler = Handler(thread.looper)

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mpm.getMediaProjection(resultCode, resultData) ?: run {
            stopAllAndSelf()
            return
        }
        mediaProjection = mp

        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                mainHandler.post {
                    stopAllAndSelf()
                }
            }
        }
        projectionCallback = cb
        mp.registerCallback(cb, mainHandler)

        val reader = ImageReader.newInstance(captureW, captureH, PixelFormat.RGBA_8888, 2)
        imageReader = reader

        val density = resources.displayMetrics.densityDpi
        virtualDisplay = mp.createVirtualDisplay(
            "GapleAutoStandDisplay",
            captureW,
            captureH,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            captureHandler
        )
    }

    private fun startPolling() {
        if (!pollScheduled) {
            pollScheduled = true
            mainHandler.postDelayed(pollRunnable, 400L)
        }
    }

    private fun showCoinOverlay() {
        if (coinView != null) return
        val wm = windowManager ?: return
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val dp = { v: Int -> (v * resources.displayMetrics.density).toInt() }

        val view = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            minWidth = dp(58)
            minHeight = dp(58)
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // Default di bar hitam tengah atas agar tidak pernah menutupi kursi musuh
            x = prefs.getInt(KEY_COIN_X, ((realScreenW - dp(58)) / 2).coerceAtLeast(dp(12)))
            y = prefs.getInt(KEY_COIN_Y, dp(10))
        }

        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false

        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    if (abs(dx) > dp(6) || abs(dy) > dp(6)) {
                        moved = true
                    }
                    if (moved) {
                        params.x = (startX + dx).coerceIn(0, (realScreenW - dp(40)).coerceAtLeast(0))
                        params.y = (startY + dy).coerceIn(dp(4), (realScreenH - dp(40)).coerceAtLeast(dp(4)))
                        try {
                            wm.updateViewLayout(view, params)
                        } catch (_: Exception) {
                            // Abaikan
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        prefs.edit()
                            .putInt(KEY_COIN_X, params.x)
                            .putInt(KEY_COIN_Y, params.y)
                            .apply()
                    } else {
                        AutoStandState.isAutoEnabled = !AutoStandState.isAutoEnabled
                        hitStreak = 0
                        updateCoinUi(AutoStandState.lastEnemies, false)
                        updateNotification()
                        val msg = if (AutoStandState.isAutoEnabled) {
                            "Auto Stand AKTIF (≥ $minEnemies musuh)"
                        } else {
                            "Auto Stand DIJEDA"
                        }
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    }
                    true
                }
                else -> false
            }
        }

        coinView = view
        coinParams = params
        updateCoinUi(0, false)
        try {
            wm.addView(view, params)
        } catch (_: Exception) {
            coinView = null
        }
    }

    private fun updateCoinUi(enemies: Int, standTriggered: Boolean) {
        val view = coinView ?: return
        val dp = { v: Int -> (v * resources.displayMetrics.density).toInt() }
        val (bgColor, strokeColor, labelText) = when {
            !AutoStandState.isAutoEnabled -> Triple(
                "#CC334155",
                "#94A3B8",
                "OFF\n${enemies}M"
            )
            standTriggered || (AutoStandState.lastStandVisible && enemies >= minEnemies) -> Triple(
                "#E6BE123C",
                "#FDA4AF",
                "STAND!\n${enemies}M"
            )
            enemies >= minEnemies -> Triple(
                "#E6C2410C",
                "#FDBA74",
                "WAIT\n${enemies}M"
            )
            enemies >= 1 -> Triple(
                "#E6B45309",
                "#FCD34D",
                "ON\n${enemies}M"
            )
            else -> Triple(
                "#E6047857",
                "#6EE7B7",
                "ON\n0M"
            )
        }
        view.text = labelText
        view.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor(bgColor))
            setStroke(dp(2), Color.parseColor(strokeColor))
        }
    }

    private fun captureAndAnalyze() {
        val reader = imageReader ?: return
        isProcessing = true
        val handler = captureHandler
        if (handler == null) {
            isProcessing = false
            return
        }
        handler.post {
            try {
                val img = reader.acquireLatestImage() ?: return@post
                var res: DetectionResult? = null
                var frameW = 0
                var frameH = 0
                var isLandscape = false
                try {
                    val plane = img.planes[0]
                    val buffer = plane.buffer
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    frameW = img.width
                    frameH = img.height
                    if (frameW > frameH) {
                        isLandscape = true
                    } else if (frameW > 0 && frameH > 0 && pixelStride >= 3 && rowStride >= frameW * pixelStride) {
                        res = analyzeGapleBuffer(buffer, frameW, frameH, pixelStride, rowStride)
                    }
                } finally {
                    img.close()
                }

                if (isLandscape) {
                    // Gaple PKV berjalan portrait; abaikan frame landscape.
                    mainHandler.post {
                        hitStreak = 0
                        lastSeatMask = 0
                        AutoStandState.lastStandVisible = false
                        updateCoinUi(AutoStandState.lastEnemies, false)
                    }
                    return@post
                }

                val finalRes = res ?: return@post
                mainHandler.post {
                    handleDetectionResult(finalRes, frameW, frameH)
                }
            } catch (_: Exception) {
                // Frame dilewati dengan aman
            } finally {
                isProcessing = false
            }
        }
    }

    private data class DetectionResult(
        val isTable: Boolean,
        val enemies: Int,
        val seatMask: Int,
        val standVisible: Boolean,
        val standTapX: Float,
        val standTapY: Float
    )

    private fun isGreenFeltRgb(r: Int, g: Int, b: Int): Boolean {
        return g >= 50 && (g - r) >= 22 && (g - b) >= 20
    }

    private fun isBlueCircleRgb(r: Int, g: Int, b: Int): Boolean {
        return b > 125 && (b - r) > 60 && (b - g) > 20
    }

    private fun analyzeGapleBuffer(
        buf: ByteBuffer,
        w: Int,
        h: Int,
        pixelStride: Int,
        rowStride: Int
    ): DetectionResult {
        val basePos = buf.position()
        val bufLimit = buf.limit()
        val step = maxOf(1, w / 360)

        fun isFeltAt(x: Int, y: Int): Boolean {
            val off = basePos + y * rowStride + x * pixelStride
            if (off < 0 || off + 2 >= bufLimit) return false
            val r = buf.get(off).toInt() and 0xFF
            val g = buf.get(off + 1).toInt() and 0xFF
            val b = buf.get(off + 2).toInt() and 0xFF
            return isGreenFeltRgb(r, g, b)
        }

        fun isBlueAt(x: Int, y: Int): Boolean {
            val off = basePos + y * rowStride + x * pixelStride
            if (off < 0 || off + 2 >= bufLimit) return false
            val r = buf.get(off).toInt() and 0xFF
            val g = buf.get(off + 1).toInt() and 0xFF
            val b = buf.get(off + 2).toInt() and 0xFF
            return isBlueCircleRgb(r, g, b)
        }

        // Deteksi batas vertikal meja hijau lewat koridor antar kursi (x=0.31 dan x=0.69)
        val colA = (w * 0.31f).toInt().coerceIn(0, w - 1)
        val colB = (w * 0.69f).toInt().coerceIn(0, w - 1)
        var topFelt = -1
        var botFelt = -1
        var y = 0
        while (y < h) {
            if (isFeltAt(colA, y) || isFeltAt(colB, y)) {
                if (topFelt < 0) topFelt = y
                botFelt = y
            }
            y += step
        }

        val feltH = if (topFelt >= 0 && botFelt > topFelt) botFelt - topFelt else 0
        if (feltH < (h * 0.45f).toInt()) {
            return DetectionResult(false, 0, 0, false, 0f, 0f)
        }

        // Hitung 3 kursi lawan di atas meja (LEFT, CENTER, RIGHT)
        val seatY0 = (topFelt + feltH * 0.10f).toInt().coerceIn(0, h - 1)
        val seatY1 = (topFelt + feltH * 0.30f).toInt().coerceIn(seatY0 + 1, h - 1)

        // Penjaga akurasi: koridor antar kursi harus dominan hijau meja (anti popup/transisi)
        var corrTotal = 0
        var corrFelt = 0
        var cy = seatY0
        while (cy < seatY1) {
            corrTotal += 2
            if (isFeltAt(colA, cy)) corrFelt++
            if (isFeltAt(colB, cy)) corrFelt++
            cy += step
        }
        if (corrTotal == 0 || (corrFelt.toFloat() / corrTotal.toFloat()) < 0.65f) {
            return DetectionResult(false, 0, 0, false, 0f, 0f)
        }

        val seatRanges = arrayOf(
            Pair(0.04f, 0.28f), // bit 0: LEFT
            Pair(0.36f, 0.64f), // bit 1: CENTER
            Pair(0.72f, 0.96f)  // bit 2: RIGHT
        )

        var occupied = 0
        var seatMask = 0
        for (seatIdx in seatRanges.indices) {
            val (xf0, xf1) = seatRanges[seatIdx]
            val x0 = (w * xf0).toInt().coerceIn(0, w - 1)
            val x1 = (w * xf1).toInt().coerceIn(x0 + 1, w - 1)
            var total = 0
            var nonFelt = 0
            var dark = 0
            var sy = seatY0
            while (sy < seatY1) {
                var sx = x0
                while (sx < x1) {
                    val off = basePos + sy * rowStride + sx * pixelStride
                    if (off >= 0 && off + 2 < bufLimit) {
                        val r = buf.get(off).toInt() and 0xFF
                        val g = buf.get(off + 1).toInt() and 0xFF
                        val b = buf.get(off + 2).toInt() and 0xFF
                        total++
                        if (!isGreenFeltRgb(r, g, b)) nonFelt++
                        if (r < 40 && g < 40 && b < 40) dark++
                    }
                    sx += step
                }
                sy += step
            }
            if (total > 0) {
                val nonFeltRatio = nonFelt.toFloat() / total.toFloat()
                val darkRatio = dark.toFloat() / total.toFloat()
                // Rentang atas 0.88 mencegah flash layar penuh/popup dianggap kursi musuh
                if (nonFeltRatio in 0.16f..0.90f && darkRatio >= 0.045f) {
                    occupied++
                    seatMask = seatMask or (1 shl seatIdx)
                }
            }
        }

        // Deteksi tombol STAND (panah biru atas di area tengah bawah, bukan SIT di kanan)
        val btnY0 = (botFelt + feltH * 0.08f).toInt().coerceIn(0, h - 1)
        val btnY1 = (h * 0.99f).toInt().coerceIn(btnY0 + 1, h - 1)

        val standX0 = (w * 0.33f).toInt().coerceIn(0, w - 1)
        val standX1 = (w * 0.47f).toInt().coerceIn(standX0 + 1, w - 1)
        var blueHits = 0
        var blueYSum = 0L

        var by = btnY0
        while (by < btnY1) {
            var bx = standX0
            while (bx < standX1) {
                if (isBlueAt(bx, by)) {
                    blueHits++
                    blueYSum += by.toLong()
                }
                bx += step
            }
            by += step
        }

        val sitX0 = (w * 0.67f).toInt().coerceIn(0, w - 1)
        val sitX1 = (w * 0.98f).toInt().coerceIn(sitX0 + 1, w - 1)
        var rightSitBlue = 0
        by = btnY0
        while (by < btnY1) {
            var bx = sitX0
            while (bx < sitX1) {
                if (isBlueAt(bx, by)) {
                    rightSitBlue++
                }
                bx += step
            }
            by += step
        }

        val minBlueHits = 12
        var standVisible = blueHits >= minBlueHits && rightSitBlue < (blueHits / 2)
        val tapX = w * 0.50f
        val tapY = if (blueHits > 0) (blueYSum.toFloat() / blueHits.toFloat()) else h * 0.89f

        if (standVisible) {
            // Cek area badan tombol STAND (bukan 1 titik agar tidak terkena garis huruf S-T-A-N-D)
            val bodyX0 = (w * 0.45f).toInt().coerceIn(0, w - 1)
            val bodyX1 = (w * 0.61f).toInt().coerceIn(bodyX0 + 1, w - 1)
            val bodyHalfH = maxOf(2, step * 3)
            val bodyY0 = (tapY.toInt() - bodyHalfH).coerceIn(0, h - 1)
            val bodyY1 = (tapY.toInt() + bodyHalfH).coerceIn(bodyY0, h - 1)
            var bodyTotal = 0
            var bodyBrightNeutral = 0
            var bodyY = bodyY0
            while (bodyY <= bodyY1) {
                var bodyX = bodyX0
                while (bodyX <= bodyX1) {
                    val off = basePos + bodyY * rowStride + bodyX * pixelStride
                    if (off >= 0 && off + 2 < bufLimit) {
                        val r = buf.get(off).toInt() and 0xFF
                        val g = buf.get(off + 1).toInt() and 0xFF
                        val b = buf.get(off + 2).toInt() and 0xFF
                        val brightness = (r + g + b) / 3
                        val chroma = maxOf(r, maxOf(g, b)) - minOf(r, minOf(g, b))
                        bodyTotal++
                        if (brightness >= 145 && chroma <= 60) {
                            bodyBrightNeutral++
                        }
                    }
                    bodyX += step
                }
                bodyY += step
            }
            if (bodyTotal == 0 || (bodyBrightNeutral.toFloat() / bodyTotal.toFloat()) < 0.40f) {
                standVisible = false
            }
        }

        return DetectionResult(true, occupied, seatMask, standVisible, tapX, tapY)
    }

    private fun handleDetectionResult(res: DetectionResult, bmpW: Int, bmpH: Int) {
        if (isStopping || !AutoStandState.isRunning) return

        val prevEnemies = AutoStandState.lastEnemies
        val prevStandVisible = AutoStandState.lastStandVisible
        AutoStandState.lastEnemies = if (res.isTable) res.enemies else 0
        AutoStandState.lastStandVisible = res.standVisible

        val now = System.currentTimeMillis()
        var triggered = false

        if (!AutoStandState.isAutoEnabled || !res.isTable || !res.standVisible || res.enemies < minEnemies) {
            hitStreak = 0
            lastSeatMask = 0
        } else {
            // Verifikasi konsistensi kursi antar frame: kursi yang sama harus tetap terisi
            if (hitStreak == 0) {
                hitStreak = 1
                lastSeatMask = res.seatMask
            } else {
                val sharedMask = lastSeatMask and res.seatMask
                if (Integer.bitCount(sharedMask) >= minEnemies) {
                    hitStreak++
                    lastSeatMask = res.seatMask
                } else {
                    hitStreak = 1
                    lastSeatMask = res.seatMask
                }
            }

            val neededHits = requiredHitsForDelay(confirmDelayMs)
            if (hitStreak >= neededHits && (now - lastStandTapAt) >= STAND_COOLDOWN_MS) {
                val scaleX = realScreenW.toFloat() / bmpW.toFloat()
                val scaleY = realScreenH.toFloat() / bmpH.toFloat()
                val screenX = (res.standTapX * scaleX).coerceIn(20f, realScreenW - 20f)
                val screenY = (res.standTapY * scaleY).coerceIn(20f, realScreenH - 20f)

                val ok = AutoStandTapService.tap(screenX, screenY, TAP_DURATION_MS)
                if (ok) {
                    lastStandTapAt = now
                    hitStreak = 0
                    lastSeatMask = 0
                    triggered = true
                    AutoStandState.totalStands++
                    if (now - lastStandToastAt >= 1200L) {
                        lastStandToastAt = now
                        Toast.makeText(
                            this,
                            "Auto Stand! (${res.enemies} musuh)",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                } else {
                    hitStreak = 0
                    lastSeatMask = 0
                    if (now - lastStandToastAt >= 2000L) {
                        lastStandToastAt = now
                        Toast.makeText(
                            this,
                            "Gagal tap STAND — cek izin Aksesibilitas",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }

        updateCoinUi(AutoStandState.lastEnemies, triggered)
        if (triggered || prevEnemies != AutoStandState.lastEnemies || prevStandVisible != AutoStandState.lastStandVisible) {
            updateNotification()
        }
    }

    private fun cleanupCaptureOnly() {
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
            // Abaikan
        }
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (_: Exception) {
            // Abaikan
        }
        imageReader = null

        val cb = projectionCallback
        if (cb != null) {
            try {
                mediaProjection?.unregisterCallback(cb)
            } catch (_: Exception) {
                // Abaikan
            }
        }
        projectionCallback = null

        try {
            mediaProjection?.stop()
        } catch (_: Exception) {
            // Abaikan
        }
        mediaProjection = null

        try {
            captureThread?.quitSafely()
        } catch (_: Exception) {
            // Abaikan
        }
        captureThread = null
        captureHandler = null
    }

    private fun cleanupResources() {
        isStopping = true
        mainHandler.removeCallbacks(pollRunnable)
        pollScheduled = false
        AutoStandState.isRunning = false
        cleanupCaptureOnly()
        val view = coinView
        if (view != null) {
            try {
                windowManager?.removeView(view)
            } catch (_: Exception) {
                // Abaikan
            }
        }
        coinView = null
        coinParams = null
    }

    private fun stopAllAndSelf() {
        cleanupResources()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    companion object {
        private const val CHANNEL_ID = "gaple_autostand_channel"
        private const val NOTIF_ID = 4101
    }
}

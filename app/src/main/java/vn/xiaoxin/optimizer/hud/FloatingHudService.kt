package vn.xiaoxin.optimizer.hud

import android.Manifest
import android.annotation.SuppressLint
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
import android.graphics.PixelFormat
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import vn.xiaoxin.optimizer.MainActivity
import vn.xiaoxin.optimizer.R
import vn.xiaoxin.optimizer.databinding.OverlayFloatingHudBinding
import vn.xiaoxin.optimizer.voice.VietnameseVoiceAssistant
import vn.xiaoxin.optimizer.voice.YoutubeMediaController
import vn.xiaoxin.optimizer.widget.RamBoostEngine
import vn.xiaoxin.optimizer.widget.XiaoxinBoostWidgetProvider
import kotlin.math.abs

/**
 * Real-Time Corner Floating HUD + Always-On Hands-Free "Tiểu Tân" Voice Assistant Service.
 */
class FloatingHudService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var windowManager: WindowManager? = null
    private var hudBinding: OverlayFloatingHudBinding? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private var wakeEngine: VoskWakeWordEngine? = null
    private var voiceAssistant: VietnameseVoiceAssistant? = null

    private var realtimeTickerJob: Job? = null
    private var autoCollapseJob: Job? = null

    @Volatile
    private var wakeModelReady = false

    @Volatile
    private var isCommandSessionActive = false

    @Volatile
    private var isScreenInteractive = true

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    isScreenInteractive = false
                    // 0.00% standby drain: cancel all timers and release microphone immediately!
                    realtimeTickerJob?.cancel()
                    autoCollapseJob?.cancel()
                    wakeEngine?.stopWakeListening()
                    voiceAssistant?.stopListening()
                    voiceAssistant?.stopSpeaking()
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    isScreenInteractive = true
                    updateRealtimeStatsOnHud()
                    startRealtimeHudTicker()
                    if (isWakeWordEnabled(this@FloatingHudService) && wakeModelReady && !isCommandSessionActive) {
                        wakeEngine?.startWakeListening()
                    }
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        isScreenInteractive = pm.isInteractive

        ContextCompat.registerReceiver(
            this,
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        initAssistantAndWakeWord()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_HUD) {
            setHudEnabled(this, false)
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_PAUSE_WAKE_TEMP) {
            wakeEngine?.stopWakeListening()
            updateDotState("⚪")
            return START_STICKY
        }

        startForegroundWithMicType(buildNotification("🟢 Siêu tiết kiệm pin • Gọi 'Tiểu Tân'"))
        // Avoid running duplicate RamGuardService when HUD already manages RAM & Widget
        try {
            stopService(Intent(this, vn.xiaoxin.optimizer.widget.RamGuardService::class.java))
        } catch (_: Throwable) {
        }
        ensureOverlayShown()

        if (intent?.action == ACTION_TRIGGER_VOICE_NOW) {
            triggerAssistantSession(fromWakeWord = false)
        } else if (wakeModelReady && !isCommandSessionActive && isWakeWordEnabled(this)) {
            wakeEngine?.startWakeListening()
        } else if (!isWakeWordEnabled(this)) {
            wakeEngine?.stopWakeListening()
            updateDotState("⚪")
        }

        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            unregisterReceiver(screenReceiver)
        } catch (_: Throwable) {
        }
        removeOverlay()
        realtimeTickerJob?.cancel()
        autoCollapseJob?.cancel()
        wakeEngine?.release()
        voiceAssistant?.destroy()
        scope.cancel()
    }

    private fun startForegroundWithMicType(notification: Notification) {
        val hasMicPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val fgType = if (hasMicPerm) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            ServiceCompat.startForeground(this, NOTIF_ID, notification, fgType)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun initAssistantAndWakeWord() {
        voiceAssistant = VietnameseVoiceAssistant(
            context = this,
            scope = scope,
            onStateChanged = { stateLabel, isListening ->
                hudBinding?.tvHudAiHeader?.text = stateLabel
                if (isListening) {
                    updateDotState("🔴")
                } else if (stateLabel.contains("đang trả lời")) {
                    updateDotState("🔵")
                } else {
                    // Finished command or speaking -> resume "Tiểu Tân" wake word after brief delay
                    if (isCommandSessionActive && !stateLabel.contains("Đang xử lý") && !stateLabel.contains("Đang nhận diện")) {
                        scheduleCollapseAndResumeWakeWord()
                    }
                }
            },
            onPartialSpeech = { partial ->
                if (partial.isNotEmpty()) {
                    hudBinding?.tvHudAiBody?.text = "🗣️ $partial"
                }
            },
            onTurnAdded = { role, message ->
                if (role == "user") {
                    hudBinding?.tvHudAiBody?.text = "🗣️ \"$message\"\n⏳ Đang thực hiện..."
                } else {
                    hudBinding?.tvHudAiBody?.text = "🤖 $message"
                    updateRealtimeStatsOnHud()
                    scheduleCollapseAndResumeWakeWord(delayMs = 5500L)
                }
            }
        )

        wakeEngine = VoskWakeWordEngine(
            context = this,
            onWakeWordDetected = {
                scope.launch(Dispatchers.Main) {
                    triggerAssistantSession(fromWakeWord = true)
                }
            },
            onQuickActionDetected = { action ->
                scope.launch(Dispatchers.Main) {
                    when (action) {
                        QuickWakeAction.SLEEP -> {
                            SleepShutdownManager.putTieuTanToSleep(this@FloatingHudService, speakFarewell = true)
                        }
                        QuickWakeAction.YOUTUBE_NEXT -> {
                            val msg = YoutubeMediaController.nextTrack(this@FloatingHudService)
                            Toast.makeText(applicationContext, "⏭️ $msg", Toast.LENGTH_SHORT).show()
                        }
                        QuickWakeAction.YOUTUBE_PREV -> {
                            val msg = YoutubeMediaController.previousTrack(this@FloatingHudService)
                            Toast.makeText(applicationContext, "⏮️ $msg", Toast.LENGTH_SHORT).show()
                        }
                        QuickWakeAction.YOUTUBE_PAUSE -> {
                            val msg = YoutubeMediaController.pausePlayback(this@FloatingHudService)
                            Toast.makeText(applicationContext, "⏸️ $msg", Toast.LENGTH_SHORT).show()
                        }
                        QuickWakeAction.YOUTUBE_RESUME -> {
                            val msg = YoutubeMediaController.resumePlayback(this@FloatingHudService)
                            Toast.makeText(applicationContext, "▶️ $msg", Toast.LENGTH_SHORT).show()
                        }
                        QuickWakeAction.YOUTUBE_EXIT -> {
                            val msg = YoutubeMediaController.exitYoutubeCompletely(this@FloatingHudService)
                            Toast.makeText(applicationContext, "🚪 $msg", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            },
            onEngineStatus = { ready, _ ->
                wakeModelReady = ready
                if (ready && isWakeWordEnabled(this) && isScreenInteractive && !isCommandSessionActive) {
                    updateDotState("🟢")
                    wakeEngine?.startWakeListening()
                }
            }
        )

        scope.launch {
            val hasMic = ContextCompat.checkSelfPermission(
                this@FloatingHudService,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (hasMic) {
                wakeEngine?.initializeModel()
            }
        }

        startRealtimeHudTicker()
    }

    private fun triggerAssistantSession(fromWakeWord: Boolean) {
        autoCollapseJob?.cancel()
        isCommandSessionActive = true
        wakeEngine?.stopWakeListening()

        if (fromWakeWord) {
            playWakeChime()
        }

        hudBinding?.apply {
            hudExpandedCard.visibility = View.VISIBLE
            tvHudAiHeader.text = if (fromWakeWord) {
                "🎙️ Dạ! Tiểu Tân đang nghe..."
            } else {
                "🎙️ Mời bạn nói tiếng Việt..."
            }
            tvHudAiBody.text = "Nói: 'Mở nhạc...', 'Tìm kiếm...', 'Chuyển bài', 'Thoát YouTube' hoặc hỏi AI..."
        }
        updateDotState("🔴")

        // Slight 120ms pause so AudioRecord closes cleanly before SpeechRecognizer opens mic
        scope.launch {
            delay(120L)
            voiceAssistant?.startListening()
        }
    }

    private fun scheduleCollapseAndResumeWakeWord(delayMs: Long = 3500L) {
        autoCollapseJob?.cancel()
        autoCollapseJob = scope.launch {
            delay(delayMs)
            collapseCardAndResumeWake()
        }
    }

    private fun collapseCardAndResumeWake() {
        autoCollapseJob?.cancel()
        hudBinding?.hudExpandedCard?.visibility = View.GONE
        isCommandSessionActive = false

        if (isWakeWordEnabled(this) && wakeModelReady && isScreenInteractive) {
            updateDotState("🟢")
            wakeEngine?.startWakeListening()
        } else {
            updateDotState("⚪")
        }
    }

    private fun playWakeChime() {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 75)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 130)
            scope.launch {
                delay(250L)
                try {
                    tg.release()
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun startRealtimeHudTicker() {
        realtimeTickerJob?.cancel()
        if (!isScreenInteractive) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager

        realtimeTickerJob = scope.launch {
            var tickCount = 0
            while (isActive && isScreenInteractive) {
                val snap = updateRealtimeStatsOnHud()
                tickCount++
                // Refresh Home Screen Widget gently every ~30s without a second service
                if (tickCount % 2 == 0) {
                    XiaoxinBoostWidgetProvider.refreshAllWidgets(this@FloatingHudService)
                }
                // Auto-clean if RAM > 82% (every ~10 mins cooldown)
                if (tickCount % 40 == 0 && snap.usedPercent >= 82) {
                    RamBoostEngine.boostNow(this@FloatingHudService, isAutoBackground = true)
                    XiaoxinBoostWidgetProvider.refreshAllWidgets(this@FloatingHudService)
                }
                val intervalMs = if (pm.isPowerSaveMode) 30_000L else 15_000L
                delay(intervalMs)
            }
        }
    }

    private fun updateRealtimeStatsOnHud() = RamBoostEngine.readMemorySnapshot(this).also { snap ->
        val wakeTag = if (isWakeWordEnabled(this)) "Tiểu Tân" else "HUD"
        hudBinding?.tvHudRealtimeStats?.text =
            "$wakeTag • RAM ${snap.usedPercent}% (${snap.availGbText}G trống)"
    }

    private fun updateDotState(dot: String) {
        hudBinding?.tvHudDot?.text = dot
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun ensureOverlayShown() {
        if (hudBinding != null) return
        if (!Settings.canDrawOverlays(this)) return

        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = wm

        val themedCtx = ContextThemeWrapper(this, R.style.Theme_XiaoxinOptimizer)
        val binding = OverlayFloatingHudBinding.inflate(LayoutInflater.from(themedCtx))
        hudBinding = binding

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val density = resources.displayMetrics.density
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = (16 * density).toInt()
            y = (42 * density).toInt()
        }
        layoutParams = params

        // Smooth drag anywhere on screen for the corner pill
        var initialX = 0
        var initialY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        val dragTouchListener = View.OnTouchListener { _, event ->
            val lp = layoutParams ?: return@OnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = lp.x
                    initialY = lp.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 6 || abs(dy) > 6) {
                        moved = true
                    }
                    // Because Gravity.END is used, moving right decreases x
                    lp.x = (initialX - dx).coerceAtLeast(0)
                    lp.y = (initialY + dy).coerceAtLeast(0)
                    try {
                        wm.updateViewLayout(binding.root, lp)
                    } catch (_: Throwable) {
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        // Tap on pill text toggles expanded view or opens MainActivity
                        if (binding.hudExpandedCard.visibility == View.VISIBLE) {
                            voiceAssistant?.stopSpeaking()
                            voiceAssistant?.stopListening()
                            collapseCardAndResumeWake()
                        } else {
                            triggerAssistantSession(fromWakeWord = false)
                        }
                    }
                    true
                }
                else -> false
            }
        }

        binding.tvHudRealtimeStats.setOnTouchListener(dragTouchListener)
        binding.tvHudDot.setOnTouchListener(dragTouchListener)

        binding.btnHudQuickMic.setOnClickListener {
            triggerAssistantSession(fromWakeWord = false)
        }

        binding.btnHudQuickBoost.setOnClickListener {
            binding.tvHudRealtimeStats.text = "⏳ Đang dọn RAM..."
            scope.launch {
                val out = RamBoostEngine.boostNow(this@FloatingHudService, isAutoBackground = false)
                XiaoxinBoostWidgetProvider.refreshAllWidgets(this@FloatingHudService)
                updateRealtimeStatsOnHud()
                val msg = if (out.freedMb > 0) {
                    "⚡ Tiểu Tân: Đã dọn +${out.freedMb} MB RAM! (Trống ${out.afterSnapshot.availGbText} GB)"
                } else {
                    "⚡ Tiểu Tân: RAM đang siêu sạch! (Trống ${out.afterSnapshot.availGbText} GB)"
                }
                Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnHudCloseCard.setOnClickListener {
            voiceAssistant?.stopSpeaking()
            voiceAssistant?.stopListening()
            collapseCardAndResumeWake()
        }

        binding.btnHudYtPrev.setOnClickListener {
            scope.launch {
                val msg = YoutubeMediaController.previousTrack(this@FloatingHudService)
                binding.tvHudAiBody.text = "⏮️ $msg"
                scheduleCollapseAndResumeWakeWord(3000L)
            }
        }
        binding.btnHudYtPlayPause.setOnClickListener {
            val msg = YoutubeMediaController.togglePlayPause(this@FloatingHudService)
            binding.tvHudAiBody.text = "⏯️ $msg"
            scheduleCollapseAndResumeWakeWord(3000L)
        }
        binding.btnHudYtNext.setOnClickListener {
            scope.launch {
                val msg = YoutubeMediaController.nextTrack(this@FloatingHudService)
                binding.tvHudAiBody.text = "⏭️ $msg"
                scheduleCollapseAndResumeWakeWord(3000L)
            }
        }
        binding.btnHudYtExit.setOnClickListener {
            scope.launch {
                val msg = YoutubeMediaController.exitYoutubeCompletely(this@FloatingHudService)
                binding.tvHudAiBody.text = "🚪 $msg"
                scheduleCollapseAndResumeWakeWord(2500L)
            }
        }

        updateRealtimeStatsOnHud()
        try {
            wm.addView(binding.root, params)
        } catch (_: Throwable) {
        }
    }

    private fun removeOverlay() {
        val view = hudBinding?.root ?: return
        try {
            windowManager?.removeView(view)
        } catch (_: Throwable) {
        } finally {
            hudBinding = null
        }
    }

    private fun buildNotification(statusText: String): Notification {
        val openPending = PendingIntent.getActivity(
            this,
            5001,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopPending = PendingIntent.getService(
            this,
            5002,
            Intent(this, FloatingHudService::class.java).apply { action = ACTION_STOP_HUD },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_bolt)
            .setContentTitle("HUD Thời Gian Thực & Trợ Lý 'Tiểu Tân'")
            .setContentText("$statusText • Nói 'Tiểu Tân' để gọi AI bất kỳ lúc nào")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Tắt HUD góc màn hình", stopPending)
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "HUD Góc Màn Hình & Từ khóa Tiểu Tân",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Hiển thị thông số RAM thời gian thực ở góc màn hình và lắng nghe từ khóa 'Tiểu Tân'"
                setShowBadge(false)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(ch)
        }
    }

    companion object {
        const val CHANNEL_ID = "xiaoxin_floating_hud_channel"
        const val NOTIF_ID = 2027

        const val ACTION_START_HUD = "vn.xiaoxin.optimizer.action.START_FLOATING_HUD"
        const val ACTION_STOP_HUD = "vn.xiaoxin.optimizer.action.STOP_FLOATING_HUD"
        const val ACTION_TRIGGER_VOICE_NOW = "vn.xiaoxin.optimizer.action.HUD_TRIGGER_VOICE"
        const val ACTION_PAUSE_WAKE_TEMP = "vn.xiaoxin.optimizer.action.HUD_PAUSE_WAKE_TEMP"

        private const val PREFS = "xiaoxin_hud_prefs"
        private const val KEY_HUD_ENABLED = "hud_enabled"
        private const val KEY_WAKE_WORD_ENABLED = "wake_word_tieu_tan_enabled"

        fun isHudEnabled(context: Context): Boolean {
            return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_HUD_ENABLED, true)
        }

        fun setHudEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_HUD_ENABLED, enabled)
                .apply()
        }

        fun isWakeWordEnabled(context: Context): Boolean {
            return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_WAKE_WORD_ENABLED, true)
        }

        fun setWakeWordEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_WAKE_WORD_ENABLED, enabled)
                .apply()
        }

        fun startHudIfAllowed(context: Context) {
            if (!isHudEnabled(context)) return
            if (!Settings.canDrawOverlays(context)) return
            try {
                val intent = Intent(context, FloatingHudService::class.java).apply {
                    action = ACTION_START_HUD
                }
                ContextCompat.startForegroundService(context.applicationContext, intent)
            } catch (_: Throwable) {
            }
        }
    }
}

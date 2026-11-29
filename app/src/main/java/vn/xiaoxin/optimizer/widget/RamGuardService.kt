package vn.xiaoxin.optimizer.widget

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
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

class RamGuardService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var monitorJob: Job? = null

    @Volatile
    private var isScreenInteractive: Boolean = true

    private var lastAutoCleanTimeMs: Long = 0L

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    isScreenInteractive = false
                    monitorJob?.cancel() // Zero CPU wakeups when screen is OFF!
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    isScreenInteractive = true
                    XiaoxinBoostWidgetProvider.refreshAllWidgets(this@RamGuardService)
                    updateGuardNotification()
                    startMonitorLoop()
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        isScreenInteractive = pm.isInteractive

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(
            this,
            screenStateReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        startMonitorLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_GUARD -> {
                RamBoostEngine.setBackgroundGuardEnabled(this, false)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_NOTIF_BOOST_NOW -> {
                startForegroundCompat(buildNotification())
                scope.launch {
                    val outcome = RamBoostEngine.boostNow(this@RamGuardService, isAutoBackground = false)
                    XiaoxinBoostWidgetProvider.refreshAllWidgets(this@RamGuardService)
                    updateGuardNotification()
                    val msg = if (outcome.freedMb > 0) {
                        "⚡ Đã giải phóng +${outcome.freedMb} MB RAM! (Trống ${outcome.afterSnapshot.availGbText} GB)"
                    } else {
                        "⚡ RAM đang sạch tối ưu! (Trống ${outcome.afterSnapshot.availGbText} GB)"
                    }
                    Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
                }
                return START_STICKY
            }
            else -> {
                startForegroundCompat(buildNotification())
                XiaoxinBoostWidgetProvider.refreshAllWidgets(this)
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            unregisterReceiver(screenStateReceiver)
        } catch (_: Throwable) {
        }
        monitorJob?.cancel()
        scope.cancel()
    }

    private fun startMonitorLoop() {
        monitorJob?.cancel()
        if (!isScreenInteractive) return
        monitorJob = scope.launch {
            while (isActive && isScreenInteractive) {
                // Yield to FloatingHudService if active so we never duplicate background polling
                if (vn.xiaoxin.optimizer.hud.FloatingHudService.isHudEnabled(this@RamGuardService) &&
                    android.provider.Settings.canDrawOverlays(this@RamGuardService)
                ) {
                    stopSelf()
                    break
                }

                val snap = RamBoostEngine.readMemorySnapshot(this@RamGuardService)
                val threshold = RamBoostEngine.getAutoCleanThreshold(this@RamGuardService)
                val now = System.currentTimeMillis()

                if (snap.usedPercent >= threshold && (now - lastAutoCleanTimeMs) > 10 * 60 * 1000L) {
                    lastAutoCleanTimeMs = now
                    RamBoostEngine.boostNow(this@RamGuardService, isAutoBackground = true)
                }

                XiaoxinBoostWidgetProvider.refreshAllWidgets(this@RamGuardService)
                updateGuardNotification()
                delay(45_000L)
            }
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun updateGuardNotification() {
        if (!RamBoostEngine.isBackgroundGuardEnabled(this)) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val snap = RamBoostEngine.readMemorySnapshot(this)
        val summary = RamBoostEngine.getLastSummary(this)

        val openAppPending = PendingIntent.getActivity(
            this,
            4001,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val boostPending = PendingIntent.getService(
            this,
            4002,
            Intent(this, RamGuardService::class.java).apply { action = ACTION_NOTIF_BOOST_NOW },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopPending = PendingIntent.getService(
            this,
            4003,
            Intent(this, RamGuardService::class.java).apply { action = ACTION_STOP_GUARD },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_bolt)
            .setContentTitle("RAM đang dùng: ${snap.usedGbText} / ${snap.totalGbText} GB (${snap.usedPercent}%)")
            .setContentText("$summary • Tự động dọn khi >${RamBoostEngine.getAutoCleanThreshold(this)}%")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openAppPending)
            .addAction(R.drawable.ic_stat_bolt, "⚡ Dọn RAM ngay", boostPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Tắt chạy nền", stopPending)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Xiaoxin RAM Guard (Chạy nền & Widget)",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Cập nhật thông số RAM thời gian thực cho Widget và tự động dọn RAM khi đầy"
                setShowBadge(false)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    companion object {
        const val CHANNEL_ID = "xiaoxin_ram_guard_channel"
        const val NOTIF_ID = 2026
        const val ACTION_START_GUARD = "vn.xiaoxin.optimizer.action.START_RAM_GUARD"
        const val ACTION_STOP_GUARD = "vn.xiaoxin.optimizer.action.STOP_RAM_GUARD"
        const val ACTION_NOTIF_BOOST_NOW = "vn.xiaoxin.optimizer.action.NOTIF_BOOST_NOW"

        fun startServiceSafely(context: Context) {
            if (!RamBoostEngine.isBackgroundGuardEnabled(context)) return
            try {
                val intent = Intent(context, RamGuardService::class.java).apply {
                    action = ACTION_START_GUARD
                }
                ContextCompat.startForegroundService(context.applicationContext, intent)
            } catch (_: Throwable) {
            }
        }
    }
}

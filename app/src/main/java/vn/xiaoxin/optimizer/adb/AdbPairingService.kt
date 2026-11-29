package vn.xiaoxin.optimizer.adb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.core.app.ServiceCompat
import io.github.muntashirakon.adb.android.AdbMdns
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import vn.xiaoxin.optimizer.MainActivity
import vn.xiaoxin.optimizer.R

class AdbPairingService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var pairingMdns: AdbMdns? = null
    private var connectMdns: AdbMdns? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    @Volatile
    private var detectedPairingPort: Int = -1

    @Volatile
    private var detectedConnectPort: Int = -1

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        acquireMulticastLock()
        startMdnsListeners()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SUBMIT_CODE -> {
                val remoteInput = RemoteInput.getResultsFromIntent(intent)
                val rawReply = remoteInput?.getCharSequence(KEY_PAIRING_REPLY)?.toString()?.trim() ?: ""
                handlePairingReply(rawReply)
                return START_NOT_STICKY
            }
            else -> {
                val notif = buildPairingNotification(
                    title = "Đang dò cổng Gỡ lỗi không dây...",
                    text = if (detectedPairingPort > 0) {
                        "Đã bắt được cổng $detectedPairingPort! Bấm 'Nhập mã 6 số' bên dưới."
                    } else {
                        "Hãy vào Gỡ lỗi không dây > Ghép nối bằng mã ghép nối, rồi bấm 'Nhập mã 6 số' tại đây."
                    },
                    includeReplyAction = true
                )
                startForegroundCompat(notif)
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        stopMdnsListeners()
        releaseMulticastLock()
        serviceScope.cancel()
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

    private fun acquireMulticastLock() {
        try {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wifi.createMulticastLock("xiaoxin_adb_mdns").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Throwable) {
        }
    }

    private fun releaseMulticastLock() {
        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        } catch (_: Throwable) {
        }
    }

    private fun startMdnsListeners() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            pairingMdns = AdbMdns(this, AdbMdns.SERVICE_TYPE_TLS_PAIRING) { _, port ->
                if (port > 0) {
                    detectedPairingPort = port
                    updateNotification(
                        title = "Đã tìm thấy cổng ghép nối: $port",
                        text = "Bấm 'Nhập mã 6 số' ngay tại thông báo này và nhập 6 chữ số trên màn hình!",
                        includeReplyAction = true
                    )
                    broadcastEvent("Đã phát hiện cổng Pairing: $port")
                }
            }.also { it.start() }

            connectMdns = AdbMdns(this, AdbMdns.SERVICE_TYPE_TLS_CONNECT) { _, port ->
                if (port > 0) {
                    detectedConnectPort = port
                    WirelessAdbShellEngine.saveLastConnectPort(this, port)
                }
            }.also { it.start() }
        } catch (_: Throwable) {
        }
    }

    private fun stopMdnsListeners() {
        try {
            pairingMdns?.stop()
        } catch (_: Throwable) {
        }
        try {
            connectMdns?.stop()
        } catch (_: Throwable) {
        }
    }

    private fun handlePairingReply(rawReply: String) {
        if (rawReply.isEmpty()) {
            updateNotification(
                title = "Chưa nhập mã!",
                text = "Hãy bấm 'Nhập mã 6 số' và gõ 6 chữ số (hoặc gõ: <cổng> <mã 6 số>).",
                includeReplyAction = true
            )
            return
        }

        updateNotification(
            title = "Đang ghép nối Wireless ADB...",
            text = "Vui lòng giữ nguyên màn hình mã ghép nối trong vài giây...",
            includeReplyAction = false
        )

        serviceScope.launch {
            // Support either "123456" (uses mDNS port) OR "39421 123456" / "39421:123456"
            val tokens = rawReply.split(Regex("[\\s:]+")).filter { it.isNotBlank() }
            var portToUse = detectedPairingPort
            var codeToUse = rawReply.trim()

            if (tokens.size >= 2) {
                val p = tokens[0].toIntOrNull()
                if (p != null && p in 1..65535) {
                    portToUse = p
                    codeToUse = tokens[1]
                }
            }

            // Wait up to 4 seconds if mDNS is still resolving pairing port
            var waited = 0
            while (portToUse <= 0 && waited < 4000) {
                delay(250)
                waited += 250
                portToUse = detectedPairingPort
            }

            if (portToUse <= 0) {
                updateNotification(
                    title = "ZUI chặn dò cổng tự động — Hãy nhập kèm cổng!",
                    text = "Bấm 'Nhập mã 6 số' và gõ theo cú pháp: CỔNG MÃ6SỐ (ví dụ: 39421 123456)",
                    includeReplyAction = true
                )
                return@launch
            }

            val (ok, message) = WirelessAdbShellEngine.pairAndConnect(
                context = this@AdbPairingService,
                pairingPort = portToUse,
                pairingCode = codeToUse,
                optionalConnectPort = detectedConnectPort
            )

            broadcastEvent(message)

            if (ok) {
                updateNotification(
                    title = "✅ Đã kết nối Wireless ADB thành công!",
                    text = "Bấm vào thông báo này để quay lại Xiaoxin Pad Pro Optimizer và xóa bloatware.",
                    includeReplyAction = false
                )
                delay(4000)
                stopSelf()
            } else {
                updateNotification(
                    title = "Ghép nối thất bại",
                    text = "$message — Bấm 'Nhập mã 6 số' để thử lại.",
                    includeReplyAction = true
                )
            }
        }
    }

    private fun broadcastEvent(msg: String) {
        sendBroadcast(
            Intent(ACTION_ADB_STATUS_CHANGED).apply {
                setPackage(packageName)
                putExtra(EXTRA_MESSAGE, msg)
            }
        )
    }

    private fun updateNotification(title: String, text: String, includeReplyAction: Boolean) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildPairingNotification(title, text, includeReplyAction))
    }

    private fun buildPairingNotification(
        title: String,
        text: String,
        includeReplyAction: Boolean
    ): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, AdbPairingService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_bolt)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(includeReplyAction)
            .setContentIntent(openAppIntent)

        if (includeReplyAction) {
            val remoteInput = RemoteInput.Builder(KEY_PAIRING_REPLY)
                .setLabel("Nhập mã 6 số (hoặc: Cổng Mã6Số)")
                .build()

            val replyPendingIntent = PendingIntent.getService(
                this,
                1,
                Intent(this, AdbPairingService::class.java).apply { action = ACTION_SUBMIT_CODE },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )

            val replyAction = NotificationCompat.Action.Builder(
                android.R.drawable.ic_menu_send,
                "Nhập mã 6 số",
                replyPendingIntent
            )
                .addRemoteInput(remoteInput)
                .setShowsUserInterface(false)
                .build()

            builder.addAction(replyAction)
            builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, "Dừng", stopIntent)
        }

        return builder.build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Ghép nối Wireless ADB nội bộ",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Nhập mã ghép nối 6 chữ số của Gỡ lỗi không dây ngay trên thanh thông báo"
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    companion object {
        const val CHANNEL_ID = "xiaoxin_adb_pairing_channel"
        const val NOTIF_ID = 2025

        const val ACTION_START = "vn.xiaoxin.optimizer.action.START_PAIRING"
        const val ACTION_STOP = "vn.xiaoxin.optimizer.action.STOP_PAIRING"
        const val ACTION_SUBMIT_CODE = "vn.xiaoxin.optimizer.action.SUBMIT_PAIRING_CODE"

        const val ACTION_ADB_STATUS_CHANGED = "vn.xiaoxin.optimizer.action.ADB_STATUS_CHANGED"
        const val EXTRA_MESSAGE = "extra_message"

        private const val KEY_PAIRING_REPLY = "key_pairing_reply"
    }
}

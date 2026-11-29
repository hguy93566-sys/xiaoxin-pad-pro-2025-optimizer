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

    private var pairingMdns: ZuiAdbMdnsDiscovery? = null
    private var connectMdns: ZuiAdbMdnsDiscovery? = null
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
                    title = "Sẵn sàng nhận mã 6 số (Tự quét cổng ZUI 16)",
                    text = if (detectedPairingPort > 0) {
                        "Đã bắt được cổng $detectedPairingPort! Bấm 'Nhập mã 6 số' bên dưới."
                    } else {
                        "Mở Gỡ lỗi không dây > Ghép nối bằng mã ghép nối, rồi bấm 'Nhập mã 6 số' và gõ 6 số (app sẽ tự quét cổng kể cả khi ZUI chặn mDNS!)."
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
            pairingMdns = ZuiAdbMdnsDiscovery(
                this,
                ZuiAdbMdnsDiscovery.TYPE_TLS_PAIRING
            ) { hostIp, port ->
                if (port > 0) {
                    detectedPairingPort = port
                    updateNotification(
                        title = "Đã bắt được cổng ghép nối: $hostIp:$port",
                        text = "Bấm 'Nhập mã 6 số' ngay tại đây và gõ 6 chữ số trên màn hình!",
                        includeReplyAction = true
                    )
                    broadcastEvent("Đã phát hiện cổng Pairing: $hostIp:$port")
                }
            }.also { it.start() }

            connectMdns = ZuiAdbMdnsDiscovery(
                this,
                ZuiAdbMdnsDiscovery.TYPE_TLS_CONNECT
            ) { _, port ->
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
                text = "Hãy bấm 'Nhập mã 6 số' và gõ 6 chữ số trên màn hình.",
                includeReplyAction = true
            )
            return
        }

        updateNotification(
            title = "Đang tự quét cổng & ghép nối ZUI 16...",
            text = "Vui lòng GIỮ NGUYÊN bảng mã 6 số trên màn hình trong 2 giây...",
            includeReplyAction = false
        )

        serviceScope.launch {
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

            // Note: Even if portToUse is -1 (ZUI blocked mDNS), pairAndConnect now automatically
            // scans all open local ports 30000..60999 in ~0.8s and pairs + connects!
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
                    text = "$message — Bấm vào đây để quay lại ứng dụng xóa app rác.",
                    includeReplyAction = false
                )
                delay(4500)
                stopSelf()
            } else {
                updateNotification(
                    title = "Ghép nối thất bại",
                    text = "$message — Giữ bảng mã mở và bấm 'Nhập mã 6 số' thử lại (hoặc gõ: Cổng Mã6Số).",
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
                .setLabel("Nhập 6 chữ số (vd: 123456)")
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

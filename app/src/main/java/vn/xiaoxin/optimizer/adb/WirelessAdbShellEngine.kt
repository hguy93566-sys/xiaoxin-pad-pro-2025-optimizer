package vn.xiaoxin.optimizer.adb

import android.content.Context
import android.os.Build
import io.github.muntashirakon.adb.AdbPairingRequiredException
import io.github.muntashirakon.adb.android.AndroidUtils
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import vn.xiaoxin.optimizer.shizuku.ShellResult
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentLinkedQueue

object WirelessAdbShellEngine {

    private const val PREFS_NAME = "wireless_adb_prefs"
    private const val KEY_LAST_PORT = "last_connect_port"
    private const val KEY_PAIRED_ONCE = "paired_once"
    private const val EXIT_MARKER = "__XIAOXIN_EXIT__:"

    private val mutex = Mutex()

    fun isConnected(context: Context): Boolean {
        return try {
            LocalAdbConnectionManager.getInstance(context).isConnected
        } catch (_: Throwable) {
            false
        }
    }

    fun hasPairedBefore(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_PAIRED_ONCE, false)
    }

    fun saveLastConnectPort(context: Context, port: Int) {
        if (port in 1..65535) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_LAST_PORT, port)
                .apply()
        }
    }

    fun getLastConnectPort(context: Context): Int {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_LAST_PORT, -1)
    }

    /**
     * Gets all candidate local IPs (ConnectivityManager Wi-Fi IPv4 first, then AndroidUtils, then 127.0.0.1).
     */
    fun getCandidateHosts(context: Context): List<String> {
        val list = mutableListOf<String>()
        list.addAll(ZuiAdbMdnsDiscovery.getLocalDeviceIps(context))
        try {
            val utilIp = AndroidUtils.getHostIpAddress(context)
            if (!utilIp.isNullOrBlank()) list.add(utilIp)
        } catch (_: Throwable) {
        }
        list.add("127.0.0.1")
        return list.distinct()
    }

    /**
     * Ultra-fast local loopback TCP port scanner (30000..60999) when ZUI blocks mDNS discovery.
     * Because packets to the tablet's own LAN IP route through the kernel local table, closed ports
     * return TCP RST in <0.1ms and the entire scan completes in ~0.5–1.2 seconds.
     */
    suspend fun scanOpenLocalEphemeralPorts(
        context: Context,
        range: IntRange = 30000..60999
    ): List<Pair<String, Int>> = withContext(Dispatchers.IO) {
        val hosts = getCandidateHosts(context)
        val primaryHost = hosts.firstOrNull { it != "127.0.0.1" } ?: "127.0.0.1"
        val found = ConcurrentLinkedQueue<Pair<String, Int>>()
        val chunks = range.chunked(750)

        coroutineScope {
            chunks.map { subRange ->
                async {
                    for (port in subRange) {
                        try {
                            Socket().use { s ->
                                s.reuseAddress = true
                                s.connect(InetSocketAddress(primaryHost, port), 30)
                                found.add(primaryHost to port)
                            }
                        } catch (_: Throwable) {
                        }
                    }
                }
            }.awaitAll()
        }
        found.toList()
    }

    suspend fun tryAutoConnect(context: Context): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val appCtx = context.applicationContext
                val manager = try {
                    LocalAdbConnectionManager.getInstance(appCtx)
                } catch (e: Throwable) {
                    return@withLock Pair(false, "Lỗi khởi tạo khóa ADB: ${e.message}")
                }

                if (manager.isConnected) {
                    return@withLock Pair(true, "Đã kết nối sẵn sàng với Wireless ADB nội bộ.")
                }

                val candidateHosts = getCandidateHosts(appCtx)

                // 1. Try saved connect port first (instant!)
                val lastPort = getLastConnectPort(appCtx)
                if (lastPort in 1..65535) {
                    for (host in candidateHosts) {
                        if (ZuiAdbMdnsDiscovery.isTcpPortOpen(host, lastPort, 200)) {
                            try {
                                if (manager.connect(host, lastPort)) {
                                    markPaired(appCtx)
                                    return@withLock Pair(
                                        true,
                                        "Đã kết nối lại Wireless ADB qua cổng $lastPort!"
                                    )
                                }
                            } catch (_: AdbPairingRequiredException) {
                                return@withLock Pair(
                                    false,
                                    "Cần ghép nối (Pair) mã 6 số lần đầu."
                                )
                            } catch (_: Throwable) {
                            }
                        }
                    }
                }

                // 2. Try ZUI-fixed mDNS discovery (2.2s timeout)
                val mdnsDeferred = CompletableDeferred<Pair<String, Int>>()
                val mdns = ZuiAdbMdnsDiscovery(
                    appCtx,
                    ZuiAdbMdnsDiscovery.TYPE_TLS_CONNECT
                ) { host, port ->
                    if (!mdnsDeferred.isCompleted) {
                        mdnsDeferred.complete(host to port)
                    }
                }
                mdns.start()
                val mdnsHit = withTimeoutOrNull(2200L) { mdnsDeferred.await() }
                mdns.stop()

                if (mdnsHit != null) {
                    try {
                        if (manager.connect(mdnsHit.first, mdnsHit.second)) {
                            saveLastConnectPort(appCtx, mdnsHit.second)
                            markPaired(appCtx)
                            return@withLock Pair(
                                true,
                                "Đã tự động kết nối Wireless ADB (${mdnsHit.first}:${mdnsHit.second})!"
                            )
                        }
                    } catch (_: AdbPairingRequiredException) {
                        return@withLock Pair(false, "Cần ghép nối mã 6 số lần đầu.")
                    } catch (_: Throwable) {
                    }
                }

                // 3. ZUI blocks mDNS? Scan open local ports 30000..60999 automatically!
                val openPorts = scanOpenLocalEphemeralPorts(appCtx)
                var pairingNeeded = false
                for ((host, port) in openPorts) {
                    try {
                        if (manager.connect(host, port)) {
                            saveLastConnectPort(appCtx, port)
                            markPaired(appCtx)
                            return@withLock Pair(
                                true,
                                "Đã tự quét & kết nối thành công cổng $port (vượt tường lửa mDNS ZUI)!"
                            )
                        }
                    } catch (_: AdbPairingRequiredException) {
                        pairingNeeded = true
                    } catch (_: Throwable) {
                    }
                }

                if (pairingNeeded) {
                    return@withLock Pair(
                        false,
                        "Phát hiện Gỡ lỗi không dây đang bật nhưng chưa Ghép nối mã 6 số! Hãy bấm 'Ghép nối ADB'."
                    )
                }

                // 4. Fallback TCP 5555
                for (host in candidateHosts) {
                    try {
                        if (manager.connect(host, 5555)) {
                            return@withLock Pair(true, "Đã kết nối ADB cổng 5555!")
                        }
                    } catch (_: Throwable) {
                    }
                }

                Pair(
                    false,
                    "Chưa thấy Gỡ lỗi không dây đang bật (hoặc chưa kết nối Wi-Fi). Hãy bật 'Gỡ lỗi không dây' trong Tùy chọn nhà phát triển!"
                )
            }
        }

    /**
     * Pairs with Wireless Debugging. If pairingPort <= 0 (because ZUI blocked mDNS),
     * automatically scans open local ports 30000..60999 to find the active Pairing Port!
     */
    suspend fun pairAndConnect(
        context: Context,
        pairingPort: Int,
        pairingCode: String,
        optionalConnectPort: Int = -1
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val appCtx = context.applicationContext
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                return@withLock Pair(false, "Gỡ lỗi không dây yêu cầu Android 11 trở lên.")
            }

            val cleanCode = pairingCode.trim()
            if (cleanCode.length != 6 || cleanCode.any { !it.isDigit() }) {
                return@withLock Pair(false, "Mã ghép nối phải gồm đúng 6 chữ số.")
            }

            val manager = try {
                LocalAdbConnectionManager.getInstance(appCtx)
            } catch (e: Throwable) {
                return@withLock Pair(false, "Lỗi khởi tạo chứng chỉ ADB: ${e.message}")
            }

            val candidateHosts = getCandidateHosts(appCtx)
            var paired = false
            var pairedPortUsed = pairingPort
            var lastErr = ""

            // Case 1: Known pairing port (from mDNS or user input)
            if (pairingPort in 1..65535) {
                for (host in candidateHosts) {
                    try {
                        if (manager.pair(host, pairingPort, cleanCode)) {
                            paired = true
                            break
                        }
                    } catch (e: Throwable) {
                        lastErr = e.message ?: e.javaClass.simpleName
                    }
                }
            }

            // Case 2: ZUI blocked mDNS (pairingPort <= 0) -> Auto-scan local open ports!
            var scannedOpenPorts: List<Pair<String, Int>> = emptyList()
            if (!paired) {
                scannedOpenPorts = scanOpenLocalEphemeralPorts(appCtx)
                for ((host, port) in scannedOpenPorts) {
                    if (port == optionalConnectPort) continue
                    try {
                        if (manager.pair(host, port, cleanCode)) {
                            paired = true
                            pairedPortUsed = port
                            break
                        }
                    } catch (e: Throwable) {
                        lastErr = e.message ?: e.javaClass.simpleName
                    }
                }
            }

            if (!paired) {
                val scannedHint = if (scannedOpenPorts.isEmpty()) {
                    "Không tìm thấy cổng mở nào (hãy giữ màn hình Mã 6 số đang mở!)."
                } else {
                    "Đã thử các cổng ${scannedOpenPorts.map { it.second }} nhưng mã không khớp ($lastErr)."
                }
                return@withLock Pair(false, "Ghép nối thất bại. $scannedHint")
            }

            markPaired(appCtx)

            // Immediately connect to the ADB Connect Port!
            if (optionalConnectPort in 1..65535) {
                for (host in candidateHosts) {
                    try {
                        if (manager.connect(host, optionalConnectPort)) {
                            saveLastConnectPort(appCtx, optionalConnectPort)
                            return@withLock Pair(
                                true,
                                "Ghép nối (cổng $pairedPortUsed) & kết nối (cổng $optionalConnectPort) thành công!"
                            )
                        }
                    } catch (_: Throwable) {
                    }
                }
            }

            // Scan/reuse open ports to connect automatically without asking user for Connect Port!
            val connectCandidates = scannedOpenPorts.ifEmpty { scanOpenLocalEphemeralPorts(appCtx) }
            for ((host, port) in connectCandidates) {
                if (port == pairedPortUsed) continue
                try {
                    if (manager.connect(host, port)) {
                        saveLastConnectPort(appCtx, port)
                        return@withLock Pair(
                            true,
                            "Ghép nối & tự quét kết nối thành công cổng $port!"
                        )
                    }
                } catch (_: Throwable) {
                }
            }

            Pair(
                true,
                "Đã ghép nối mã 6 số thành công! Hãy quay lại ứng dụng bấm 'Tự động kết nối'."
            )
        }
    }

    suspend fun connectWithPort(context: Context, connectPort: Int): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                if (connectPort !in 1..65535) {
                    return@withLock Pair(false, "Cổng kết nối phải nằm trong khoảng 1..65535.")
                }
                val appCtx = context.applicationContext
                val manager = try {
                    LocalAdbConnectionManager.getInstance(appCtx)
                } catch (e: Throwable) {
                    return@withLock Pair(false, "Lỗi khởi tạo ADB: ${e.message}")
                }

                val candidateHosts = getCandidateHosts(appCtx)
                var lastErr = ""
                for (host in candidateHosts) {
                    try {
                        if (manager.connect(host, connectPort)) {
                            saveLastConnectPort(appCtx, connectPort)
                            markPaired(appCtx)
                            return@withLock Pair(
                                true,
                                "Đã kết nối Wireless ADB trực tiếp qua $host:$connectPort!"
                            )
                        }
                    } catch (_: AdbPairingRequiredException) {
                        return@withLock Pair(
                            false,
                            "Máy chưa ghép nối với ứng dụng này! Hãy thực hiện bước Ghép nối mã 6 số trước."
                        )
                    } catch (e: Throwable) {
                        lastErr = e.message ?: e.javaClass.simpleName
                    }
                }

                Pair(
                    false,
                    "Không kết nối được cổng $connectPort ($lastErr). Hãy kiểm tra lại 5 số cổng ở dòng 'Địa chỉ IP và cổng'."
                )
            }
        }

    suspend fun runShell(context: Context, command: String): ShellResult =
        withContext(Dispatchers.IO) {
            val appCtx = context.applicationContext
            if (!isConnected(appCtx)) {
                val (reconnected, reason) = tryAutoConnect(appCtx)
                if (!reconnected) {
                    return@withContext ShellResult(false, reason)
                }
            }

            mutex.withLock {
                try {
                    val manager = LocalAdbConnectionManager.getInstance(appCtx)
                    val wrappedCmd = "$command; echo $EXIT_MARKER\$?"
                    val outputLines = mutableListOf<String>()
                    var exitCode = 0

                    manager.openStream("shell:$wrappedCmd").use { stream ->
                        BufferedReader(
                            InputStreamReader(stream.openInputStream(), StandardCharsets.UTF_8)
                        ).use { reader ->
                            var line: String? = reader.readLine()
                            while (line != null) {
                                if (line.startsWith(EXIT_MARKER)) {
                                    exitCode = line.removePrefix(EXIT_MARKER).trim().toIntOrNull() ?: 0
                                } else {
                                    outputLines.add(line)
                                }
                                line = reader.readLine()
                            }
                        }
                    }

                    val body = outputLines.joinToString("\n").trim()
                    val formatted = if (body.isEmpty()) "[exit=$exitCode] OK" else "[exit=$exitCode] $body"
                    val ok = exitCode == 0 &&
                        !body.contains("Failure [", ignoreCase = true) &&
                        !body.contains("SecurityException", ignoreCase = true)
                    ShellResult(ok, formatted)
                } catch (e: Throwable) {
                    ShellResult(
                        false,
                        "[exit=-1] Lỗi ADB nội bộ: ${e.message ?: e.javaClass.simpleName}"
                    )
                }
            }
        }

    private fun markPaired(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_PAIRED_ONCE, true)
            .apply()
    }
}

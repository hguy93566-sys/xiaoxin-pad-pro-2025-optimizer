package vn.xiaoxin.optimizer.adb

import android.content.Context
import android.os.Build
import io.github.muntashirakon.adb.AdbPairingRequiredException
import io.github.muntashirakon.adb.android.AndroidUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import vn.xiaoxin.optimizer.shizuku.ShellResult
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets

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

                // 1. Try mDNS autoConnect (TLS & TCP)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    try {
                        if (manager.autoConnect(appCtx, 4500)) {
                            markPaired(appCtx)
                            return@withLock Pair(true, "Đã tự động kết nối Wireless ADB thành công!")
                        }
                    } catch (_: AdbPairingRequiredException) {
                        return@withLock Pair(
                            false,
                            "Cần ghép nối (Pair) mã 6 số lần đầu trong Gỡ lỗi không dây."
                        )
                    } catch (_: Throwable) {
                    }
                }

                // 2. Try saved connect port on device IP & 127.0.0.1
                val lastPort = getLastConnectPort(appCtx)
                if (lastPort in 1..65535) {
                    val hostIp = try {
                        AndroidUtils.getHostIpAddress(appCtx)
                    } catch (_: Throwable) {
                        "127.0.0.1"
                    }
                    for (host in listOf(hostIp, "127.0.0.1").distinct()) {
                        try {
                            if (manager.connect(host, lastPort)) {
                                markPaired(appCtx)
                                return@withLock Pair(true, "Đã kết nối Wireless ADB qua cổng $lastPort!")
                            }
                        } catch (_: Throwable) {
                        }
                    }
                }

                // 3. Fallback TCP 5555
                try {
                    if (manager.connect("127.0.0.1", 5555)) {
                        return@withLock Pair(true, "Đã kết nối ADB cổng 5555!")
                    }
                } catch (_: Throwable) {
                }

                Pair(
                    false,
                    "Chưa tìm thấy cổng Gỡ lỗi không dây đang bật. Hãy bật Wireless Debugging (hoặc nhập cổng kết nối thủ công)."
                )
            }
        }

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
            if (pairingPort !in 1..65535) {
                return@withLock Pair(false, "Cổng ghép nối (Pairing Port) không hợp lệ.")
            }

            val manager = try {
                LocalAdbConnectionManager.getInstance(appCtx)
            } catch (e: Throwable) {
                return@withLock Pair(false, "Lỗi khởi tạo chứng chỉ ADB: ${e.message}")
            }

            val hostIp = try {
                AndroidUtils.getHostIpAddress(appCtx)
            } catch (_: Throwable) {
                "127.0.0.1"
            }

            var paired = false
            var lastErr = ""
            for (host in listOf(hostIp, "127.0.0.1").distinct()) {
                try {
                    if (manager.pair(host, pairingPort, cleanCode)) {
                        paired = true
                        break
                    }
                } catch (e: Throwable) {
                    lastErr = e.message ?: e.javaClass.simpleName
                }
            }

            if (!paired) {
                return@withLock Pair(
                    false,
                    "Ghép nối thất bại tại cổng $pairingPort. Kiểm tra lại mã 6 số hoặc cổng Pairing! ($lastErr)"
                )
            }

            markPaired(appCtx)

            // Now immediately connect!
            if (optionalConnectPort in 1..65535) {
                for (host in listOf(hostIp, "127.0.0.1").distinct()) {
                    try {
                        if (manager.connect(host, optionalConnectPort)) {
                            saveLastConnectPort(appCtx, optionalConnectPort)
                            return@withLock Pair(
                                true,
                                "Ghép nối & kết nối thành công cổng $optionalConnectPort!"
                            )
                        }
                    } catch (_: Throwable) {
                    }
                }
            }

            try {
                if (manager.autoConnect(appCtx, 6000)) {
                    return@withLock Pair(
                        true,
                        "Ghép nối & tự động kết nối Wireless ADB thành công!"
                    )
                }
            } catch (_: Throwable) {
            }

            Pair(
                true,
                "Đã ghép nối (Pair) thành công! Quay lại ứng dụng bấm 'Kết nối' (hoặc nhập Cổng kết nối trên màn hình Gỡ lỗi không dây)."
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

                val hostIp = try {
                    AndroidUtils.getHostIpAddress(appCtx)
                } catch (_: Throwable) {
                    "127.0.0.1"
                }

                var lastErr = ""
                for (host in listOf(hostIp, "127.0.0.1").distinct()) {
                    try {
                        if (manager.connect(host, connectPort)) {
                            saveLastConnectPort(appCtx, connectPort)
                            markPaired(appCtx)
                            return@withLock Pair(
                                true,
                                "Đã kết nối Wireless ADB trực tiếp qua cổng $connectPort!"
                            )
                        }
                    } catch (e: AdbPairingRequiredException) {
                        return@withLock Pair(
                            false,
                            "Máy chưa được ghép nối với ứng dụng này! Hãy thực hiện bước Ghép nối mã 6 số trước."
                        )
                    } catch (e: Throwable) {
                        lastErr = e.message ?: e.javaClass.simpleName
                    }
                }

                Pair(
                    false,
                    "Không kết nối được cổng $connectPort ($lastErr). Hãy chắc chắn bạn nhập đúng cổng ở dòng 'Địa chỉ IP và cổng' của Gỡ lỗi không dây."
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

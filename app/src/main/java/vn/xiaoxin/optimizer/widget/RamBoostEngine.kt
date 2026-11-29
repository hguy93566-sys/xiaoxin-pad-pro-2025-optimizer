package vn.xiaoxin.optimizer.widget

import android.app.ActivityManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import vn.xiaoxin.optimizer.adb.WirelessAdbShellEngine
import vn.xiaoxin.optimizer.data.ZuiBloatwareCatalog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

data class MemorySnapshot(
    val totalBytes: Long,
    val availBytes: Long,
    val usedBytes: Long,
    val usedPercent: Int
) {
    val totalGbText: String get() = String.format(Locale.US, "%.1f", totalBytes / 1073741824.0)
    val usedGbText: String get() = String.format(Locale.US, "%.1f", usedBytes / 1073741824.0)
    val availGbText: String get() = String.format(Locale.US, "%.1f", availBytes / 1073741824.0)
}

data class BoostOutcome(
    val freedMb: Long,
    val killedPackagesCount: Int,
    val usedAdbDeepClean: Boolean,
    val afterSnapshot: MemorySnapshot,
    val timestamp: String
)

object RamBoostEngine {

    private const val PREFS = "xiaoxin_ram_guard_prefs"
    private const val KEY_BG_GUARD_ENABLED = "bg_guard_enabled"
    private const val KEY_AUTO_CLEAN_THRESHOLD = "auto_clean_threshold"
    private const val KEY_LAST_SUMMARY = "last_boost_summary"

    private val SAFE_KEEP_ALIVE_PACKAGES = setOf(
        "com.google.android.inputmethod.latin",
        "com.vng.inputmethod.labankey",
        "com.supermanh.lanlink",
        "com.zing.zalo",
        "com.facebook.orca",
        "org.telegram.messenger",
        "com.whatsapp",
        "com.google.android.deskclock"
    )

    fun isBackgroundGuardEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_BG_GUARD_ENABLED, true)
    }

    fun setBackgroundGuardEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_BG_GUARD_ENABLED, enabled)
            .apply()
    }

    fun getAutoCleanThreshold(context: Context): Int {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_AUTO_CLEAN_THRESHOLD, 80)
    }

    fun getLastSummary(context: Context): String {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LAST_SUMMARY, "Chạy nền bảo vệ RAM • Chạm để tăng tốc")
            ?: "Chạy nền bảo vệ RAM"
    }

    fun saveLastSummary(context: Context, summary: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_SUMMARY, summary)
            .apply()
    }

    fun readMemorySnapshot(context: Context): MemorySnapshot {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)

        val total = memInfo.totalMem.coerceAtLeast(1L)
        val avail = memInfo.availMem.coerceIn(0L, total)
        val used = (total - avail).coerceAtLeast(0L)
        val pct = ((used.toDouble() / total.toDouble()) * 100.0).roundToInt().coerceIn(1, 99)

        return MemorySnapshot(
            totalBytes = total,
            availBytes = avail,
            usedBytes = used,
            usedPercent = pct
        )
    }

    suspend fun boostNow(context: Context, isAutoBackground: Boolean = false): BoostOutcome =
        withContext(Dispatchers.IO) {
            val appCtx = context.applicationContext
            val before = readMemorySnapshot(appCtx)
            val am = appCtx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val pm = appCtx.packageManager

            val installed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(0)
            }

            var killedCount = 0
            for (app in installed) {
                val pkg = app.packageName
                if (pkg == appCtx.packageName) continue
                if (pkg in SAFE_KEEP_ALIVE_PACKAGES) continue
                if (ZuiBloatwareCatalog.isProtected(pkg)) continue
                // Skip persistent core OS packages
                if ((app.flags and ApplicationInfo.FLAG_PERSISTENT) != 0) continue

                try {
                    am.killBackgroundProcesses(pkg)
                    killedCount++
                } catch (_: Throwable) {
                }
            }

            // Layer 2: Deep ADB am kill-all + cache trim if Local ADB / TCP 5555 is reachable
            var usedDeepAdb = false
            try {
                if (WirelessAdbShellEngine.isConnected(appCtx)) {
                    WirelessAdbShellEngine.runShell(
                        appCtx,
                        "am kill-all; pm trim-caches 999999999999999999"
                    )
                    usedDeepAdb = true
                } else {
                    // Quick check if local TCP 5555 is unlocked
                    val (connected, _) = WirelessAdbShellEngine.tryAutoConnect(appCtx)
                    if (connected) {
                        WirelessAdbShellEngine.runShell(
                            appCtx,
                            "am kill-all; pm trim-caches 999999999999999999"
                        )
                        usedDeepAdb = true
                    }
                }
            } catch (_: Throwable) {
            }

            System.gc()
            delay(400)

            val after = readMemorySnapshot(appCtx)
            val rawDiffMb = (after.availBytes - before.availBytes) / (1024L * 1024L)
            val freedMb = rawDiffMb.coerceAtLeast(0L)
            val timeStr = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())

            val tag = if (isAutoBackground) "Tự dọn nền" else "Đã dọn"
            val summary = if (freedMb > 0) {
                "$tag +${freedMb} MB lúc $timeStr"
            } else {
                "Máy đang tối ưu sạch lúc $timeStr"
            }
            saveLastSummary(appCtx, summary)

            BoostOutcome(
                freedMb = freedMb,
                killedPackagesCount = killedCount,
                usedAdbDeepClean = usedDeepAdb,
                afterSnapshot = after,
                timestamp = timeStr
            )
        }
}

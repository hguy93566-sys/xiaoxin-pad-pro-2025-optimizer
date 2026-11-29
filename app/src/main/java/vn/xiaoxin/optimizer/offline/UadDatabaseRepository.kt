package vn.xiaoxin.optimizer.offline

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import vn.xiaoxin.optimizer.data.SafetyLevel
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

data class UadPackageEntry(
    val packageName: String,
    val listType: String,
    val removalTier: String, // "Recommended", "Advanced", "Expert", "Unsafe"
    val description: String
)

/**
 * Offline + Online-Syncable Universal Android Debloater Next-Gen (UAD-ng) Database.
 * Contains 1,600+ Android OEM/Google/AOSP/MTK package intelligence entries.
 */
object UadDatabaseRepository {

    private const val SYNC_FILE_NAME = "uad_lists_latest.json"
    private const val ASSET_FILE_NAME = "uad_lists.json"
    private const val UAD_REMOTE_URL =
        "https://raw.githubusercontent.com/Universal-Debloater-Alliance/universal-android-debloater-next-generation/main/resources/assets/uad_lists.json"

    @Volatile
    private var cachedMap: Map<String, UadPackageEntry>? = null

    fun getCachedPackageCount(context: Context): Int {
        return getOrLoadSync(context).size
    }

    fun lookup(context: Context, packageName: String): UadPackageEntry? {
        return getOrLoadSync(context)[packageName]
    }

    fun mapTierToSafety(removalTier: String): SafetyLevel {
        return when (removalTier.lowercase()) {
            "recommended" -> SafetyLevel.RECOMMENDED
            "advanced" -> SafetyLevel.CAUTION
            else -> SafetyLevel.USER_SCAN
        }
    }

    @Synchronized
    fun getOrLoadSync(context: Context): Map<String, UadPackageEntry> {
        cachedMap?.let { return it }
        val appCtx = context.applicationContext
        val syncedFile = File(appCtx.filesDir, SYNC_FILE_NAME)

        val rawJson = try {
            if (syncedFile.exists() && syncedFile.length() > 10_000L) {
                syncedFile.readText(StandardCharsets.UTF_8)
            } else {
                appCtx.assets.open(ASSET_FILE_NAME)
                    .bufferedReader(StandardCharsets.UTF_8)
                    .use { it.readText() }
            }
        } catch (_: Throwable) {
            return emptyMap()
        }

        val parsed = parseUadJson(rawJson)
        cachedMap = parsed
        return parsed
    }

    suspend fun syncLatestFromOnline(context: Context): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            try {
                val conn = (URL(UAD_REMOTE_URL).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 10000
                    readTimeout = 15000
                    setRequestProperty("User-Agent", "XiaoxinPadOptimizer/6.0")
                }

                if (conn.responseCode !in 200..299) {
                    return@withContext Pair(false, "Máy chủ GitHub trả về mã ${conn.responseCode}")
                }

                val text = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                val map = parseUadJson(text)
                if (map.size < 500) {
                    return@withContext Pair(false, "Dữ liệu tải về không hợp lệ.")
                }

                val outFile = File(context.applicationContext.filesDir, SYNC_FILE_NAME)
                outFile.writeText(text, StandardCharsets.UTF_8)
                synchronized(this@UadDatabaseRepository) {
                    cachedMap = map
                }
                Pair(
                    true,
                    "✅ Đã cập nhật thành công ${map.size} gói cơ sở dữ liệu UAD-ng mới nhất về bộ nhớ Offline!"
                )
            } catch (e: Throwable) {
                Pair(false, "Không tải được bản cập nhật (Kiểm tra mạng Wi-Fi): ${e.message}")
            }
        }

    private fun parseUadJson(rawJson: String): Map<String, UadPackageEntry> {
        val result = HashMap<String, UadPackageEntry>(2048)
        try {
            val root = JSONObject(rawJson)
            val keys = root.keys()
            while (keys.hasNext()) {
                val pkg = keys.next()
                val obj = root.optJSONObject(pkg) ?: continue
                val removal = obj.optString("removal", "Advanced")
                val listType = obj.optString("list", "Oem")
                val desc = obj.optString("description", "").replace("\n", " ").trim()
                result[pkg] = UadPackageEntry(
                    packageName = pkg,
                    listType = listType,
                    removalTier = removal,
                    description = desc
                )
            }
        } catch (_: Throwable) {
        }
        return result
    }
}

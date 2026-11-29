package vn.xiaoxin.optimizer.voice

import android.app.ActivityManager
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.SystemClock
import android.view.KeyEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import vn.xiaoxin.optimizer.adb.WirelessAdbShellEngine
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.CopyOnWriteArrayList

data class YoutubeVideoItem(
    val videoId: String,
    val title: String
)

/**
 * Full-Featured Hands-Free YouTube & Media Controller for Tiểu Tân AI:
 * - Instant auto-play of top YouTube song/video without touching screen
 * - Native in-app YouTube Search + numbered result selection ("Mở bài số 1, 2, 3...")
 * - Smart Next / Previous track (uses both Tiểu Tân search queue & Android MediaSession keys)
 * - Pause, Resume, Restart from 0:00, Fast-Forward, Rewind, Fullscreen, Back
 * - Complete YouTube Exit (stops audio + returns Home + closes PiP & background processes)
 */
object YoutubeMediaController {

    private const val PKG_YOUTUBE = "com.google.android.youtube"
    private const val PKG_YT_MUSIC = "com.google.android.apps.youtube.music"
    private val YT_CANDIDATE_PACKAGES = listOf(
        PKG_YOUTUBE,
        "app.revanced.android.youtube",
        "app.rvx.android.youtube",
        "org.schabi.newpipe"
    )

    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val searchQueue = CopyOnWriteArrayList<YoutubeVideoItem>()

    @Volatile
    private var currentQueueIndex = -1

    @Volatile
    private var lastQueueUpdatedMs = 0L

    @Volatile
    private var lastSearchQuery = ""

    private val VIDEO_RENDERER_REGEX = Regex(
        """"videoRenderer":\{"videoId":"([a-zA-Z0-9_-]{11})".*?"title":\{"runs":\[\{"text":"([^"]+)""""
    )

    fun resolveYoutubePackage(context: Context, preferMusic: Boolean = false): String? {
        val pm = context.packageManager
        if (preferMusic && isPackageInstalled(pm, PKG_YT_MUSIC)) {
            return PKG_YT_MUSIC
        }
        for (pkg in YT_CANDIDATE_PACKAGES) {
            if (isPackageInstalled(pm, pkg)) return pkg
        }
        return null
    }

    private fun isPackageInstalled(pm: PackageManager, pkg: String): Boolean {
        return try {
            pm.getPackageInfo(pkg, 0)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun isQueueFresh(): Boolean {
        return searchQueue.isNotEmpty() &&
            (System.currentTimeMillis() - lastQueueUpdatedMs) <= 45 * 60 * 1000L
    }

    /**
     * Resolves the #1 organic YouTube video for [query] and auto-plays it immediately!
     * Falls back to native YouTube search screen if offline or network is slow.
     */
    suspend fun playQueryImmediately(
        context: Context,
        query: String,
        preferMusic: Boolean = false
    ): String {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) {
            return openYoutubeHome(context, preferMusic)
        }
        lastSearchQuery = cleanQuery

        val results = fetchYoutubeResults(cleanQuery)
        if (results.isNotEmpty()) {
            searchQueue.clear()
            searchQueue.addAll(results)
            currentQueueIndex = 0
            lastQueueUpdatedMs = System.currentTimeMillis()

            val first = results[0]
            launchVideoById(context, first.videoId, preferMusic)
            return "Đang phát trên YouTube: ${shortenTitle(first.title)}"
        }

        // Fallback when offline or timeout -> open YouTube Search UI directly
        openYoutubeSearchUi(context, cleanQuery, preferMusic)
        return "Đang mở YouTube tìm và phát: $cleanQuery"
    }

    /**
     * Opens the native YouTube Search Results page inside the YouTube app (never Chrome),
     * and caches the top 15 results so the user can say "Mở bài số 1 / 2" or "Chuyển bài".
     */
    suspend fun searchOnYoutube(
        context: Context,
        query: String,
        preferMusic: Boolean = false
    ): String {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) {
            return openYoutubeHome(context, preferMusic)
        }
        lastSearchQuery = cleanQuery

        openYoutubeSearchUi(context, cleanQuery, preferMusic)

        // Pre-warm searchQueue in background so "Mở bài số 1" or "Chuyển bài" works right away
        bgScope.launch {
            val results = fetchYoutubeResults(cleanQuery)
            if (results.isNotEmpty()) {
                searchQueue.clear()
                searchQueue.addAll(results)
                currentQueueIndex = -1
                lastQueueUpdatedMs = System.currentTimeMillis()
            }
        }

        return "Đang tìm kiếm trên YouTube: $cleanQuery."
    }

    /**
     * Plays a specific numbered item (1-based) from the latest YouTube search results.
     */
    suspend fun playResultByNumber(context: Context, oneBasedIndex: Int): String {
        if (searchQueue.isEmpty() && lastSearchQuery.isNotEmpty()) {
            val fetched = fetchYoutubeResults(lastSearchQuery)
            if (fetched.isNotEmpty()) {
                searchQueue.clear()
                searchQueue.addAll(fetched)
                lastQueueUpdatedMs = System.currentTimeMillis()
            }
        }

        if (searchQueue.isEmpty()) {
            return "Chưa có danh sách tìm kiếm YouTube nào. Hãy nói 'Tìm kiếm...' trước nhé!"
        }

        val targetIdx = (oneBasedIndex - 1).coerceIn(0, searchQueue.size - 1)
        currentQueueIndex = targetIdx
        lastQueueUpdatedMs = System.currentTimeMillis()
        val chosen = searchQueue[targetIdx]
        launchVideoById(context, chosen.videoId, preferMusic = false)
        return "Đang phát video số ${targetIdx + 1}: ${shortenTitle(chosen.title)}"
    }

    /**
     * Opens YouTube or YouTube Music home screen.
     */
    suspend fun openYoutubeHome(context: Context, preferMusic: Boolean = false): String {
        val pkg = resolveYoutubePackage(context, preferMusic)
        withContext(Dispatchers.Main) {
            val launchIntent = pkg?.let { context.packageManager.getLaunchIntentForPackage(it) }
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launchIntent)
            } else {
                val web = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com")).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(web)
            }
        }
        return if (preferMusic) "Đang mở YouTube Music!" else "Đang mở trang chủ YouTube!"
    }

    /**
     * Switches to the next song / video ("Chuyển bài", "Qua bài", "Bài tiếp theo").
     * Uses Tiểu Tân's video queue when active (bypassing pre-roll ads & Autoplay-off limits),
     * and dispatches Android MediaSession KEYCODE_MEDIA_NEXT for playlists / YouTube Music.
     */
    suspend fun nextTrack(context: Context): String {
        if (isQueueFresh() && searchQueue.size > 1) {
            val nextIdx = (currentQueueIndex + 1) % searchQueue.size
            currentQueueIndex = nextIdx
            lastQueueUpdatedMs = System.currentTimeMillis()
            val item = searchQueue[nextIdx]
            launchVideoById(context, item.videoId, preferMusic = false)
            return "Đã chuyển sang bài: ${shortenTitle(item.title)}"
        }

        dispatchMediaKey(context, KeyEvent.KEYCODE_MEDIA_NEXT)
        return "Đã chuyển sang bài tiếp theo!"
    }

    /**
     * Goes back to the previous song / video ("Bài trước", "Video trước") or restarts from 0:00.
     */
    suspend fun previousTrack(context: Context, restartCurrentOnly: Boolean = false): String {
        if (restartCurrentOnly) {
            dispatchMediaKey(context, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            return "Đã tua phát lại từ đầu bài!"
        }

        if (isQueueFresh() && currentQueueIndex > 0) {
            currentQueueIndex -= 1
            lastQueueUpdatedMs = System.currentTimeMillis()
            val item = searchQueue[currentQueueIndex]
            launchVideoById(context, item.videoId, preferMusic = false)
            return "Đã quay lại bài trước: ${shortenTitle(item.title)}"
        }

        // Double-press KEYCODE_MEDIA_PREVIOUS so YouTube jumps to the actual previous video
        // instead of only rewinding to 0:00!
        dispatchMediaKey(context, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
        delay(160L)
        dispatchMediaKey(context, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
        return "Đã quay lại bài trước!"
    }

    fun pausePlayback(context: Context): String {
        dispatchMediaKey(context, KeyEvent.KEYCODE_MEDIA_PAUSE)
        return "Đã tạm dừng phát."
    }

    fun resumePlayback(context: Context): String {
        dispatchMediaKey(context, KeyEvent.KEYCODE_MEDIA_PLAY)
        return "Đã tiếp tục phát."
    }

    fun togglePlayPause(context: Context): String {
        dispatchMediaKey(context, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        return "Đã chuyển Phát / Tạm dừng."
    }

    suspend fun seekForward(context: Context, seconds: Int = 10): String {
        val steps = (seconds / 10).coerceIn(1, 6)
        repeat(steps) { idx ->
            dispatchMediaKey(context, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)
            if (idx < steps - 1) delay(85L)
        }
        return "Đã tua nhanh ${steps * 10} giây."
    }

    suspend fun seekBackward(context: Context, seconds: Int = 10): String {
        val steps = (seconds / 10).coerceIn(1, 6)
        repeat(steps) { idx ->
            dispatchMediaKey(context, KeyEvent.KEYCODE_MEDIA_REWIND)
            if (idx < steps - 1) delay(85L)
        }
        return "Đã tua lùi ${steps * 10} giây."
    }

    suspend fun toggleFullscreen(context: Context): String {
        val res = WirelessAdbShellEngine.runShell(context, "input keyevent 34")
        return if (res.success) {
            "Đã chuyển chế độ toàn màn hình!"
        } else {
            "Hãy xoay ngang máy hoặc bật kết nối ADB để phóng toàn màn hình."
        }
    }

    suspend fun navigateBack(context: Context): String {
        val res = WirelessAdbShellEngine.runShell(context, "input keyevent 4")
        if (res.success) {
            return "Đã quay lại trang trước."
        }
        if (lastSearchQuery.isNotEmpty()) {
            openYoutubeSearchUi(context, lastSearchQuery, preferMusic = false)
            return "Đã quay lại danh sách tìm kiếm: $lastSearchQuery"
        }
        goHomeScreen(context)
        return "Đã quay về màn hình chính."
    }

    /**
     * Completely stops playback, exits YouTube (including Picture-in-Picture mini-player),
     * returns to the Home screen, and frees YouTube background processes.
     */
    suspend fun exitYoutubeCompletely(context: Context): String {
        // 1. Stop audio/video immediately so sound cuts off cleanly
        dispatchMediaKey(context, KeyEvent.KEYCODE_MEDIA_PAUSE)
        dispatchMediaKey(context, KeyEvent.KEYCODE_MEDIA_STOP)

        searchQueue.clear()
        currentQueueIndex = -1

        // 2. Return to Launcher Home screen immediately (works 100% without ADB)
        goHomeScreen(context)

        // 3. Kill background / PiP processes + force-stop via local Wireless ADB if active
        withContext(Dispatchers.IO) {
            try {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                am.killBackgroundProcesses(PKG_YOUTUBE)
                am.killBackgroundProcesses(PKG_YT_MUSIC)
            } catch (_: Throwable) {
            }
            try {
                WirelessAdbShellEngine.runShell(
                    context,
                    "am force-stop $PKG_YOUTUBE; am force-stop $PKG_YT_MUSIC"
                )
            } catch (_: Throwable) {
            }
        }

        return "Đã dừng phát và thoát hoàn toàn YouTube!"
    }

    private suspend fun goHomeScreen(context: Context) {
        withContext(Dispatchers.Main) {
            try {
                val home = Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_HOME)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(home)
            } catch (_: Throwable) {
            }
        }
    }

    private fun dispatchMediaKey(context: Context, keyCode: Int) {
        try {
            val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val now = SystemClock.uptimeMillis()
            val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0)
            val up = KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0)
            audio.dispatchMediaKeyEvent(down)
            audio.dispatchMediaKeyEvent(up)
        } catch (_: Throwable) {
        }
    }

    private suspend fun launchVideoById(
        context: Context,
        videoId: String,
        preferMusic: Boolean
    ) {
        val pkg = resolveYoutubePackage(context, preferMusic)
        val watchUri = if (preferMusic && pkg == PKG_YT_MUSIC) {
            Uri.parse("https://music.youtube.com/watch?v=$videoId")
        } else {
            Uri.parse("https://www.youtube.com/watch?v=$videoId")
        }

        withContext(Dispatchers.Main) {
            try {
                val intent = Intent(Intent.ACTION_VIEW, watchUri).apply {
                    if (pkg != null) setPackage(pkg)
                    putExtra("force_fullscreen", false)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                context.startActivity(intent)
            } catch (_: Throwable) {
                val fallback = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://www.youtube.com/watch?v=$videoId")
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(fallback)
            }
        }
    }

    private suspend fun openYoutubeSearchUi(
        context: Context,
        query: String,
        preferMusic: Boolean
    ) {
        val pkg = resolveYoutubePackage(context, preferMusic)
        withContext(Dispatchers.Main) {
            if (pkg != null) {
                try {
                    val searchIntent = Intent(Intent.ACTION_SEARCH).apply {
                        setPackage(pkg)
                        putExtra(SearchManager.QUERY, query)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    }
                    context.startActivity(searchIntent)
                    return@withContext
                } catch (_: Throwable) {
                }
            }
            val url = "https://www.youtube.com/results?search_query=${Uri.encode(query)}"
            val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                if (pkg != null) setPackage(pkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(viewIntent)
        }
    }

    private suspend fun fetchYoutubeResults(query: String): List<YoutubeVideoItem> =
        withContext(Dispatchers.IO) {
            try {
                val encoded = URLEncoder.encode(query, "UTF-8")
                val url = URL("https://www.youtube.com/results?search_query=$encoded&hl=vi&gl=VN")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 3500
                    readTimeout = 4500
                    setRequestProperty(
                        "User-Agent",
                        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
                    )
                    setRequestProperty("Accept-Language", "vi-VN,vi;q=0.9,en;q=0.8")
                }

                if (conn.responseCode !in 200..299) {
                    return@withContext emptyList()
                }

                val html = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val seenIds = HashSet<String>()
                val items = ArrayList<YoutubeVideoItem>(15)

                for (match in VIDEO_RENDERER_REGEX.findAll(html)) {
                    val vid = match.groupValues[1]
                    if (seenIds.add(vid)) {
                        val rawTitle = match.groupValues[2]
                            .replace("\\u0026", "&")
                            .replace("\\\"", "\"")
                            .replace("\\\\", "\\")
                            .trim()
                        items.add(YoutubeVideoItem(vid, rawTitle))
                        if (items.size >= 15) break
                    }
                }
                items
            } catch (_: Throwable) {
                emptyList()
            }
        }

    private fun shortenTitle(title: String): String {
        return if (title.length <= 72) title else title.take(70).trimEnd() + "..."
    }
}

package vn.xiaoxin.optimizer.voice

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import vn.xiaoxin.optimizer.adb.WirelessAdbShellEngine
import vn.xiaoxin.optimizer.widget.RamBoostEngine
import vn.xiaoxin.optimizer.widget.XiaoxinBoostWidgetProvider
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

data class ChatTurn(
    val role: String, // "user" or "assistant"
    val text: String
)

/**
 * Hybrid Vietnamese Voice Assistant combining:
 * 1. Dicio-style On-Device Intent & Hardware Control (0.1s offline execution: RAM boost, 144Hz, Open any app, YouTube/Google search, Volume, Battery, Time)
 * 2. Xiaozhi-style Continuous Voice Conversation + Barge-in Interruption + Streaming Partial STT (vi-VN) + Neural TTS (vi-VN)
 * 3. Cloud LLM Conversational Brain (Zero-key OpenAI-compatible Pollinations AI + optional custom Gemini API key)
 */
class VietnameseVoiceAssistant(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onStateChanged: (stateLabel: String, isListening: Boolean) -> Unit,
    private val onPartialSpeech: (partialText: String) -> Unit,
    private val onTurnAdded: (role: String, message: String) -> Unit
) {
    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    @Volatile
    var continuousMode: Boolean = false

    @Volatile
    private var isListeningNow: Boolean = false

    private val history = mutableListOf<ChatTurn>()

    init {
        initTts()
    }

    private fun initTts() {
        tts = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val viLocale = Locale("vi", "VN")
                val res = tts?.setLanguage(viLocale)
                ttsReady = res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED
                tts?.setSpeechRate(1.05f)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) {
                        if (continuousMode && utteranceId == "XIAOXIN_REPLY") {
                            scope.launch(Dispatchers.Main) {
                                startListening()
                            }
                        } else {
                            scope.launch(Dispatchers.Main) {
                                onStateChanged("Chạm 🎙️ để nói tiếng Việt", false)
                            }
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {}
                })
            }
        }
    }

    fun startListening() {
        stopSpeaking()
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            onTurnAdded(
                "assistant",
                "Thiết bị chưa bật dịch vụ nhận diện giọng nói của Google (Google App / Speech Services)."
            )
            return
        }

        if (speechRecognizer == null) {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
                setRecognitionListener(recognitionListener)
            }
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "vi-VN")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "vi-VN")
            putExtra("android.speech.extra.EXTRA_ADDITIONAL_LANGUAGES", arrayOf("vi-VN", "en-US"))
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        }

        isListeningNow = true
        onStateChanged("🎙️ Đang nghe bạn nói tiếng Việt...", true)
        try {
            speechRecognizer?.startListening(intent)
        } catch (e: Throwable) {
            isListeningNow = false
            onStateChanged("Lỗi mở mic: ${e.message}", false)
        }
    }

    fun stopListening() {
        isListeningNow = false
        try {
            speechRecognizer?.stopListening()
        } catch (_: Throwable) {
        }
        onStateChanged("Đã dừng nghe", false)
    }

    fun stopSpeaking() {
        try {
            tts?.stop()
        } catch (_: Throwable) {
        }
    }

    fun toggleListening() {
        if (isListeningNow) {
            stopListening()
        } else {
            startListening()
        }
    }

    fun speak(text: String) {
        if (!ttsReady) return
        val cleanText = text
            .replace(Regex("[*#`_~⚡✅❌🎙️🧹🚀🔋🔊]"), "")
            .trim()
        if (cleanText.isEmpty()) return
        onStateChanged("🔊 Trợ lý đang trả lời...", false)
        tts?.speak(cleanText, TextToSpeech.QUEUE_FLUSH, null, "XIAOXIN_REPLY")
    }

    fun submitTextCommand(userText: String) {
        val trimmed = userText.trim()
        if (trimmed.isEmpty()) return

        onPartialSpeech("")
        onTurnAdded("user", trimmed)
        onStateChanged("🧠 Đang xử lý yêu cầu...", false)

        scope.launch {
            val reply = processVietnameseCommandOrAi(trimmed)
            onTurnAdded("assistant", reply)
            speak(reply)
        }
    }

    fun clearConversation() {
        history.clear()
        stopSpeaking()
    }

    fun destroy() {
        try {
            speechRecognizer?.destroy()
        } catch (_: Throwable) {
        }
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Throwable) {
        }
    }

    private val recognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            onStateChanged("🎙️ Mời bạn nói (Tiếng Việt)...", true)
        }

        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {
            isListeningNow = false
            onStateChanged("⏳ Đang nhận diện câu nói...", false)
        }

        override fun onError(error: Int) {
            isListeningNow = false
            val msg = when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Chưa nghe rõ câu nói — Chạm 🎙️ để nói lại nhé."
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Chưa cấp quyền Micro cho ứng dụng!"
                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Lỗi mạng khi nhận diện giọng nói."
                else -> "Chạm 🎙️ để nói tiếng Việt"
            }
            onStateChanged(msg, false)
        }

        override fun onResults(results: Bundle?) {
            isListeningNow = false
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val spoken = matches?.firstOrNull()?.trim() ?: ""
            if (spoken.isNotEmpty()) {
                submitTextCommand(spoken)
            } else {
                onStateChanged("Chưa nghe rõ — Chạm 🎙️ để thử lại", false)
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val partial = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                ?.trim()
            if (!partial.isNullOrEmpty()) {
                onPartialSpeech("Đang nghe: \"$partial\"")
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    // ==================== TIER 1: ON-DEVICE VIETNAMESE SYSTEM SKILLS ====================

    private suspend fun processVietnameseCommandOrAi(rawInput: String): String {
        val norm = normalizeVi(rawInput)

        // 1. RAM Boost / Optimize tablet
        if (norm.contains("don ram") ||
            norm.contains("giai phong ram") ||
            norm.contains("giai phong bo nho") ||
            norm.contains("tang toc may") ||
            norm.contains("lam muot may") ||
            norm.contains("don rac")
        ) {
            val out = RamBoostEngine.boostNow(context, isAutoBackground = false)
            XiaoxinBoostWidgetProvider.refreshAllWidgets(context)
            return if (out.freedMb > 0) {
                "Đã giải phóng ${out.freedMb} mê ga bai RAM! Hiện máy còn trống ${out.afterSnapshot.availGbText} ghi ga bai trên tổng số ${out.afterSnapshot.totalGbText} ghi ga bai."
            } else {
                "Bộ nhớ RAM của máy hiện đã rất sạch rồi, đang trống ${out.afterSnapshot.availGbText} ghi ga bai!"
            }
        }

        // 2. Refresh rate 144Hz / 120Hz / 60Hz
        if (norm.contains("144") && (norm.contains("hz") || norm.contains("hec") || norm.contains("tan so") || norm.contains("man hinh"))) {
            val res = WirelessAdbShellEngine.runShell(
                context,
                "settings put system peak_refresh_rate 144.0; settings put system min_refresh_rate 120.0"
            )
            return if (res.success) {
                "Đã bật chế độ màn hình siêu mượt 144 héc cho bạn!"
            } else {
                "Để đổi tần số quét bằng giọng nói, bạn hãy bấm Kết nối ADB sâu trước nhé."
            }
        }
        if (norm.contains("120") && (norm.contains("hz") || norm.contains("hec") || norm.contains("tan so") || norm.contains("man hinh"))) {
            val res = WirelessAdbShellEngine.runShell(
                context,
                "settings put system peak_refresh_rate 120.0; settings put system min_refresh_rate 60.0"
            )
            return if (res.success) {
                "Đã chuyển màn hình sang mức cân bằng 120 héc!"
            } else {
                "Cần kết nối ADB sâu để đổi tần số quét màn hình."
            }
        }

        // 3. Check RAM / Memory status
        if (norm.contains("kiem tra ram") || norm.contains("ram con bao nhieu") || norm.contains("dung luong ram")) {
            val snap = RamBoostEngine.readMemorySnapshot(context)
            return "Máy đang dùng ${snap.usedGbText} trên ${snap.totalGbText} ghi ga bai RAM, chiếm ${snap.usedPercent} phần trăm. Còn trống ${snap.availGbText} ghi ga bai."
        }

        // 4. Battery status
        if (norm.contains("pin con bao nhieu") || norm.contains("kiem tra pin") || norm.contains("muc pin") || norm.contains("bao nhieu phan tram pin")) {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            val charging = bm.isCharging
            val stateStr = if (charging) "và đang sạc điện" else "và đang dùng pin"
            return "Pin máy tính bảng của bạn hiện còn $pct phần trăm $stateStr."
        }

        // 5. Time & Date
        if (norm.contains("may gio roi") || norm.contains("bay gio la may gio") || norm.contains("hom nay ngay may") || norm.contains("hom nay thu may")) {
            val now = Date()
            val timeFmt = SimpleDateFormat("HH 'giờ' mm 'phút'", Locale("vi", "VN")).format(now)
            val dateFmt = SimpleDateFormat("EEEE, 'ngày' dd 'tháng' MM 'năm' yyyy", Locale("vi", "VN")).format(now)
            return "Bây giờ là $timeFmt, hôm nay là $dateFmt."
        }

        // 6. Volume control
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (norm.contains("tang am luong") || norm.contains("to tieng len") || norm.contains("mo to len")) {
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val cur = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            val next = (cur + (max * 0.25).roundToInt().coerceAtLeast(1)).coerceAtMost(max)
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, next, AudioManager.FLAG_SHOW_UI)
            val pct = (next * 100) / max
            return "Đã tăng âm lượng lên mức $pct phần trăm."
        }
        if (norm.contains("giam am luong") || norm.contains("nho tieng xuong") || norm.contains("am luong nho")) {
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val cur = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            val next = (cur - (max * 0.25).roundToInt().coerceAtLeast(1)).coerceAtLeast(0)
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, next, AudioManager.FLAG_SHOW_UI)
            val pct = (next * 100) / max
            return "Đã giảm âm lượng xuống mức $pct phần trăm."
        }
        if (norm.contains("tat tieng") || norm.contains("im lang")) {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, 0, AudioManager.FLAG_SHOW_UI)
            return "Đã tắt âm lượng phương tiện."
        }
        if (norm.contains("am luong toi da") || norm.contains("max am luong")) {
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, max, AudioManager.FLAG_SHOW_UI)
            return "Đã bật âm lượng tối đa 100 phần trăm."
        }

        // 7. Search on YouTube / Play music
        val ytPrefixes = listOf("tim youtube ", "tim tren youtube ", "mo nhac ", "nghe nhac ", "phat nhac ")
        for (prefix in ytPrefixes) {
            if (norm.startsWith(prefix)) {
                val query = rawInput.substring(prefix.length).trim()
                if (query.isNotEmpty()) {
                    withContext(Dispatchers.Main) {
                        val intent = Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(query)}")
                        ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                        context.startActivity(intent)
                    }
                    return "Đang mở YouTube tìm kiếm $query cho bạn!"
                }
            }
        }

        // 8. Search on Google
        val ggPrefixes = listOf("tim google ", "tim kiem google ", "tra google ")
        for (prefix in ggPrefixes) {
            if (norm.startsWith(prefix)) {
                val query = rawInput.substring(prefix.length).trim()
                if (query.isNotEmpty()) {
                    withContext(Dispatchers.Main) {
                        val intent = Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse("https://www.google.com/search?q=${Uri.encode(query)}")
                        ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                        context.startActivity(intent)
                    }
                    return "Đang tra cứu Google về $query!"
                }
            }
        }

        // 9. Open Settings or Open ANY Installed App on Tablet
        if (norm == "mo cai dat" || norm == "vao cai dat") {
            withContext(Dispatchers.Main) {
                context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            return "Đang mở Cài đặt hệ thống."
        }

        val openPrefixes = listOf("mo ung dung ", "bat ung dung ", "chay ung dung ", "mo app ", "mo ")
        for (prefix in openPrefixes) {
            if (norm.startsWith(prefix)) {
                val targetName = norm.removePrefix(prefix).trim()
                if (targetName.length >= 2) {
                    val launchedLabel = tryLaunchAppByFuzzyName(targetName)
                    if (launchedLabel != null) {
                        return "Đang mở ứng dụng $launchedLabel cho bạn!"
                    }
                }
            }
        }

        // ==================== TIER 2: CONVERSATIONAL AI BRAIN (VIETNAMESE) ====================
        return askConversationalAi(rawInput)
    }

    private suspend fun tryLaunchAppByFuzzyName(targetNorm: String): String? =
        withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val apps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(0)
            }

            // Common Vietnamese aliases
            val aliasPkg = when {
                targetNorm.contains("youtube") -> "com.google.android.youtube"
                targetNorm.contains("chrome") || targetNorm.contains("trinh duyet") -> "com.android.chrome"
                targetNorm.contains("ch play") || targetNorm.contains("cua hang play") || targetNorm.contains("google play") -> "com.android.vending"
                targetNorm.contains("may anh") || targetNorm.contains("camera") -> "com.zui.camera"
                targetNorm.contains("ghi chu") -> "com.zui.notes"
                targetNorm.contains("may tinh") -> "com.google.android.calculator"
                targetNorm.contains("lich") -> "com.google.android.calendar"
                targetNorm.contains("gmail") || targetNorm.contains("thu dien tu") -> "com.google.android.gm"
                targetNorm.contains("ban do") || targetNorm.contains("google map") -> "com.google.android.apps.maps"
                else -> null
            }

            if (aliasPkg != null) {
                val intent = pm.getLaunchIntentForPackage(aliasPkg)
                if (intent != null) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    withContext(Dispatchers.Main) { context.startActivity(intent) }
                    return@withContext targetNorm.replaceFirstChar { it.uppercase() }
                }
            }

            for (app in apps) {
                val launchIntent = pm.getLaunchIntentForPackage(app.packageName) ?: continue
                val label = try {
                    pm.getApplicationLabel(app).toString()
                } catch (_: Throwable) {
                    continue
                }
                val labelNorm = normalizeVi(label)
                if (labelNorm == targetNorm || labelNorm.contains(targetNorm) || targetNorm.contains(labelNorm)) {
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    withContext(Dispatchers.Main) { context.startActivity(launchIntent) }
                    return@withContext label
                }
            }
            null
        }

    private suspend fun askConversationalAi(userMessage: String): String =
        withContext(Dispatchers.IO) {
            val prefs = context.getSharedPreferences(PREFS_VOICE, Context.MODE_PRIVATE)
            val customGeminiKey = prefs.getString(KEY_GEMINI_API, "")?.trim() ?: ""

            history.add(ChatTurn("user", userMessage))
            while (history.size > 10) {
                history.removeAt(0)
            }

            val systemPrompt =
                "Bạn là trợ lý giọng nói AI thông minh tên là Tiểu Tân (Xiaoxin AI) chạy trên máy tính bảng Lenovo Xiaoxin Pad Pro 12.7 2025 của người dùng Việt Nam. " +
                    "Hãy luôn trả lời bằng tiếng Việt tự nhiên, thân thiện, súc tích (tối đa 2-4 câu ngắn gọn để đọc bằng giọng nói dễ nghe, không dùng ký hiệu markdown phức tạp)."

            // 1. If user configured their own Gemini API Key, call Gemini 2.5 Flash first
            if (customGeminiKey.isNotEmpty()) {
                val geminiReply = callGeminiApi(customGeminiKey, systemPrompt, userMessage)
                if (geminiReply != null) {
                    history.add(ChatTurn("assistant", geminiReply))
                    return@withContext geminiReply
                }
            }

            // 2. Built-in Zero-Key AI Backend (OpenAI-compatible Pollinations endpoint)
            try {
                val url = URL("https://text.pollinations.ai/openai")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 10000
                    readTimeout = 15000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setRequestProperty("Accept", "application/json")
                }

                val msgsJson = JSONArray()
                msgsJson.put(
                    JSONObject().apply {
                        put("role", "system")
                        put("content", systemPrompt)
                    }
                )
                for (turn in history) {
                    msgsJson.put(
                        JSONObject().apply {
                            put("role", turn.role)
                            put("content", turn.text)
                        }
                    )
                }

                val payload = JSONObject().apply {
                    put("model", "openai")
                    put("messages", msgsJson)
                }

                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                    writer.write(payload.toString())
                    writer.flush()
                }

                val code = conn.responseCode
                if (code in 200..299) {
                    val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val json = JSONObject(body)
                    val content = json.optJSONArray("choices")
                        ?.optJSONObject(0)
                        ?.optJSONObject("message")
                        ?.optString("content")
                        ?.trim()
                    if (!content.isNullOrEmpty()) {
                        history.add(ChatTurn("assistant", content))
                        return@withContext content
                    }
                }
            } catch (_: Throwable) {
            }

            "Hiện mạng đang chập chờn nên AI đám mây chưa phản hồi kịp, nhưng các lệnh giọng nói điều khiển máy như 'Dọn RAM', 'Mở YouTube', 'Kiểm tra pin', 'Tăng âm lượng' vẫn sẵn sàng 100%!"
        }

    private fun callGeminiApi(apiKey: String, sysPrompt: String, userText: String): String? {
        return try {
            val url = URL(
                "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=$apiKey"
            )
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10000
                readTimeout = 15000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }

            val bodyJson = JSONObject().apply {
                put(
                    "system_instruction",
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sysPrompt)))
                )
                put(
                    "contents",
                    JSONArray().put(
                        JSONObject().apply {
                            put("role", "user")
                            put("parts", JSONArray().put(JSONObject().put("text", userText)))
                        }
                    )
                )
            }

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(bodyJson.toString()) }
            if (conn.responseCode in 200..299) {
                val resp = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val root = JSONObject(resp)
                root.optJSONArray("candidates")
                    ?.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts")
                    ?.optJSONObject(0)
                    ?.optString("text")
                    ?.trim()
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        const val PREFS_VOICE = "xiaoxin_voice_ai_prefs"
        const val KEY_GEMINI_API = "custom_gemini_api_key"

        fun normalizeVi(input: String): String {
            val decomposed = Normalizer.normalize(input, Normalizer.Form.NFD)
            return decomposed
                .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
                .replace('đ', 'd')
                .replace('Đ', 'D')
                .lowercase(Locale.ROOT)
                .replace(Regex("[^a-z0-9\\s]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
        }
    }
}

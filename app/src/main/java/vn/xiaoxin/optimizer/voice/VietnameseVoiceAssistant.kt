package vn.xiaoxin.optimizer.voice

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.provider.AlarmClock
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Recognizer
import org.vosk.android.SpeechService
import vn.xiaoxin.optimizer.adb.WirelessAdbShellEngine
import vn.xiaoxin.optimizer.hud.SleepShutdownManager
import vn.xiaoxin.optimizer.hud.VoskModelHolder
import vn.xiaoxin.optimizer.offline.OfflineKnowledgeEngine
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
    val role: String,
    val text: String
)

/**
 * v6.0 Hybrid Online + 100% Full-Offline Vietnamese Voice Assistant:
 * - Online Speech: Google SpeechRecognizer (vi-VN) -> Auto-fallback to Offline Vosk 50,000-word Vietnamese decoder!
 * - Offline Brain:
 *   1) Hardware/System Control Skills (< 0.1s)
 *   2) Spoken Vietnamese Math & Currency/Unit Calculator (< 1ms)
 *   3) 25,000+ Entry BM25 Offline Wikipedia UIT-ViQuAD 2.0 + Medical QA Encyclopedia (< 12ms)
 * - Online Brain: Cloud AI (Pollinations OpenAI / Optional Gemini 2.5 Flash) with seamless Offline RAG fallback!
 */
class VietnameseVoiceAssistant(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onStateChanged: (stateLabel: String, isListening: Boolean) -> Unit,
    private val onPartialSpeech: (partialText: String) -> Unit,
    private val onTurnAdded: (role: String, message: String) -> Unit
) {
    private var speechRecognizer: SpeechRecognizer? = null
    private var offlineVoskService: SpeechService? = null
    private var offlineTimeoutJob: Job? = null

    private var tts: TextToSpeech? = null
    private var ttsReady = false

    @Volatile
    var continuousMode: Boolean = false

    @Volatile
    private var isListeningNow: Boolean = false

    private val history = mutableListOf<ChatTurn>()

    init {
        initTts()
        // Pre-warm Offline BM25 Knowledge Base & Alexa MASSIVE Voice Intent Classifier in background
        scope.launch(Dispatchers.IO) {
            OfflineKnowledgeEngine.ensureLoaded(context)
            VoiceIntentClassifier.ensureLoaded(context)
        }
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
                                onStateChanged("Chạm 🎙️ hoặc gọi 'Tiểu Tân'", false)
                            }
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {}
                })
            }
        }
    }

    private fun isInternetAvailable(): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Throwable) {
            false
        }
    }

    fun startListening() {
        stopSpeaking()
        stopOfflineVosk()

        // If Wi-Fi/Internet is OFF, go straight to 100% On-Device 50,000-word Vosk Offline Vietnamese!
        if (!isInternetAvailable() || !SpeechRecognizer.isRecognitionAvailable(context)) {
            startOfflineVoskDictation()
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
        } catch (_: Throwable) {
            startOfflineVoskDictation()
        }
    }

    private fun startOfflineVoskDictation() {
        scope.launch(Dispatchers.Main) {
            onStateChanged("🎙️ Đang nạp giọng nói Offline...", true)
            val model = VoskModelHolder.getOrLoadModel(context)
            if (model == null) {
                isListeningNow = false
                onStateChanged("Không thể nạp bộ nhận diện Offline", false)
                return@launch
            }

            try {
                stopOfflineVosk()
                // Full 50,000-word Vietnamese recognizer (Gr.fst + HCLr.fst — no grammar restriction!)
                val rec = Recognizer(model, 16000.0f)
                var lastPartial = ""

                val voskListener = object : org.vosk.android.RecognitionListener {
                    override fun onPartialResult(hypothesis: String?) {
                        val p = extractJsonField(hypothesis, "partial")
                        if (p.isNotEmpty() && p != "[unk]") {
                            lastPartial = p
                            scope.launch(Dispatchers.Main) {
                                onPartialSpeech("Đang nghe (Offline): \"$p\"")
                            }
                        }
                    }

                    override fun onResult(hypothesis: String?) {
                        val txt = extractJsonField(hypothesis, "text")
                        if (txt.isNotEmpty() && txt != "[unk]") {
                            finishOfflineDictationWithText(txt)
                        }
                    }

                    override fun onFinalResult(hypothesis: String?) {
                        val txt = extractJsonField(hypothesis, "text").ifEmpty { lastPartial }
                        if (txt.isNotEmpty() && txt != "[unk]") {
                            finishOfflineDictationWithText(txt)
                        }
                    }

                    override fun onError(exception: Exception?) {
                        stopOfflineVosk()
                        scope.launch(Dispatchers.Main) {
                            isListeningNow = false
                            onStateChanged("Chạm 🎙️ để nói lại", false)
                        }
                    }

                    override fun onTimeout() {
                        val fallback = lastPartial.trim()
                        stopOfflineVosk()
                        scope.launch(Dispatchers.Main) {
                            isListeningNow = false
                            if (fallback.isNotEmpty()) {
                                submitTextCommand(fallback)
                            } else {
                                onStateChanged("Chưa nghe rõ câu lệnh Offline", false)
                            }
                        }
                    }
                }

                isListeningNow = true
                onStateChanged("🎙️ Đang nghe Offline (50.000 từ Tiếng Việt)...", true)
                offlineVoskService = SpeechService(rec, 16000.0f).also {
                    it.startListening(voskListener)
                }

                // Auto-stop after 8 seconds if silence
                offlineTimeoutJob?.cancel()
                offlineTimeoutJob = scope.launch(Dispatchers.Main) {
                    delay(8000L)
                    if (isListeningNow && offlineVoskService != null) {
                        val captured = lastPartial.trim()
                        stopOfflineVosk()
                        isListeningNow = false
                        if (captured.isNotEmpty()) {
                            submitTextCommand(captured)
                        } else {
                            onStateChanged("Chạm 🎙️ hoặc gọi 'Tiểu Tân'", false)
                        }
                    }
                }
            } catch (e: Throwable) {
                isListeningNow = false
                onStateChanged("Lỗi mic Offline: ${e.message}", false)
            }
        }
    }

    private fun finishOfflineDictationWithText(spoken: String) {
        offlineTimeoutJob?.cancel()
        stopOfflineVosk()
        scope.launch(Dispatchers.Main) {
            if (!isListeningNow) return@launch
            isListeningNow = false
            submitTextCommand(spoken)
        }
    }

    private fun stopOfflineVosk() {
        offlineTimeoutJob?.cancel()
        try {
            offlineVoskService?.stop()
            offlineVoskService?.shutdown()
        } catch (_: Throwable) {
        } finally {
            offlineVoskService = null
        }
    }

    private fun extractJsonField(raw: String?, key: String): String {
        if (raw.isNullOrBlank()) return ""
        return try {
            JSONObject(raw).optString(key, "").trim()
        } catch (_: Throwable) {
            ""
        }
    }

    fun stopListening() {
        isListeningNow = false
        stopOfflineVosk()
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
            .replace(Regex("[*#`_~⚡✅❌🎙️🧹🚀🔋🔊📚]"), "")
            .trim()
        if (cleanText.isEmpty()) return
        onStateChanged("🔊 Tiểu Tân đang trả lời...", false)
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
            if (reply.isNotEmpty()) {
                onTurnAdded("assistant", reply)
                speak(reply)
            }
        }
    }

    fun clearConversation() {
        history.clear()
        stopSpeaking()
    }

    fun destroy() {
        stopOfflineVosk()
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
            // Seamless fallback to 100% Offline Vosk Dictation on network error!
            if (error == SpeechRecognizer.ERROR_NETWORK || error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT) {
                startOfflineVoskDictation()
                return
            }
            isListeningNow = false
            val msg = when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Chưa nghe rõ — Chạm 🎙️ hoặc gọi 'Tiểu Tân' lại nhé."
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Chưa cấp quyền Micro!"
                else -> "Chạm 🎙️ hoặc gọi 'Tiểu Tân'"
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
                onStateChanged("Chưa nghe rõ — Thử lại nhé", false)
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

    // ==================== TIER 1: ON-DEVICE SYSTEM SKILLS + MATH ====================

    private suspend fun processVietnameseCommandOrAi(rawInput: String): String {
        val norm = normalizeVi(rawInput)

        // 0. Complete Sleep / Shutdown Command ("Tiểu Tân đi ngủ", "Đi ngủ", "Tắt Tiểu Tân")
        if (norm == "di ngu" ||
            norm == "di ngu di" ||
            norm == "nghi di" ||
            norm == "nghi ngoi di" ||
            norm == "tat tieu tan" ||
            norm == "tat tro ly" ||
            norm == "tat hoan toan" ||
            norm == "tat chay nen" ||
            norm.contains("tieu tan di ngu") ||
            norm.contains("tieu tan nghi di") ||
            norm.contains("tieu tan tat di") ||
            norm.contains("cho tieu tan di ngu")
        ) {
            withContext(Dispatchers.Main) {
                SleepShutdownManager.putTieuTanToSleep(context, speakFarewell = true)
            }
            return ""
        }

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
                "Đã giải phóng ${out.freedMb} mê ga bai RAM! Hiện máy còn trống ${out.afterSnapshot.availGbText} ghi ga bai."
            } else {
                "Bộ nhớ RAM của máy hiện đã rất sạch rồi, đang trống ${out.afterSnapshot.availGbText} ghi ga bai!"
            }
        }

        // 2. Refresh rate 144Hz / 120Hz
        if (norm.contains("144") && (norm.contains("hz") || norm.contains("hec") || norm.contains("tan so") || norm.contains("man hinh"))) {
            val res = WirelessAdbShellEngine.runShell(
                context,
                "settings put system peak_refresh_rate 144.0; settings put system min_refresh_rate 120.0"
            )
            return if (res.success) "Đã bật màn hình siêu mượt 144 héc!" else "Cần mở kết nối ADB sâu để đổi tần số quét."
        }
        if (norm.contains("120") && (norm.contains("hz") || norm.contains("hec") || norm.contains("tan so") || norm.contains("man hinh"))) {
            val res = WirelessAdbShellEngine.runShell(
                context,
                "settings put system peak_refresh_rate 120.0; settings put system min_refresh_rate 60.0"
            )
            return if (res.success) "Đã chuyển màn hình sang mức cân bằng 120 héc!" else "Cần mở kết nối ADB sâu để đổi tần số quét."
        }

        // 3. Check RAM / Memory status
        if (norm.contains("kiem tra ram") || norm.contains("ram con bao nhieu") || norm.contains("dung luong ram")) {
            val snap = RamBoostEngine.readMemorySnapshot(context)
            return "Máy đang dùng ${snap.usedGbText} trên ${snap.totalGbText} ghi ga bai RAM (${snap.usedPercent} phần trăm), còn trống ${snap.availGbText} ghi ga bai."
        }

        // 4. Battery status
        if (norm.contains("pin con bao nhieu") || norm.contains("kiem tra pin") || norm.contains("muc pin") || norm.contains("bao nhieu phan tram pin")) {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            val stateStr = if (bm.isCharging) "và đang sạc điện" else "và đang dùng pin"
            return "Pin máy tính bảng hiện còn $pct phần trăm $stateStr."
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
            return "Đã tăng âm lượng lên ${(next * 100) / max} phần trăm."
        }
        if (norm.contains("giam am luong") || norm.contains("nho tieng xuong") || norm.contains("am luong nho")) {
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val cur = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            val next = (cur - (max * 0.25).roundToInt().coerceAtLeast(1)).coerceAtLeast(0)
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, next, AudioManager.FLAG_SHOW_UI)
            return "Đã giảm âm lượng xuống ${(next * 100) / max} phần trăm."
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

        // 7. Instant Offline Math & Currency/Unit Conversions
        OfflineKnowledgeEngine.evaluateMathOrConversion(rawInput)?.let { mathAns ->
            return mathAns
        }

        // 7b. Voice Notes & Reminders ("ghi chú ...", "nhắc tôi ...", "đọc ghi chú")
        if (norm.startsWith("doc ghi chu") || norm.startsWith("xem ghi chu") || norm.contains("danh sach nhac nho")) {
            val notes = VoiceIntentClassifier.getVoiceNotes(context)
            return if (notes.isEmpty()) {
                "Hiện bạn chưa lưu ghi chú giọng nói nào."
            } else {
                "Bạn đang có ${notes.size} ghi chú: " + notes.takeLast(5).joinToString("; ")
            }
        }
        if (norm == "xoa ghi chu" || norm == "xoa tat ca ghi chu") {
            VoiceIntentClassifier.clearVoiceNotes(context)
            return "Đã xóa sạch danh sách ghi chú giọng nói."
        }
        for (notePrefix in listOf("ghi chu ", "luu ghi chu ", "nhac toi ", "nhac nho ")) {
            if (norm.startsWith(notePrefix)) {
                val content = rawInput.substring(notePrefix.length).trim()
                if (content.isNotEmpty()) {
                    VoiceIntentClassifier.addVoiceNote(context, content)
                    return "Đã lưu ghi chú: $content."
                }
            }
        }

        // 7c. Countdown Timer ("hẹn giờ 5 phút", "đếm ngược 30 giây")
        if (norm.contains("hen gio") || norm.contains("dem nguoc")) {
            val secs = VoiceIntentClassifier.parseSpokenTimerSeconds(rawInput)
            if (secs != null && secs > 0) {
                withContext(Dispatchers.Main) {
                    try {
                        val timerIntent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                            putExtra(AlarmClock.EXTRA_LENGTH, secs)
                            putExtra(AlarmClock.EXTRA_MESSAGE, "Tiểu Tân hẹn giờ")
                            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        context.startActivity(timerIntent)
                    } catch (_: Throwable) {
                    }
                }
                val minsPart = secs / 60
                val secsPart = secs % 60
                val label = if (minsPart > 0 && secsPart > 0) "$minsPart phút $secsPart giây"
                else if (minsPart > 0) "$minsPart phút" else "$secsPart giây"
                return "Đã bắt đầu đếm ngược $label cho bạn!"
            }
        }

        // 7d. Set Alarm ("đặt báo thức 6 giờ 30 sáng", "gọi tôi dậy lúc 7 giờ")
        if (norm.contains("bao thuc") || norm.contains("goi toi day") || norm.contains("danh thuc")) {
            val hm = VoiceIntentClassifier.parseSpokenAlarmTime(rawInput)
            if (hm != null) {
                withContext(Dispatchers.Main) {
                    try {
                        val alarmIntent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                            putExtra(AlarmClock.EXTRA_HOUR, hm.first)
                            putExtra(AlarmClock.EXTRA_MINUTES, hm.second)
                            putExtra(AlarmClock.EXTRA_MESSAGE, "Báo thức Tiểu Tân")
                            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        context.startActivity(alarmIntent)
                    } catch (_: Throwable) {
                    }
                }
                val hh = String.format(Locale.US, "%02d", hm.first)
                val mm = String.format(Locale.US, "%02d", hm.second)
                return "Đã đặt báo thức lúc $hh giờ $mm phút cho bạn!"
            }
        }

        // 7e. Run Trained Amazon Alexa MASSIVE (16,521 vi-VN Utterances) Voice Intent Classifier!
        val nlu = VoiceIntentClassifier.classify(context, rawInput)
        if (nlu != null && nlu.probability >= 0.58) {
            when (nlu.intent) {
                "audio_volume_up" -> {
                    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    val next = (audio.getStreamVolume(AudioManager.STREAM_MUSIC) + (max * 0.25).roundToInt().coerceAtLeast(1)).coerceAtMost(max)
                    audio.setStreamVolume(AudioManager.STREAM_MUSIC, next, AudioManager.FLAG_SHOW_UI)
                    return "Đã tăng âm lượng lên ${(next * 100) / max} phần trăm."
                }
                "audio_volume_down" -> {
                    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    val next = (audio.getStreamVolume(AudioManager.STREAM_MUSIC) - (max * 0.25).roundToInt().coerceAtLeast(1)).coerceAtLeast(0)
                    audio.setStreamVolume(AudioManager.STREAM_MUSIC, next, AudioManager.FLAG_SHOW_UI)
                    return "Đã giảm âm lượng xuống ${(next * 100) / max} phần trăm."
                }
                "audio_volume_mute" -> {
                    audio.setStreamVolume(AudioManager.STREAM_MUSIC, 0, AudioManager.FLAG_SHOW_UI)
                    return "Đã tắt tiếng phương tiện."
                }
                "datetime_query" -> {
                    val now = Date()
                    val timeFmt = SimpleDateFormat("HH 'giờ' mm 'phút'", Locale("vi", "VN")).format(now)
                    val dateFmt = SimpleDateFormat("EEEE, 'ngày' dd 'tháng' MM 'năm' yyyy", Locale("vi", "VN")).format(now)
                    return "Bây giờ là $timeFmt, $dateFmt."
                }
                "alarm_set" -> {
                    VoiceIntentClassifier.parseSpokenAlarmTime(rawInput)?.let { (h, m) ->
                        withContext(Dispatchers.Main) {
                            try {
                                context.startActivity(
                                    Intent(AlarmClock.ACTION_SET_ALARM).apply {
                                        putExtra(AlarmClock.EXTRA_HOUR, h)
                                        putExtra(AlarmClock.EXTRA_MINUTES, m)
                                        putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                )
                            } catch (_: Throwable) {}
                        }
                        return "Đã đặt báo thức lúc $h giờ $m phút!"
                    }
                }
                "general_joke" -> {
                    return VoiceIntentClassifier.VIETNAMESE_JOKES.random()
                }
                "general_greet" -> {
                    if (norm.split(' ').size <= 5) {
                        return "Xin chào! Tiểu Tân luôn sẵn sàng ở góc màn hình. Bạn cần mình dọn RAM, đặt báo thức, mở nhạc hay giải đáp điều gì nào?"
                    }
                }
            }
        }

        // 8. Search on YouTube / Play music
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
                    return "Đang mở YouTube tìm kiếm $query!"
                }
            }
        }

        // 9. Search on Google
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

        // 10. Open Settings or Open ANY Installed App on Tablet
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

        // ==================== TIER 2: HYBRID CLOUD AI + 25,000-ENTRY OFFLINE ENCYCLOPEDIA ====================
        if (!isInternetAvailable()) {
            val offlineAns = OfflineKnowledgeEngine.queryOffline(context, rawInput)
            return if (offlineAns != null) {
                "📚 [Offline Bách Khoa] $offlineAns"
            } else {
                "Máy đang ngoại tuyến và câu hỏi này chưa có trong 25.000 mục Bách khoa Offline. Bạn vẫn có thể hỏi kiến thức lịch sử, địa lý, y tế, tính toán hoặc ra lệnh điều khiển máy!"
            }
        }

        return askConversationalAiWithOfflineFallback(rawInput)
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

    private suspend fun askConversationalAiWithOfflineFallback(userMessage: String): String =
        withContext(Dispatchers.IO) {
            val prefs = context.getSharedPreferences(PREFS_VOICE, Context.MODE_PRIVATE)
            val customGeminiKey = prefs.getString(KEY_GEMINI_API, "")?.trim() ?: ""

            history.add(ChatTurn("user", userMessage))
            while (history.size > 10) {
                history.removeAt(0)
            }

            val systemPrompt =
                "Bạn là trợ lý giọng nói AI thông minh tên là Tiểu Tân chạy trên máy tính bảng Lenovo Xiaoxin Pad Pro 12.7 2025 của người dùng Việt Nam. " +
                    "Hãy luôn trả lời bằng tiếng Việt tự nhiên, thân thiện, súc tích (tối đa 2-4 câu ngắn gọn để đọc bằng giọng nói dễ nghe, không dùng ký hiệu markdown phức tạp)."

            if (customGeminiKey.isNotEmpty()) {
                val geminiReply = callGeminiApi(customGeminiKey, systemPrompt, userMessage)
                if (geminiReply != null) {
                    history.add(ChatTurn("assistant", geminiReply))
                    return@withContext geminiReply
                }
            }

            try {
                val url = URL("https://text.pollinations.ai/openai")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 9000
                    readTimeout = 13000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setRequestProperty("Accept", "application/json")
                }

                val msgsJson = JSONArray()
                msgsJson.put(JSONObject().put("role", "system").put("content", systemPrompt))
                for (turn in history) {
                    msgsJson.put(JSONObject().put("role", turn.role).put("content", turn.text))
                }

                val payload = JSONObject().apply {
                    put("model", "openai")
                    put("messages", msgsJson)
                }

                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                    writer.write(payload.toString())
                    writer.flush()
                }

                if (conn.responseCode in 200..299) {
                    val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val content = JSONObject(body).optJSONArray("choices")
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

            // Fallback to 25,000-entry Offline Wikipedia + Medical Knowledge Base!
            val offlineAns = OfflineKnowledgeEngine.queryOffline(context, userMessage)
            if (offlineAns != null) {
                val reply = "📚 [Kho Tri Thức Offline] $offlineAns"
                history.add(ChatTurn("assistant", reply))
                return@withContext reply
            }

            "Kết nối AI đám mây đang bận, nhưng Kho Tri Thức Offline và các lệnh điều khiển máy của Tiểu Tân vẫn hoạt động sẵn sàng!"
        }

    private fun callGeminiApi(apiKey: String, sysPrompt: String, userText: String): String? {
        return try {
            val url = URL(
                "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=$apiKey"
            )
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 9000
                readTimeout = 13000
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
                JSONObject(resp).optJSONArray("candidates")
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

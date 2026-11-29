package vn.xiaoxin.optimizer.hud

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import vn.xiaoxin.optimizer.voice.VietnameseVoiceAssistant
import kotlin.math.abs

enum class QuickWakeAction {
    SLEEP,
    YOUTUBE_NEXT,
    YOUTUBE_PREV,
    YOUTUBE_PAUSE,
    YOUTUBE_RESUME,
    YOUTUBE_EXIT
}

/**
 * Ultra-Battery-Optimized Vietnamese Wake-Word & One-Breath YouTube Command Engine:
 * - Supports "Tiểu Tân" (2-step wake)
 * - Supports 1-breath instant commands:
 *   + "Tiểu Tân đi ngủ" -> full 0% battery shutdown
 *   + "Tiểu Tân chuyển bài" / "qua bài" -> instant YouTube Next Track
 *   + "Tiểu Tân bài trước" -> instant YouTube Previous Track
 *   + "Tiểu Tân tạm dừng" / "dừng lại" -> instant Pause
 *   + "Tiểu Tân phát tiếp" / "tiếp tục" -> instant Resume
 *   + "Tiểu Tân thoát ra" / "tắt nhạc" / "đóng youtube" -> instant YouTube Exit
 */
class VoskWakeWordEngine(
    private val context: Context,
    private val onWakeWordDetected: () -> Unit,
    private val onQuickActionDetected: (QuickWakeAction) -> Unit,
    private val onEngineStatus: (ready: Boolean, message: String) -> Unit
) {
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var model: Model? = null
    private var audioJob: Job? = null

    @Volatile
    private var isRunning = false

    @Volatile
    private var lastTriggerTimeMs = 0L

    suspend fun initializeModel(): Boolean {
        val loaded = VoskModelHolder.getOrLoadModel(context)
        return if (loaded != null) {
            model = loaded
            onEngineStatus(true, "Đã sẵn sàng nghe 'Tiểu Tân' & lệnh YouTube 1 hơi")
            true
        } else {
            onEngineStatus(false, "Chưa nạp được model Wake-Word")
            false
        }
    }

    @SuppressLint("MissingPermission")
    fun startWakeListening() {
        if (isRunning && audioJob?.isActive == true) return
        val loadedModel = model ?: VoskModelHolder.peekModel() ?: return
        model = loadedModel
        isRunning = true

        audioJob?.cancel()
        audioJob = engineScope.launch {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)

            val grammar = JSONArray().apply {
                // Sleep phrases
                put("tiểu tân đi ngủ")
                put("tiểu tân tắt đi")
                put("tiểu tân nghỉ đi")
                put("đi ngủ đi tiểu tân")
                // One-breath YouTube & Media controls
                put("tiểu tân chuyển bài")
                put("tiểu tân qua bài")
                put("tiểu tân bài tiếp theo")
                put("tiểu tân bài trước")
                put("tiểu tân tạm dừng")
                put("tiểu tân dừng lại")
                put("tiểu tân phát tiếp")
                put("tiểu tân tiếp tục")
                put("tiểu tân thoát ra")
                put("tiểu tân tắt nhạc")
                put("tiểu tân đóng lại")
                // Standard wake words
                put("tiểu tân")
                put("ê tiểu tân")
                put("ơi tiểu tân")
                put("này tiểu tân")
                put("a lô tiểu tân")
                put("tiểu tâm")
                put("kiểu tân")
                put("[unk]")
            }.toString()

            var recognizer: Recognizer? = null
            var recorder: AudioRecord? = null

            try {
                val activeRec = try {
                    Recognizer(loadedModel, SAMPLE_RATE.toFloat(), grammar)
                } catch (_: Throwable) {
                    Recognizer(loadedModel, SAMPLE_RATE.toFloat())
                }
                recognizer = activeRec

                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(CHUNK_SAMPLES * 2)

                recorder = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )

                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    isRunning = false
                    return@launch
                }

                recorder.startRecording()
                val pcmBuffer = ShortArray(CHUNK_SAMPLES)
                var speechHangoverChunks = 0
                var pendingWakeTimestamp = 0L

                while (isActive && isRunning) {
                    val readCount = recorder.read(pcmBuffer, 0, pcmBuffer.size)
                    if (readCount <= 0) {
                        delay(40L)
                        continue
                    }

                    // Pure-integer Energy VAD check -> skips C++ neural network in silence!
                    var sumAbs = 0L
                    var peak = 0
                    var i = 0
                    while (i < readCount) {
                        val v = abs(pcmBuffer[i].toInt())
                        sumAbs += v
                        if (v > peak) peak = v
                        i += 2
                    }
                    val avgAmp = (sumAbs / ((readCount + 1) / 2)).toInt()

                    val hasVoiceEnergy = avgAmp >= VAD_AVG_THRESHOLD || peak >= VAD_PEAK_THRESHOLD
                    if (hasVoiceEnergy) {
                        speechHangoverChunks = 6
                    }

                    if (!hasVoiceEnergy && speechHangoverChunks == 0) {
                        if (pendingWakeTimestamp > 0L) {
                            pendingWakeTimestamp = 0L
                            if (triggerOnceGuard()) {
                                isRunning = false
                                onWakeWordDetected()
                                break
                            }
                        }
                        continue
                    }

                    if (!hasVoiceEnergy && speechHangoverChunks > 0) {
                        speechHangoverChunks--
                    }

                    val isUtteranceEnd = activeRec.acceptWaveForm(pcmBuffer, readCount)
                    val jsonStr = if (isUtteranceEnd) activeRec.result else activeRec.partialResult
                    val fieldKey = if (isUtteranceEnd) "text" else "partial"
                    val text = extractField(jsonStr, fieldKey)

                    if (text.isNotEmpty() && text != "[unk]") {
                        val norm = VietnameseVoiceAssistant.normalizeVi(text)

                        // 1. Check immediate 1-breath Quick Actions (Sleep or YouTube controls)
                        val quickAction = matchQuickAction(norm)
                        if (quickAction != null) {
                            pendingWakeTimestamp = 0L
                            activeRec.reset()
                            if (triggerOnceGuard()) {
                                if (quickAction == QuickWakeAction.SLEEP) {
                                    isRunning = false
                                    onQuickActionDetected(quickAction)
                                    break
                                } else {
                                    // For YouTube quick actions, execute and keep wake engine alive!
                                    onQuickActionDetected(quickAction)
                                    continue
                                }
                            }
                        }

                        // 2. Check "Tiểu Tân" wake word
                        if (WAKE_VARIANTS.any { norm.contains(it) }) {
                            if (isUtteranceEnd) {
                                pendingWakeTimestamp = 0L
                                if (triggerOnceGuard()) {
                                    isRunning = false
                                    onWakeWordDetected()
                                    break
                                }
                            } else if (pendingWakeTimestamp == 0L) {
                                pendingWakeTimestamp = System.currentTimeMillis()
                            }
                        }
                    }

                    if (pendingWakeTimestamp > 0L) {
                        val elapsed = System.currentTimeMillis() - pendingWakeTimestamp
                        // If user stopped speaking after "Tiểu Tân", wake up fast (340ms);
                        // if user is still speaking a 1-breath phrase ("Tiểu Tân chuyển bài"), allow up to 1150ms!
                        val waitLimit = if (hasVoiceEnergy) 1150L else 340L
                        if (elapsed >= waitLimit) {
                            pendingWakeTimestamp = 0L
                            if (triggerOnceGuard()) {
                                isRunning = false
                                onWakeWordDetected()
                                break
                            }
                        }
                    }

                    if (speechHangoverChunks == 0 && !isUtteranceEnd) {
                        activeRec.reset()
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "VAD wake loop ended: ${t.message}")
            } finally {
                try {
                    recorder?.stop()
                } catch (_: Throwable) {
                }
                try {
                    recorder?.release()
                } catch (_: Throwable) {
                }
                try {
                    recognizer?.close()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun matchQuickAction(norm: String): QuickWakeAction? {
        if (SLEEP_PHRASES.any { norm.contains(it) }) return QuickWakeAction.SLEEP
        if (!WAKE_VARIANTS.any { norm.contains(it) }) return null

        return when {
            norm.contains("chuyen bai") || norm.contains("qua bai") || norm.contains("bai tiep theo") ->
                QuickWakeAction.YOUTUBE_NEXT
            norm.contains("bai truoc") ->
                QuickWakeAction.YOUTUBE_PREV
            norm.contains("tam dung") || norm.contains("dung lai") ->
                QuickWakeAction.YOUTUBE_PAUSE
            norm.contains("phat tiep") || norm.contains("tiep tuc") ->
                QuickWakeAction.YOUTUBE_RESUME
            norm.contains("thoat ra") || norm.contains("tat nhac") || norm.contains("dong lai") ->
                QuickWakeAction.YOUTUBE_EXIT
            else -> null
        }
    }

    private fun triggerOnceGuard(): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastTriggerTimeMs < 1400L) return false
        lastTriggerTimeMs = now
        return true
    }

    private fun extractField(json: String?, key: String): String {
        if (json.isNullOrBlank()) return ""
        return try {
            JSONObject(json).optString(key, "").trim()
        } catch (_: Throwable) {
            ""
        }
    }

    fun stopWakeListening() {
        isRunning = false
        audioJob?.cancel()
        audioJob = null
    }

    fun release() {
        stopWakeListening()
        model = null
    }

    companion object {
        private const val TAG = "VoskVadWake"
        private const val SAMPLE_RATE = 16000
        private const val CHUNK_SAMPLES = 3200
        private const val VAD_AVG_THRESHOLD = 95
        private const val VAD_PEAK_THRESHOLD = 420

        private val WAKE_VARIANTS = listOf("tieu tan", "tieu tam", "kieu tan")
        private val SLEEP_PHRASES = listOf(
            "tieu tan di ngu",
            "tieu tan tat di",
            "tieu tan nghi di",
            "di ngu di tieu tan"
        )
    }
}

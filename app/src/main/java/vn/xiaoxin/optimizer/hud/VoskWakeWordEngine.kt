package vn.xiaoxin.optimizer.hud

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import vn.xiaoxin.optimizer.voice.VietnameseVoiceAssistant

class VoskWakeWordEngine(
    private val context: Context,
    private val onWakeWordDetected: () -> Unit,
    private val onEngineStatus: (ready: Boolean, message: String) -> Unit
) : RecognitionListener {

    private var model: Model? = null
    private var speechService: SpeechService? = null

    @Volatile
    private var isPausedForCommand = false

    @Volatile
    private var lastTriggerTimeMs = 0L

    suspend fun initializeModel(): Boolean {
        val loaded = VoskModelHolder.getOrLoadModel(context)
        return if (loaded != null) {
            model = loaded
            onEngineStatus(true, "Đã sẵn sàng nghe 'Tiểu Tân' (Offline)")
            true
        } else {
            onEngineStatus(false, "Chưa nạp được model Wake-Word")
            false
        }
    }

    fun startWakeListening() {
        val loadedModel = model ?: VoskModelHolder.peekModel() ?: return
        model = loadedModel
        isPausedForCommand = false

        if (speechService != null) {
            try {
                speechService?.setPause(false)
                return
            } catch (_: Throwable) {
                stopWakeListening()
            }
        }

        try {
            val grammar = JSONArray().apply {
                put("tiểu tân")
                put("ê tiểu tân")
                put("ơi tiểu tân")
                put("này tiểu tân")
                put("a lô tiểu tân")
                put("tiểu tâm")
                put("kiểu tân")
                put("[unk]")
            }.toString()

            val recognizer = try {
                Recognizer(loadedModel, 16000.0f, grammar)
            } catch (_: Throwable) {
                Recognizer(loadedModel, 16000.0f)
            }

            speechService = SpeechService(recognizer, 16000.0f).also {
                it.startListening(this)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "startWakeListening error", t)
        }
    }

    fun stopWakeListening() {
        isPausedForCommand = true
        try {
            speechService?.stop()
            speechService?.shutdown()
        } catch (_: Throwable) {
        } finally {
            speechService = null
        }
    }

    fun release() {
        stopWakeListening()
        // Shared Model in VoskModelHolder remains alive for fast reuse
        model = null
    }

    override fun onPartialResult(hypothesis: String?) {
        checkHypothesisForWakeWord(hypothesis, isPartial = true)
    }

    override fun onResult(hypothesis: String?) {
        checkHypothesisForWakeWord(hypothesis, isPartial = false)
    }

    override fun onFinalResult(hypothesis: String?) {
        checkHypothesisForWakeWord(hypothesis, isPartial = false)
    }

    override fun onError(exception: Exception?) {
        Log.w(TAG, "Vosk audio error: ${exception?.message}")
    }

    override fun onTimeout() {}

    private fun checkHypothesisForWakeWord(rawJson: String?, isPartial: Boolean) {
        if (isPausedForCommand || rawJson.isNullOrBlank()) return
        val text = try {
            val obj = JSONObject(rawJson)
            if (isPartial) obj.optString("partial", "") else obj.optString("text", "")
        } catch (_: Throwable) {
            ""
        }
        if (text.isBlank() || text == "[unk]") return

        val norm = VietnameseVoiceAssistant.normalizeVi(text)
        if (WAKE_VARIANTS.any { norm.contains(it) }) {
            val now = System.currentTimeMillis()
            if (now - lastTriggerTimeMs < 2000L) return
            lastTriggerTimeMs = now
            isPausedForCommand = true

            stopWakeListening()
            onWakeWordDetected()
        }
    }

    companion object {
        private const val TAG = "VoskWakeWord"
        private val WAKE_VARIANTS = listOf("tieu tan", "tieu tam", "kieu tan")
    }
}

package vn.xiaoxin.optimizer.hud

import android.content.Context
import android.content.res.AssetManager
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import vn.xiaoxin.optimizer.voice.VietnameseVoiceAssistant
import java.io.File
import java.io.FileOutputStream

/**
 * 100% On-Device Offline Vietnamese Wake-Word Spotter powered by Vosk Kaldi (vosk-model-small-vn-0.4).
 * Uses constrained Kaldi JSON Grammar so only "Tiểu Tân" trigger phrases activate, ignoring background noise/TV.
 */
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

    suspend fun initializeModel(): Boolean = withContext(Dispatchers.IO) {
        try {
            LibVosk.setLogLevel(LogLevel.WARNINGS)
            val modelDir = ensureAssetModelUnpacked(context.applicationContext)
            if (modelDir == null) {
                withContext(Dispatchers.Main) {
                    onEngineStatus(false, "Không tìm thấy model Wake-Word trong APK")
                }
                return@withContext false
            }
            model = Model(modelDir.absolutePath)
            withContext(Dispatchers.Main) {
                onEngineStatus(true, "Đã sẵn sàng nghe 'Tiểu Tân'")
            }
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to init Vosk Vietnamese model", t)
            withContext(Dispatchers.Main) {
                onEngineStatus(false, "Lỗi nạp model: ${t.message}")
            }
            false
        }
    }

    fun startWakeListening() {
        val loadedModel = model ?: return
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
        try {
            model?.close()
        } catch (_: Throwable) {
        } finally {
            model = null
        }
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
        val matched = WAKE_VARIANTS.any { norm.contains(it) }
        if (matched) {
            val now = System.currentTimeMillis()
            if (now - lastTriggerTimeMs < 2000L) return
            lastTriggerTimeMs = now
            isPausedForCommand = true

            // Immediately release AudioRecord so Android SpeechRecognizer gets clean mic access
            stopWakeListening()
            onWakeWordDetected()
        }
    }

    companion object {
        private const val TAG = "VoskWakeWord"
        private const val ASSET_MODEL_DIR = "model-vn"
        private const val TARGET_DIR_NAME = "vosk-model-vn-0.4"
        private const val MODEL_STAMP = "vn-0.4-r1"

        private val WAKE_VARIANTS = listOf(
            "tieu tan",
            "tieu tam",
            "kieu tan"
        )

        private fun ensureAssetModelUnpacked(context: Context): File? {
            val targetRoot = File(context.filesDir, TARGET_DIR_NAME)
            val stampFile = File(targetRoot, ".unpacked_stamp")
            if (stampFile.exists() && stampFile.readText().trim() == MODEL_STAMP &&
                File(targetRoot, "am/final.mdl").exists()
            ) {
                return targetRoot
            }

            val assets = context.assets
            val topEntries = assets.list(ASSET_MODEL_DIR) ?: return null
            if (topEntries.isEmpty()) return null

            if (targetRoot.exists()) {
                targetRoot.deleteRecursively()
            }
            copyAssetFolderRecursive(assets, ASSET_MODEL_DIR, targetRoot)
            stampFile.writeText(MODEL_STAMP)
            return targetRoot
        }

        private fun copyAssetFolderRecursive(
            assets: AssetManager,
            assetPath: String,
            destFile: File
        ) {
            val children = assets.list(assetPath)
            if (children.isNullOrEmpty()) {
                destFile.parentFile?.mkdirs()
                assets.open(assetPath).use { input ->
                    FileOutputStream(destFile).use { output ->
                        input.copyTo(output, bufferSize = 32 * 1024)
                    }
                }
            } else {
                destFile.mkdirs()
                for (child in children) {
                    copyAssetFolderRecursive(
                        assets,
                        "$assetPath/$child",
                        File(destFile, child)
                    )
                }
            }
        }
    }
}

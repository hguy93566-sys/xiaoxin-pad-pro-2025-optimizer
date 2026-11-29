package vn.xiaoxin.optimizer.voice

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.util.zip.GZIPInputStream
import kotlin.math.exp

data class IntentPrediction(
    val intent: String,
    val probability: Double
)

/**
 * On-Device Multinomial Naive Bayes Voice Intent Classifier trained on 16,521 Vietnamese
 * Voice Assistant utterances across 60 intents from Amazon Alexa MASSIVE 1.1 (vi-VN).
 */
object VoiceIntentClassifier {

    private const val ASSET_MODEL = "voice_nlu_massive_vi.json.gz"
    private const val NOTES_PREFS = "xiaoxin_voice_notes_prefs"
    private const val KEY_NOTES_JSON = "saved_voice_notes"

    private val mutex = Mutex()

    @Volatile
    private var loaded = false

    private var intents: Array<String> = emptyArray()
    private var priors: DoubleArray = DoubleArray(0)
    private var baseUnk: DoubleArray = DoubleArray(0)
    // feature -> packed array of (intentIdx, deltaLogProb)
    private val featureIndices = HashMap<String, IntArray>(16384)
    private val featureDeltas = HashMap<String, FloatArray>(16384)

    suspend fun ensureLoaded(context: Context) = withContext(Dispatchers.IO) {
        if (loaded) return@withContext
        mutex.withLock {
            if (loaded) return@withLock
            try {
                val jsonText = GZIPInputStream(context.applicationContext.assets.open(ASSET_MODEL)).use { gz ->
                    gz.bufferedReader(StandardCharsets.UTF_8).readText()
                }
                val root = JSONObject(jsonText)
                val intentsArr = root.getJSONArray("intents")
                val priorsArr = root.getJSONArray("priors")
                val unkArr = root.getJSONArray("base_unk")
                val weightsObj = root.getJSONObject("weights")

                val n = intentsArr.length()
                intents = Array(n) { intentsArr.getString(it) }
                priors = DoubleArray(n) { priorsArr.getDouble(it) }
                baseUnk = DoubleArray(n) { unkArr.getDouble(it) }

                val keys = weightsObj.keys()
                while (keys.hasNext()) {
                    val feat = keys.next()
                    val mapObj = weightsObj.getJSONObject(feat)
                    val count = mapObj.length()
                    val idxArr = IntArray(count)
                    val valArr = FloatArray(count)
                    var pos = 0
                    val subKeys = mapObj.keys()
                    while (subKeys.hasNext()) {
                        val kStr = subKeys.next()
                        idxArr[pos] = kStr.toInt()
                        valArr[pos] = mapObj.getDouble(kStr).toFloat()
                        pos++
                    }
                    featureIndices[feat] = idxArr
                    featureDeltas[feat] = valArr
                }
                loaded = true
            } catch (_: Throwable) {
            }
        }
    }

    suspend fun classify(context: Context, rawUtterance: String): IntentPrediction? {
        ensureLoaded(context)
        val n = intents.size
        if (n == 0) return null

        val norm = VietnameseVoiceAssistant.normalizeVi(rawUtterance)
        val words = norm.split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) return null

        val feats = ArrayList<String>(words.size * 2)
        feats.addAll(words)
        for (i in 0 until words.size - 1) {
            feats.add("${words[i]}_${words[i + 1]}")
        }

        val featCount = feats.size
        val scores = DoubleArray(n) { i -> priors[i] + featCount * baseUnk[i] }

        var matchedKnownFeatures = 0
        for (f in feats) {
            val idxArr = featureIndices[f] ?: continue
            val valArr = featureDeltas[f] ?: continue
            matchedKnownFeatures++
            for (j in idxArr.indices) {
                scores[idxArr[j]] += valArr[j].toDouble()
            }
        }

        if (matchedKnownFeatures == 0) return null

        var bestIdx = 0
        var maxScore = scores[0]
        for (i in 1 until n) {
            if (scores[i] > maxScore) {
                maxScore = scores[i]
                bestIdx = i
            }
        }

        // Softmax probability of top intent
        var sumExp = 0.0
        for (i in 0 until n) {
            val diff = scores[i] - maxScore
            if (diff > -20.0) {
                sumExp += exp(diff)
            }
        }
        val prob = if (sumExp > 0.0) 1.0 / sumExp else 0.0
        return IntentPrediction(intents[bestIdx], prob)
    }

    /**
     * Parses spoken Vietnamese alarm time, e.g. "6 giờ 30 sáng", "7 giờ rưỡi tối", "14 giờ 15".
     */
    fun parseSpokenAlarmTime(rawInput: String): Pair<Int, Int>? {
        val norm = replaceSpokenViDigits(VietnameseVoiceAssistant.normalizeVi(rawInput))
        val m = Regex("(\\d{1,2})\\s*(?:gio|h)(?:\\s*(ruoi|\\d{1,2}))?").find(norm) ?: return null
        var hour = m.groupValues[1].toIntOrNull() ?: return null
        val minToken = m.groupValues[2]
        val minute = when {
            minToken == "ruoi" -> 30
            minToken.isEmpty() -> 0
            else -> minToken.toIntOrNull() ?: 0
        }

        if ((norm.contains("chieu") || norm.contains("toi") || norm.contains("dem")) && hour in 1..11) {
            hour += 12
        } else if (norm.contains("sang") && hour == 12) {
            hour = 0
        }

        if (hour !in 0..23 || minute !in 0..59) return null
        return Pair(hour, minute)
    }

    /**
     * Parses spoken Vietnamese timer duration, e.g. "5 phút", "10 phút 30 giây", "45 giây".
     */
    fun parseSpokenTimerSeconds(rawInput: String): Int? {
        val norm = replaceSpokenViDigits(VietnameseVoiceAssistant.normalizeVi(rawInput))
        var totalSec = 0
        val hr = Regex("(\\d+)\\s*(?:tieng|gio)").find(norm)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val min = Regex("(\\d+)\\s*phut").find(norm)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val sec = Regex("(\\d+)\\s*giay").find(norm)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        totalSec += hr * 3600 + min * 60 + sec
        if (norm.contains("ruoi") && min > 0) totalSec += 30
        return if (totalSec > 0) totalSec else null
    }

    private fun replaceSpokenViDigits(norm: String): String {
        val wordMap = listOf(
            "hai muoi lam" to "25",
            "ba muoi lam" to "35",
            "bon muoi lam" to "45",
            "nam muoi lam" to "55",
            "muoi lam" to "15",
            "hai muoi" to "20",
            "ba muoi" to "30",
            "bon muoi" to "40",
            "nam muoi" to "50",
            "muoi hai" to "12",
            "muoi mot" to "11",
            "muoi" to "10",
            "khong" to "0",
            "mot" to "1",
            "hai" to "2",
            "ba" to "3",
            "bon" to "4",
            "tu" to "4",
            "nam" to "5",
            "sau" to "6",
            "bay" to "7",
            "tam" to "8",
            "chin" to "9"
        )
        var res = " $norm "
        for ((w, d) in wordMap) {
            res = res.replace(" $w ", " $d ")
        }
        return res.trim()
    }

    fun addVoiceNote(context: Context, noteText: String) {
        val prefs = context.getSharedPreferences(NOTES_PREFS, Context.MODE_PRIVATE)
        val arr = try {
            JSONArray(prefs.getString(KEY_NOTES_JSON, "[]") ?: "[]")
        } catch (_: Throwable) {
            JSONArray()
        }
        arr.put(noteText)
        prefs.edit().putString(KEY_NOTES_JSON, arr.toString()).apply()
    }

    fun getVoiceNotes(context: Context): List<String> {
        val prefs = context.getSharedPreferences(NOTES_PREFS, Context.MODE_PRIVATE)
        return try {
            val arr = JSONArray(prefs.getString(KEY_NOTES_JSON, "[]") ?: "[]")
            List(arr.length()) { arr.getString(it) }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun clearVoiceNotes(context: Context) {
        context.getSharedPreferences(NOTES_PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_NOTES_JSON)
            .apply()
    }

    val VIETNAMESE_JOKES = listOf(
        "Một anh chàng hỏi trợ lý ảo: Tiểu Tân ơi, làm sao để giàu nhanh? Tiểu Tân đáp: Dễ lắm, bước một là tắt báo thức ngủ tiếp để mơ tiếp giấc mơ vừa nãy!",
        "Cô giáo hỏi Tí: Tại sao em đi học muộn? Tí thưa: Dạ tại biển báo giao thông ghi là Đi chậm thôi có trường học phía trước ạ!",
        "Bác sĩ bảo bệnh nhân: Tin buồn là trí nhớ của anh đang giảm sút nghiêm trọng. Bệnh nhân hốt hoảng: Trời đất, vậy còn tin vui là gì hả bác sĩ? Bác sĩ mỉm cười: Tin vui là lát bước ra khỏi cửa anh sẽ quên sạch tin buồn này thôi!",
        "Hai hạt cát đi trên sa mạc, bỗng một hạt cát quay sang nói thầm: Cẩn thận nhé, hình như có ai đang theo dõi tụi mình, xung quanh đông nghịt người luôn!"
    )
}

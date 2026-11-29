package vn.xiaoxin.optimizer.offline

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import vn.xiaoxin.optimizer.voice.VietnameseVoiceAssistant
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.GZIPInputStream
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt

data class OfflineKbMetadata(
    val kbEntries: Int,
    val wikiTitles: Int,
    val medicalEntries: Int,
    val uadPackages: Int,
    val version: String
)

/**
 * High-speed On-Device Offline Vietnamese Intelligence Engine:
 * 1. Spoken & Written Vietnamese Math + Unit/Currency Converter (< 1ms)
 * 2. BM25 Inverted-Index Search over 20,000+ Wikipedia UIT-ViQuAD 2.0 + Medical QA entries (< 12ms)
 */
object OfflineKnowledgeEngine {

    private val loadMutex = Mutex()

    @Volatile
    private var isLoaded = false

    private var docNormTokens: Array<Array<String>> = emptyArray()
    private var docAnswers: Array<String> = emptyArray()
    private val invertedIndex = HashMap<String, IntArray>(32768)
    private var avgDocLen = 10.0

    private val STOPWORDS = setOf(
        "la", "gi", "nao", "ai", "o", "dau", "khi", "bao", "nhieu", "nhu", "the",
        "cua", "va", "cac", "nhung", "mot", "trong", "cho", "duoc", "co", "khong",
        "tai", "sao", "vi", "theo", "voi", "den", "tu", "nam", "ngay", "thang",
        "ong", "ba", "nguoi", "viec", "nay", "do", "hay", "biet", "hoi", "tieu", "tan"
    )

    fun readMetadata(context: Context): OfflineKbMetadata {
        return try {
            val jsonStr = context.assets.open("offline_kb_meta.json")
                .bufferedReader(StandardCharsets.UTF_8)
                .use { it.readText() }
            val obj = JSONObject(jsonStr)
            val syncedUadCount = UadDatabaseRepository.getCachedPackageCount(context)
            OfflineKbMetadata(
                kbEntries = obj.optInt("kb_entries", 0),
                wikiTitles = obj.optInt("wiki_titles", 0),
                medicalEntries = obj.optInt("medical_entries", 0),
                uadPackages = if (syncedUadCount > 0) syncedUadCount else obj.optInt("uad_packages", 0),
                version = obj.optString("version", "2026.11")
            )
        } catch (_: Throwable) {
            OfflineKbMetadata(0, 0, 0, UadDatabaseRepository.getCachedPackageCount(context), "Offline")
        }
    }

    suspend fun ensureLoaded(context: Context) = withContext(Dispatchers.IO) {
        if (isLoaded) return@withContext
        loadMutex.withLock {
            if (isLoaded) return@withLock
            try {
                val appCtx = context.applicationContext
                val customFile = File(appCtx.filesDir, "offline_vi_kb_custom.tsv.gz")
                val rawStream = if (customFile.exists()) {
                    FileInputStream(customFile)
                } else {
                    appCtx.assets.open("offline_vi_kb.tsv.gz")
                }

                val tokenLists = ArrayList<Array<String>>(24000)
                val answers = ArrayList<String>(24000)
                val tempPosting = HashMap<String, ArrayList<Int>>(32768)
                var totalLen = 0L

                GZIPInputStream(rawStream, 32 * 1024).use { gz ->
                    BufferedReader(InputStreamReader(gz, StandardCharsets.UTF_8), 32 * 1024).use { reader ->
                        var line: String? = reader.readLine()
                        while (line != null) {
                            val tabIdx = line.indexOf('\t')
                            if (tabIdx > 1 && tabIdx < line.length - 1) {
                                val keysPart = line.substring(0, tabIdx)
                                val ansPart = line.substring(tabIdx + 1)
                                val tokens = keysPart.split(' ')
                                    .filter { it.length > 1 && it !in STOPWORDS }
                                    .distinct()
                                    .toTypedArray()

                                if (tokens.isNotEmpty()) {
                                    val docId = answers.size
                                    tokenLists.add(tokens)
                                    answers.add(ansPart)
                                    totalLen += tokens.size
                                    for (tok in tokens) {
                                        tempPosting.getOrPut(tok) { ArrayList(4) }.add(docId)
                                    }
                                }
                            }
                            line = reader.readLine()
                        }
                    }
                }

                docNormTokens = tokenLists.toTypedArray()
                docAnswers = answers.toTypedArray()
                avgDocLen = if (answers.isNotEmpty()) totalLen.toDouble() / answers.size else 10.0

                invertedIndex.clear()
                for ((tok, list) in tempPosting) {
                    invertedIndex[tok] = list.toIntArray()
                }
                isLoaded = true
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Answers math, unit conversions, and encyclopedia/medical questions 100% offline.
     */
    suspend fun queryOffline(context: Context, userQuery: String): String? =
        withContext(Dispatchers.IO) {
            // 1. Check Offline Math & Unit Conversions first (instant <1ms)
            evaluateMathOrConversion(userQuery)?.let { return@withContext it }

            // 2. Search 22,000+ Offline Wikipedia & Medical Knowledge Base via BM25
            ensureLoaded(context)
            val totalDocs = docAnswers.size
            if (totalDocs == 0) return@withContext null

            val norm = VietnameseVoiceAssistant.normalizeVi(userQuery)
            val queryTokens = norm.split(' ')
                .filter { it.length > 1 && it !in STOPWORDS }
                .distinct()

            if (queryTokens.isEmpty()) return@withContext null

            val scores = HashMap<Int, Double>(256)
            val matchedTermsCount = HashMap<Int, Int>(256)
            val k1 = 1.5
            val b = 0.75

            for (qTok in queryTokens) {
                val postings = invertedIndex[qTok] ?: continue
                val df = postings.size
                val idf = ln(1.0 + (totalDocs - df + 0.5) / (df + 0.5))

                for (docId in postings) {
                    val docLen = docNormTokens[docId].size
                    // TF is 1 per distinct indexed token; boost exact rare tokens
                    val denom = 1.0 + k1 * (1.0 - b + b * (docLen / avgDocLen))
                    val termScore = idf * ((k1 + 1.0) / denom)
                    scores[docId] = (scores[docId] ?: 0.0) + termScore
                    matchedTermsCount[docId] = (matchedTermsCount[docId] ?: 0) + 1
                }
            }

            if (scores.isEmpty()) return@withContext null

            var bestDocId = -1
            var bestScore = 0.0
            for ((docId, rawScore) in scores) {
                val matchedCount = matchedTermsCount[docId] ?: 0
                val coverage = matchedCount.toDouble() / queryTokens.size.toDouble()
                val finalScore = rawScore * (0.6 + 0.4 * coverage)
                if (finalScore > bestScore) {
                    bestScore = finalScore
                    bestDocId = docId
                }
            }

            // Require solid relevance threshold so random gibberish doesn't return unrelated trivia
            val minMatched = if (queryTokens.size <= 2) queryTokens.size else 2
            val bestMatchedCount = if (bestDocId >= 0) (matchedTermsCount[bestDocId] ?: 0) else 0
            if (bestDocId >= 0 && bestMatchedCount >= minMatched && bestScore >= 3.2) {
                return@withContext docAnswers[bestDocId]
            }
            null
        }

    fun evaluateMathOrConversion(rawInput: String): String? {
        val norm = VietnameseVoiceAssistant.normalizeVi(rawInput)

        // Currency USD <-> VND approximate offline helper
        val usdMatch = Regex("(\\d+(?:[.,]\\d+)?)\\s*(?:usd|do la|do my)").find(norm)
        if (usdMatch != null && (norm.contains("vnd") || norm.contains("tien viet") || norm.contains("dong") || norm.contains("bang bao nhieu"))) {
            val usd = usdMatch.groupValues[1].replace(',', '.').toDoubleOrNull()
            if (usd != null) {
                val vnd = (usd * 25400.0).toLong()
                val formatted = String.format(Locale.US, "%,d", vnd).replace(',', '.')
                return "$usd đô la Mỹ tương đương khoảng $formatted đồng Việt Nam (theo tỷ giá tham khảo ngoại tuyến)."
            }
        }

        // Celsius -> Fahrenheit
        val cMatch = Regex("(\\d+(?:[.,]\\d+)?)\\s*do c\\b.*do f\\b").find(norm)
        if (cMatch != null) {
            val c = cMatch.groupValues[1].replace(',', '.').toDoubleOrNull()
            if (c != null) {
                val f = c * 9.0 / 5.0 + 32.0
                return String.format(Locale("vi", "VN"), "%.1f độ C bằng %.1f độ F.", c, f)
            }
        }

        // Square root ("căn bậc hai của X")
        val sqrtMatch = Regex("can bac hai cua\\s+(\\d+(?:[.,]\\d+)?)").find(norm)
        if (sqrtMatch != null) {
            val num = sqrtMatch.groupValues[1].replace(',', '.').toDoubleOrNull()
            if (num != null && num >= 0) {
                val res = sqrt(num)
                return "Căn bậc hai của ${formatNum(num)} bằng ${formatNum(res)}."
            }
        }

        // Percentage ("X phần trăm của Y")
        val pctOfMatch = Regex("(\\d+(?:[.,]\\d+)?)\\s*phan tram cua\\s+(\\d+(?:[.,]\\d+)?)").find(norm)
        if (pctOfMatch != null) {
            val p = pctOfMatch.groupValues[1].replace(',', '.').toDoubleOrNull()
            val total = pctOfMatch.groupValues[2].replace(',', '.').toDoubleOrNull()
            if (p != null && total != null) {
                val res = (p / 100.0) * total
                return "${formatNum(p)} phần trăm của ${formatNum(total)} bằng ${formatNum(res)}."
            }
        }

        // Basic arithmetic spoken or symbols ("A cộng/trừ/nhân/chia/mũ B")
        var mathExpr = rawInput.lowercase(Locale.ROOT)
            .replace(",", ".")
            .replace("cộng với", "+")
            .replace("cộng", "+")
            .replace("trừ đi", "-")
            .replace("trừ", "-")
            .replace("nhân với", "*")
            .replace("nhân", "*")
            .replace(" x ", "*")
            .replace("chia cho", "/")
            .replace("chia", "/")
            .replace("mũ", "^")

        val binOp = Regex("(-?\\d+(?:\\.\\d+)?)\\s*([+\\-*/^])\\s*(-?\\d+(?:\\.\\d+)?)").find(mathExpr)
        if (binOp != null) {
            val a = binOp.groupValues[1].toDoubleOrNull()
            val op = binOp.groupValues[2]
            val bVal = binOp.groupValues[3].toDoubleOrNull()
            if (a != null && bVal != null) {
                val ans = when (op) {
                    "+" -> a + bVal
                    "-" -> a - bVal
                    "*" -> a * bVal
                    "/" -> if (bVal != 0.0) a / bVal else return "Không thể chia một số cho 0."
                    "^" -> a.pow(bVal)
                    else -> null
                }
                if (ans != null && ans.isFinite()) {
                    return "Kết quả phép tính là ${formatNum(ans)}."
                }
            }
        }
        return null
    }

    private fun formatNum(v: Double): String {
        val asLong = v.toLong()
        return if (kotlin.math.abs(v - asLong.toDouble()) < 1e-6) {
            asLong.toString()
        } else {
            String.format(Locale("vi", "VN"), "%.2f", v)
        }
    }
}

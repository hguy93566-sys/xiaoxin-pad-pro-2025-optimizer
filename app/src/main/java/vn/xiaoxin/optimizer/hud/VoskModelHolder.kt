package vn.xiaoxin.optimizer.hud

import android.content.Context
import android.content.res.AssetManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import java.io.File
import java.io.FileOutputStream

/**
 * Thread-safe singleton holding the unpacked Vosk Vietnamese acoustic & 50,000-word language model
 * so both the "Tiểu Tân" Wake-Word Spotter and Full-Sentence Offline Voice Dictation share one C++ instance!
 */
object VoskModelHolder {

    private const val ASSET_MODEL_DIR = "model-vn"
    private const val TARGET_DIR_NAME = "vosk-model-vn-0.4"
    private const val MODEL_STAMP = "vn-0.4-r1"

    private val mutex = Mutex()

    @Volatile
    private var sharedModel: Model? = null

    fun peekModel(): Model? = sharedModel

    fun releaseModel() {
        val old = sharedModel
        sharedModel = null
        try {
            old?.close()
        } catch (_: Throwable) {
        }
    }

    suspend fun getOrLoadModel(context: Context): Model? = withContext(Dispatchers.IO) {
        sharedModel?.let { return@withContext it }
        mutex.withLock {
            sharedModel?.let { return@withLock it }
            try {
                LibVosk.setLogLevel(LogLevel.WARNINGS)
                val dir = ensureAssetModelUnpacked(context.applicationContext) ?: return@withLock null
                val loaded = Model(dir.absolutePath)
                sharedModel = loaded
                loaded
            } catch (_: Throwable) {
                null
            }
        }
    }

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
                copyAssetFolderRecursive(assets, "$assetPath/$child", File(destFile, child))
            }
        }
    }
}

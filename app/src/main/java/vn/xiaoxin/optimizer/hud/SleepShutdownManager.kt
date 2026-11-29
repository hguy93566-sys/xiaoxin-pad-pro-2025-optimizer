package vn.xiaoxin.optimizer.hud

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import vn.xiaoxin.optimizer.adb.AdbPairingService
import vn.xiaoxin.optimizer.widget.RamBoostEngine
import vn.xiaoxin.optimizer.widget.RamGuardService
import vn.xiaoxin.optimizer.widget.XiaoxinBoostWidgetProvider
import java.util.Locale

/**
 * Completely shuts down Tiểu Tân (HUD overlay, Wake-word microphone, Vosk native C++ memory,
 * background RAM service, notifications, and open Activity) so battery consumption drops to 0.00%.
 */
object SleepShutdownManager {

    const val ACTION_TIEU_TAN_SLEEP = "vn.xiaoxin.optimizer.action.TIEU_TAN_SLEEP_ALL"

    @Volatile
    private var isShuttingDown = false

    fun putTieuTanToSleep(context: Context, speakFarewell: Boolean = true) {
        if (isShuttingDown) return
        isShuttingDown = true
        val appCtx = context.applicationContext

        // 1. Persist sleeping state so nothing auto-restarts until user explicitly wakes Tiểu Tân
        FloatingHudService.setHudEnabled(appCtx, false)
        FloatingHudService.setWakeWordEnabled(appCtx, false)
        RamBoostEngine.setBackgroundGuardEnabled(appCtx, false)
        RamBoostEngine.saveLastSummary(appCtx, "😴 Tiểu Tân đang ngủ (0% pin) • Chạm 🎙️ để gọi dậy")
        XiaoxinBoostWidgetProvider.refreshAllWidgets(appCtx)

        Toast.makeText(
            appCtx,
            "😴 Tiểu Tân đang đi ngủ — Đã tắt hoàn toàn chạy nền (0% pin)!",
            Toast.LENGTH_LONG
        ).show()

        // Notify MainActivity (if open) to close cleanly
        appCtx.sendBroadcast(Intent(ACTION_TIEU_TAN_SLEEP).setPackage(appCtx.packageName))

        if (!speakFarewell) {
            finalizeCompleteStop(appCtx)
            return
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        var ttsRef: TextToSpeech? = null
        var finished = false

        val completeOnce = {
            if (!finished) {
                finished = true
                try {
                    ttsRef?.stop()
                    ttsRef?.shutdown()
                } catch (_: Throwable) {
                }
                finalizeCompleteStop(appCtx)
            }
        }

        ttsRef = TextToSpeech(appCtx) { status ->
            if (status == TextToSpeech.SUCCESS) {
                ttsRef?.language = Locale("vi", "VN")
                ttsRef?.setSpeechRate(1.05f)
                ttsRef?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) {
                        scope.launch { completeOnce() }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        scope.launch { completeOnce() }
                    }
                })
                ttsRef?.speak(
                    "Dạ, Tiểu Tân đi ngủ đây. Tạm biệt bạn!",
                    TextToSpeech.QUEUE_FLUSH,
                    null,
                    "SLEEP_BYE"
                )
            } else {
                completeOnce()
            }
        }

        // Safety timeout in case TTS engine doesn't fire callback
        scope.launch {
            delay(2800L)
            completeOnce()
        }
    }

    fun wakeUpTieuTan(context: Context) {
        val appCtx = context.applicationContext
        FloatingHudService.setHudEnabled(appCtx, true)
        FloatingHudService.setWakeWordEnabled(appCtx, true)
        RamBoostEngine.saveLastSummary(appCtx, "🟢 Tiểu Tân đã thức dậy • Chạy siêu tiết kiệm pin")
        XiaoxinBoostWidgetProvider.refreshAllWidgets(appCtx)
        FloatingHudService.startHudIfAllowed(appCtx)
    }

    private fun finalizeCompleteStop(appCtx: Context) {
        try {
            appCtx.stopService(Intent(appCtx, FloatingHudService::class.java))
        } catch (_: Throwable) {
        }
        try {
            appCtx.stopService(Intent(appCtx, RamGuardService::class.java))
        } catch (_: Throwable) {
        }
        try {
            appCtx.stopService(Intent(appCtx, AdbPairingService::class.java))
        } catch (_: Throwable) {
        }

        // Free native C++ Vosk model memory completely
        VoskModelHolder.releaseModel()

        try {
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancelAll()
        } catch (_: Throwable) {
        }

        XiaoxinBoostWidgetProvider.refreshAllWidgets(appCtx)
        isShuttingDown = false
    }
}

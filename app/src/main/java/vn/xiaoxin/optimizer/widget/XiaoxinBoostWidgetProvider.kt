package vn.xiaoxin.optimizer.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import android.widget.Toast
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import vn.xiaoxin.optimizer.MainActivity
import vn.xiaoxin.optimizer.R

class XiaoxinBoostWidgetProvider : AppWidgetProvider() {

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        if (RamBoostEngine.isBackgroundGuardEnabled(context)) {
            RamGuardService.startServiceSafely(context)
        }
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        refreshAllWidgets(context)
        if (RamBoostEngine.isBackgroundGuardEnabled(context)) {
            RamGuardService.startServiceSafely(context)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_WIDGET_BOOST) {
            val pendingResult = goAsync()
            showCleaningState(context)

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            scope.launch {
                try {
                    val outcome = RamBoostEngine.boostNow(context, isAutoBackground = false)
                    refreshAllWidgets(context)
                    RamGuardService.startServiceSafely(context)

                    val toastMsg = if (outcome.freedMb > 0) {
                        "⚡ Đã giải phóng +${outcome.freedMb} MB RAM! (Trống ${outcome.afterSnapshot.availGbText} GB)"
                    } else {
                        "⚡ Máy đã sạch tối ưu! (Trống ${outcome.afterSnapshot.availGbText} GB RAM)"
                    }
                    Toast.makeText(context.applicationContext, toastMsg, Toast.LENGTH_SHORT).show()
                } finally {
                    pendingResult.finish()
                }
            }
        }
    }

    companion object {
        const val ACTION_WIDGET_BOOST = "vn.xiaoxin.optimizer.action.WIDGET_BOOST_NOW"

        fun hasPlacedWidgets(context: Context): Boolean {
            val mgr = AppWidgetManager.getInstance(context)
            val ids = mgr.getAppWidgetIds(ComponentName(context, XiaoxinBoostWidgetProvider::class.java))
            return ids.isNotEmpty()
        }

        private fun showCleaningState(context: Context) {
            val mgr = AppWidgetManager.getInstance(context)
            val ids = mgr.getAppWidgetIds(ComponentName(context, XiaoxinBoostWidgetProvider::class.java))
            if (ids.isEmpty()) return

            val views = buildRemoteViews(
                context = context,
                percentText = "...",
                progress = 100,
                detailText = "⏳ Đang đóng tiến trình rác & giải phóng RAM...",
                buttonText = "Đang dọn"
            )
            mgr.updateAppWidget(ids, views)
        }

        fun refreshAllWidgets(context: Context) {
            val mgr = AppWidgetManager.getInstance(context)
            val ids = mgr.getAppWidgetIds(ComponentName(context, XiaoxinBoostWidgetProvider::class.java))
            if (ids.isEmpty()) return

            val snap = RamBoostEngine.readMemorySnapshot(context)
            val lastSummary = RamBoostEngine.getLastSummary(context)
            val detail = "Dùng ${snap.usedGbText}/${snap.totalGbText} GB • $lastSummary"

            val views = buildRemoteViews(
                context = context,
                percentText = "${snap.usedPercent}%",
                progress = snap.usedPercent,
                detailText = detail,
                buttonText = "⚡ Dọn RAM"
            )
            mgr.updateAppWidget(ids, views)
        }

        private fun buildRemoteViews(
            context: Context,
            percentText: String,
            progress: Int,
            detailText: String,
            buttonText: String
        ): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_ram_booster)
            views.setTextViewText(R.id.tvWidgetPercent, percentText)
            views.setProgressBar(R.id.pbWidgetRam, 100, progress, false)
            views.setTextViewText(R.id.tvWidgetRamDetail, detailText)
            views.setTextViewText(R.id.btnWidgetBoost, buttonText)

            val boostIntent = Intent(context, XiaoxinBoostWidgetProvider::class.java).apply {
                action = ACTION_WIDGET_BOOST
            }
            val boostPending = PendingIntent.getBroadcast(
                context,
                3001,
                boostIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.btnWidgetBoost, boostPending)

            val voiceIntent = Intent(context, MainActivity::class.java).apply {
                action = MainActivity.ACTION_START_VOICE_ASSISTANT
                putExtra(MainActivity.EXTRA_AUTO_LISTEN, true)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val voicePending = PendingIntent.getActivity(
                context,
                3003,
                voiceIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.btnWidgetVoice, voicePending)

            val openAppIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openAppPending = PendingIntent.getActivity(
                context,
                3002,
                openAppIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widgetRoot, openAppPending)

            return views
        }
    }
}

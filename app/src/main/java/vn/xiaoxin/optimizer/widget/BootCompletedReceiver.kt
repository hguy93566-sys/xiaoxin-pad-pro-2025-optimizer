package vn.xiaoxin.optimizer.widget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                XiaoxinBoostWidgetProvider.refreshAllWidgets(context)
                if (RamBoostEngine.isBackgroundGuardEnabled(context)) {
                    RamGuardService.startServiceSafely(context)
                }
            }
        }
    }
}

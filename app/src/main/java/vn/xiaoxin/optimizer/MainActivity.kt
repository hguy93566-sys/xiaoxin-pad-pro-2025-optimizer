package vn.xiaoxin.optimizer

import android.Manifest
import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import vn.xiaoxin.optimizer.adb.AdbPairingService
import vn.xiaoxin.optimizer.adb.WirelessAdbShellEngine
import vn.xiaoxin.optimizer.data.AppInstallState
import vn.xiaoxin.optimizer.data.AppItemUi
import vn.xiaoxin.optimizer.data.SafetyLevel
import vn.xiaoxin.optimizer.data.ZuiBloatwareCatalog
import vn.xiaoxin.optimizer.databinding.ActivityMainBinding
import vn.xiaoxin.optimizer.databinding.DialogWirelessAdbBinding
import vn.xiaoxin.optimizer.hud.FloatingHudService
import vn.xiaoxin.optimizer.hud.SleepShutdownManager
import vn.xiaoxin.optimizer.offline.OfflineKnowledgeEngine
import vn.xiaoxin.optimizer.offline.UadDatabaseRepository
import vn.xiaoxin.optimizer.shizuku.ShellResult
import vn.xiaoxin.optimizer.shizuku.ShizukuShellManager
import vn.xiaoxin.optimizer.ui.BloatAppAdapter
import vn.xiaoxin.optimizer.voice.VietnameseVoiceAssistant
import vn.xiaoxin.optimizer.widget.RamBoostEngine
import vn.xiaoxin.optimizer.widget.RamGuardService
import vn.xiaoxin.optimizer.widget.XiaoxinBoostWidgetProvider
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var shizukuManager: ShizukuShellManager
    private lateinit var adapter: BloatAppAdapter
    private lateinit var voiceAssistant: VietnameseVoiceAssistant

    private val allScannedItems = mutableListOf<AppItemUi>()
    private val selectedPackages = mutableSetOf<String>()

    private var activeWirelessDialog: AlertDialog? = null
    private var liveRamTickerJob: Job? = null

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        startNotificationPairingAndOpenSettings()
    }

    private val guardNotifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        RamGuardService.startServiceSafely(this)
    }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            voiceAssistant.startListening()
        } else {
            Toast.makeText(
                this,
                "Cần cấp quyền Micro để Trợ lý nghe giọng nói tiếng Việt!",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private val adbStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == SleepShutdownManager.ACTION_TIEU_TAN_SLEEP) {
                finishAndRemoveTask()
                return
            }
            val msg = intent?.getStringExtra(AdbPairingService.EXTRA_MESSAGE)
            if (!msg.isNullOrBlank()) {
                appendLog("[Wireless ADB] $msg")
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
            }
            refreshConnectionBanner()
            if (WirelessAdbShellEngine.isConnected(this@MainActivity)) {
                activeWirelessDialog?.dismiss()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.tvLogs.text =
            "Sẵn sàng (v4.0 — Trợ lý Giọng nói Tiếng Việt AI + Widget Dọn RAM Chạy Nền).\n"

        ContextCompat.registerReceiver(
            this,
            adbStatusReceiver,
            IntentFilter().apply {
                addAction(AdbPairingService.ACTION_ADB_STATUS_CHANGED)
                addAction(SleepShutdownManager.ACTION_TIEU_TAN_SLEEP)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        shizukuManager = ShizukuShellManager {
            runOnUiThread {
                refreshConnectionBanner()
                if (shizukuManager.hasPermission() && !shizukuManager.isServiceConnected()) {
                    shizukuManager.bindServiceIfPossible()
                }
            }
        }
        shizukuManager.registerListeners()

        setupVoiceAssistant()
        setupFloatingHudControls()
        setupHeaderAndTabs()
        setupRamWidgetCard()
        setupDebloatTab()
        setupOptimizeTab()
        setupLogTab()

        refreshDeviceInfo()
        refreshConnectionBanner()
        reloadPackages()

        if (RamBoostEngine.isBackgroundGuardEnabled(this)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                guardNotifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                RamGuardService.startServiceSafely(this)
            }
        }

        if (!WirelessAdbShellEngine.isConnected(this)) {
            lifecycleScope.launch {
                val (ok, msg) = WirelessAdbShellEngine.tryAutoConnect(this@MainActivity)
                if (ok) {
                    appendLog("[Tự động kết nối] $msg")
                }
                refreshConnectionBanner()
            }
        }

        handleAssistOrWidgetVoiceIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleAssistOrWidgetVoiceIntent(intent)
    }

    private fun handleAssistOrWidgetVoiceIntent(intent: Intent?) {
        val action = intent?.action ?: return
        val shouldAutoListen = action == ACTION_START_VOICE_ASSISTANT ||
            action == Intent.ACTION_ASSIST ||
            action == Intent.ACTION_VOICE_COMMAND ||
            intent.getBooleanExtra(EXTRA_AUTO_LISTEN, false)

        if (shouldAutoListen) {
            // If Tiểu Tân was put to sleep, wake it back up automatically when user taps Widget Mic!
            if (!FloatingHudService.isHudEnabled(this) && Settings.canDrawOverlays(this)) {
                SleepShutdownManager.wakeUpTieuTan(this)
                binding.switchFloatingHud.isChecked = true
                binding.switchWakeTieuTan.isChecked = true
            }
            binding.tabLayout.getTabAt(0)?.select()
            binding.root.postDelayed({
                requestMicAndListen()
            }, 250L)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshConnectionBanner()
        startLiveRamTicker()
        XiaoxinBoostWidgetProvider.refreshAllWidgets(this)
        if (shizukuManager.hasPermission() && !shizukuManager.isServiceConnected()) {
            shizukuManager.bindServiceIfPossible()
        }
    }

    override fun onPause() {
        super.onPause()
        liveRamTickerJob?.cancel()
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            unregisterReceiver(adbStatusReceiver)
        } catch (_: Throwable) {
        }
        voiceAssistant.destroy()
        shizukuManager.unregisterListeners()
    }

    // ==================== TAB 0: VIETNAMESE VOICE ASSISTANT ====================

    private fun setupVoiceAssistant() {
        voiceAssistant = VietnameseVoiceAssistant(
            context = this,
            scope = lifecycleScope,
            onStateChanged = { stateLabel, isListening ->
                runOnUiThread {
                    binding.tvVoiceState.text = stateLabel
                    if (isListening) {
                        // Pause HUD Vosk wake-word while in-app mic is recording
                        if (FloatingHudService.isHudEnabled(this) && Settings.canDrawOverlays(this)) {
                            startService(
                                Intent(this, FloatingHudService::class.java).apply {
                                    action = FloatingHudService.ACTION_PAUSE_WAKE_TEMP
                                }
                            )
                        }
                        binding.btnVoiceMic.text = "🔴 Đang nghe..."
                        binding.btnVoiceMic.backgroundTintList =
                            android.content.res.ColorStateList.valueOf(
                                ContextCompat.getColor(this, R.color.accent_red)
                            )
                    } else {
                        binding.btnVoiceMic.text = "🎙️ Bắt đầu nói"
                        binding.btnVoiceMic.backgroundTintList =
                            android.content.res.ColorStateList.valueOf(
                                ContextCompat.getColor(this, R.color.accent_green)
                            )
                        // Resume HUD Vosk wake-word once finished
                        if (!stateLabel.contains("Đang xử lý") && !stateLabel.contains("Đang nhận diện")) {
                            FloatingHudService.startHudIfAllowed(this)
                        }
                    }
                }
            },
            onPartialSpeech = { partial ->
                runOnUiThread {
                    if (partial.isNotEmpty()) {
                        binding.tvVoicePartial.text = partial
                    } else {
                        binding.tvVoicePartial.text =
                            "Hỗ trợ: 'Dọn RAM', 'Mở YouTube', 'Tìm YouTube nhạc...', 'Pin còn bao nhiêu', 'Tăng âm lượng', hoặc hỏi AI!"
                    }
                }
            },
            onTurnAdded = { role, message ->
                runOnUiThread {
                    val prefix = if (role == "user") "🗣️ Bạn" else "🤖 Tiểu Tân AI"
                    binding.tvVoiceChatHistory.append("$prefix: $message\n\n")
                    binding.scrollVoiceChat.post {
                        binding.scrollVoiceChat.fullScroll(View.FOCUS_DOWN)
                    }
                    updateLiveRamUi()
                }
            }
        )

        binding.btnVoiceMic.setOnClickListener {
            requestMicAndListen()
        }

        binding.btnStopVoiceTts.setOnClickListener {
            voiceAssistant.stopSpeaking()
            voiceAssistant.stopListening()
        }

        binding.switchContinuousVoice.setOnCheckedChangeListener { _, isChecked ->
            voiceAssistant.continuousMode = isChecked
        }

        binding.btnClearVoiceChat.setOnClickListener {
            voiceAssistant.clearConversation()
            binding.tvVoiceChatHistory.text =
                "🤖 Tiểu Tân AI: Đã làm mới cuộc trò chuyện. Chạm '🎙️ Bắt đầu nói' để ra lệnh nhé!\n\n"
        }

        binding.btnAiSettings.setOnClickListener {
            showGeminiKeyDialog()
        }

        val sendTypedAction = {
            val txt = binding.etVoiceTextInput.text?.toString()?.trim() ?: ""
            if (txt.isNotEmpty()) {
                binding.etVoiceTextInput.setText("")
                voiceAssistant.submitTextCommand(txt)
            }
        }

        binding.btnSendVoiceText.setOnClickListener { sendTypedAction() }
        binding.etVoiceTextInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendTypedAction()
                true
            } else {
                false
            }
        }

        binding.chipCmdRam.setOnClickListener {
            voiceAssistant.submitTextCommand("Giải phóng RAM ngay")
        }
        binding.chipCmdSleep.setOnClickListener {
            SleepShutdownManager.putTieuTanToSleep(this, speakFarewell = true)
        }
        binding.chipCmdBattery.setOnClickListener {
            voiceAssistant.submitTextCommand("Pin còn bao nhiêu phần trăm")
        }
        binding.chipCmdYoutube.setOnClickListener {
            voiceAssistant.submitTextCommand("Mở nhạc Lofi chill trên YouTube")
        }
        binding.chipCmdYtNext.setOnClickListener {
            voiceAssistant.submitTextCommand("Chuyển bài")
        }
        binding.chipCmdYtSearch.setOnClickListener {
            voiceAssistant.submitTextCommand("Tìm kiếm nhạc trẻ remix trên YouTube")
        }
        binding.chipCmdYtExit.setOnClickListener {
            voiceAssistant.submitTextCommand("Thoát YouTube")
        }
        binding.chipCmdAskAi.setOnClickListener {
            voiceAssistant.submitTextCommand("Cho tôi 3 mẹo sử dụng Xiaoxin Pad Pro 12.7 bền pin nhất")
        }
    }

    private fun setupFloatingHudControls() {
        binding.switchFloatingHud.isChecked = FloatingHudService.isHudEnabled(this)
        binding.switchWakeTieuTan.isChecked = FloatingHudService.isWakeWordEnabled(this)

        // Start automatically on launch if permissions are ready
        if (FloatingHudService.isHudEnabled(this) && Settings.canDrawOverlays(this)) {
            FloatingHudService.startHudIfAllowed(this)
        }

        binding.switchFloatingHud.setOnCheckedChangeListener { _, isChecked ->
            FloatingHudService.setHudEnabled(this, isChecked)
            if (isChecked) {
                if (!Settings.canDrawOverlays(this)) {
                    Toast.makeText(
                        this,
                        "Hãy bật quyền 'Hiển thị trên các ứng dụng khác' cho Xiaoxin Optimizer!",
                        Toast.LENGTH_LONG
                    ).show()
                    startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            android.net.Uri.parse("package:$packageName")
                        )
                    )
                } else {
                    if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
                        PackageManager.PERMISSION_GRANTED
                    ) {
                        micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                    FloatingHudService.startHudIfAllowed(this)
                    Toast.makeText(
                        this,
                        "🟢 Đã bật HUD Thời Gian Thực ở góc phải trên màn hình!",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } else {
                stopService(Intent(this, FloatingHudService::class.java))
                Toast.makeText(this, "Đã tắt HUD góc màn hình.", Toast.LENGTH_SHORT).show()
            }
        }

        binding.switchWakeTieuTan.setOnCheckedChangeListener { _, isChecked ->
            FloatingHudService.setWakeWordEnabled(this, isChecked)
            if (FloatingHudService.isHudEnabled(this) && Settings.canDrawOverlays(this)) {
                FloatingHudService.startHudIfAllowed(this)
            }
        val msg = if (isChecked) {
            "👂 Đã bật lắng nghe từ khóa 'Tiểu Tân'!"
        } else {
            "Đã tạm tắt gọi bằng từ khóa 'Tiểu Tân' (HUD RAM vẫn hiển thị)."
        }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }

        refreshOfflineDbStatusLabel()
        binding.btnSyncLatestDb.setOnClickListener {
            binding.btnSyncLatestDb.isEnabled = false
            binding.progressBar.visibility = View.VISIBLE
            lifecycleScope.launch {
                val (ok, syncMsg) = UadDatabaseRepository.syncLatestFromOnline(this@MainActivity)
                OfflineKnowledgeEngine.ensureLoaded(this@MainActivity)
                refreshOfflineDbStatusLabel()
                if (ok) {
                    reloadPackages()
                }
                binding.progressBar.visibility = View.GONE
                binding.btnSyncLatestDb.isEnabled = true
                appendLog(syncMsg)
                Toast.makeText(this@MainActivity, syncMsg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun refreshOfflineDbStatusLabel() {
        lifecycleScope.launch {
            val meta = withContext(Dispatchers.IO) {
                OfflineKnowledgeEngine.ensureLoaded(this@MainActivity)
                OfflineKnowledgeEngine.readMetadata(this@MainActivity)
            }
            binding.tvOfflineDbStatus.text =
                "📚 Kho AI Offline: ${meta.kbEntries} mục (Hội thoại AI Alpaca-GPT4 + Wikipedia + Y tế) • ${meta.massiveVoiceUtterances} mẫu NLU Giọng nói Alexa • ${meta.uadPackages} gói UAD-ng"
        }
    }

    private fun requestMicAndListen() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            voiceAssistant.toggleListening()
        } else {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun showGeminiKeyDialog() {
        val prefs = getSharedPreferences(VietnameseVoiceAssistant.PREFS_VOICE, Context.MODE_PRIVATE)
        val currentKey = prefs.getString(VietnameseVoiceAssistant.KEY_GEMINI_API, "") ?: ""

        val input = EditText(this).apply {
            hint = "Để trống để dùng AI miễn phí tích hợp sẵn, hoặc dán Gemini API Key (AIza...)"
            setText(currentKey)
            setPadding(48, 36, 48, 36)
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("Cấu hình Bộ Não AI Tiếng Việt")
            .setMessage(
                "Mặc định ứng dụng đã tích hợp sẵn AI đám mây miễn phí (không cần nhập Key vẫn hỏi đáp tiếng Việt thoải mái).\n\n" +
                    "Nếu bạn có khóa Google Gemini 2.5 Flash riêng, có thể dán vào dưới đây để tốc độ cao hơn nữa:"
            )
            .setView(input)
            .setPositiveButton("Lưu") { _, _ ->
                prefs.edit()
                    .putString(VietnameseVoiceAssistant.KEY_GEMINI_API, input.text?.toString()?.trim() ?: "")
                    .apply()
                Toast.makeText(this, "Đã lưu cấu hình AI!", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    // ==================== RAM WIDGET & LIVE TICKER ====================

    private fun startLiveRamTicker() {
        liveRamTickerJob?.cancel()
        liveRamTickerJob = lifecycleScope.launch {
            while (isActive) {
                updateLiveRamUi()
                delay(3000L)
            }
        }
    }

    private fun updateLiveRamUi() {
        val snap = RamBoostEngine.readMemorySnapshot(this)
        binding.tvLiveRamBadge.text =
            "${snap.usedGbText} / ${snap.totalGbText} GB (${snap.usedPercent}%)"
        binding.pbLiveRam.progress = snap.usedPercent
        binding.tvLiveRamDetail.text =
            "RAM trống: ${snap.availGbText} GB • ${RamBoostEngine.getLastSummary(this)}"
    }

    private fun setupRamWidgetCard() {
        binding.switchBgRamGuard.isChecked = RamBoostEngine.isBackgroundGuardEnabled(this)
        updateLiveRamUi()

        binding.switchBgRamGuard.setOnCheckedChangeListener { _, isChecked ->
            RamBoostEngine.setBackgroundGuardEnabled(this, isChecked)
            if (isChecked) {
                RamGuardService.startServiceSafely(this)
                Toast.makeText(
                    this,
                    "Đã bật chạy nền cập nhật Widget & tự dọn RAM khi đầy!",
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                stopService(Intent(this, RamGuardService::class.java))
                Toast.makeText(this, "Đã tắt dịch vụ chạy nền.", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnBoostRamNow.setOnClickListener {
            binding.btnBoostRamNow.isEnabled = false
            binding.progressBar.visibility = View.VISIBLE
            lifecycleScope.launch {
                val outcome = RamBoostEngine.boostNow(this@MainActivity, isAutoBackground = false)
                XiaoxinBoostWidgetProvider.refreshAllWidgets(this@MainActivity)
                updateLiveRamUi()
                binding.progressBar.visibility = View.GONE
                binding.btnBoostRamNow.isEnabled = true

                val modeTag = if (outcome.usedAdbDeepClean) "Dọn sâu ADB + RAM" else "Dọn tiến trình nền"
                val msg = if (outcome.freedMb > 0) {
                    "⚡ Đã giải phóng +${outcome.freedMb} MB RAM ($modeTag)! RAM trống: ${outcome.afterSnapshot.availGbText} GB"
                } else {
                    "⚡ Máy đang ở mức tối ưu sạch nhất! RAM trống: ${outcome.afterSnapshot.availGbText} GB"
                }
                appendLog(msg)
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
            }
        }

        binding.btnPinWidget.setOnClickListener {
            requestPinRamWidget()
        }
    }

    private fun requestPinRamWidget() {
        val mgr = AppWidgetManager.getInstance(this)
        val provider = ComponentName(this, XiaoxinBoostWidgetProvider::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && mgr.isRequestPinAppWidgetSupported) {
            val pinned = mgr.requestPinAppWidget(provider, null, null)
            if (pinned) {
                Toast.makeText(
                    this,
                    "Hãy bấm 'Thêm / Add' trên hộp thoại vừa hiện để đặt Widget (có cả nút 🎙️ Nói & ⚡ Dọn RAM) ra màn hình chính!",
                    Toast.LENGTH_LONG
                ).show()
                return
            }
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("Cách đặt Widget AI & Giải Phóng RAM")
            .setMessage(
                "Nhấn giữ vào khoảng trống trên Màn hình chính -> chọn 'Tiện ích (Widgets)' -> kéo thẻ 'Xiaoxin AI & Giải Phóng RAM' thả ra màn hình!"
            )
            .setPositiveButton("Đã hiểu", null)
            .show()
    }

    private fun refreshDeviceInfo() {
        val model = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        val androidVer = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
        val displayBuild = Build.DISPLAY ?: ""
        binding.tvDeviceInfo.text = "$model • $androidVer • Build: $displayBuild"
    }

    private fun refreshConnectionBanner() {
        val localAdbConnected = WirelessAdbShellEngine.isConnected(this)
        val shizukuReady = shizukuManager.isServiceConnected() || shizukuManager.hasPermission()

        when {
            localAdbConnected -> {
                binding.tvShizukuStatus.text =
                    "Trạng thái: ✅ Đã kết nối ADB Trực Tiếp + Trợ Lý Giọng Nói Tiếng Việt Sẵn Sàng"
                binding.tvShizukuStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
                binding.btnConnectShizuku.text = "Đã kết nối"
            }
            shizukuReady -> {
                binding.tvShizukuStatus.text =
                    "Trạng thái: ✅ Đang dùng quyền dự phòng (${shizukuManager.getPrivilegeLabel()})"
                binding.tvShizukuStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
                binding.btnConnectShizuku.text = "Đã sẵn sàng"
            }
            else -> {
                binding.tvShizukuStatus.text =
                    "🎙️ Trợ Lý Giọng Nói & Widget RAM Chạy Nền: Đang hoạt động sẵn sàng"
                binding.tvShizukuStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_blue))
                binding.btnConnectShizuku.text = "Kết nối ADB sâu"
            }
        }
    }

    private fun setupHeaderAndTabs() {
        binding.btnOpenShizuku.setOnClickListener {
            showWirelessAdbDialog()
        }

        binding.btnConnectShizuku.setOnClickListener {
            binding.progressBar.visibility = View.VISIBLE
            lifecycleScope.launch {
                val (ok, msg) = WirelessAdbShellEngine.tryAutoConnect(this@MainActivity)
                binding.progressBar.visibility = View.GONE
                appendLog("[Kết nối ADB] $msg")
                refreshConnectionBanner()
                if (ok) {
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                    showWirelessAdbDialog()
                }
            }
        }

        binding.tabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab?) {
                val pos = tab?.position ?: 0
                binding.panelVoice.visibility = if (pos == 0) View.VISIBLE else View.GONE
                binding.panelOptimize.visibility = if (pos == 1) View.VISIBLE else View.GONE
                binding.panelDebloat.visibility = if (pos == 2) View.VISIBLE else View.GONE
                binding.panelLogs.visibility = if (pos == 3) View.VISIBLE else View.GONE
            }

            override fun onTabUnselected(tab: TabLayout.Tab?) {}
            override fun onTabReselected(tab: TabLayout.Tab?) {}
        })
    }

    private fun showWirelessAdbDialog() {
        val dialogBinding = DialogWirelessAdbBinding.inflate(layoutInflater)
        val savedPort = WirelessAdbShellEngine.getLastConnectPort(this)
        if (savedPort > 0) {
            dialogBinding.etConnectPort.setText(savedPort.toString())
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setView(dialogBinding.root)
            .setNegativeButton("Đóng", null)
            .create()

        activeWirelessDialog = dialog

        dialogBinding.btnStartNotifPairing.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                startNotificationPairingAndOpenSettings()
            }
        }

        dialogBinding.btnManualPair.setOnClickListener {
            val portStr = dialogBinding.etPairingPort.text?.toString()?.trim() ?: ""
            val codeStr = dialogBinding.etPairingCode.text?.toString()?.trim() ?: ""
            val connectPort = dialogBinding.etConnectPort.text?.toString()?.trim()?.toIntOrNull() ?: -1
            val port = portStr.toIntOrNull() ?: -1

            if (port !in 1..65535 || codeStr.length != 6) {
                Toast.makeText(
                    this,
                    "Hãy nhập đúng Cổng ghép nối (vd: 39421) và Mã 6 chữ số!",
                    Toast.LENGTH_LONG
                ).show()
                return@setOnClickListener
            }

            binding.progressBar.visibility = View.VISIBLE
            lifecycleScope.launch {
                val (ok, msg) = WirelessAdbShellEngine.pairAndConnect(
                    context = this@MainActivity,
                    pairingPort = port,
                    pairingCode = codeStr,
                    optionalConnectPort = connectPort
                )
                binding.progressBar.visibility = View.GONE
                appendLog("[Ghép nối trực tiếp] $msg")
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                refreshConnectionBanner()
                if (ok && WirelessAdbShellEngine.isConnected(this@MainActivity)) {
                    dialog.dismiss()
                }
            }
        }

        dialogBinding.btnManualConnectPort.setOnClickListener {
            val connectPort = dialogBinding.etConnectPort.text?.toString()?.trim()?.toIntOrNull() ?: -1
            if (connectPort !in 1..65535) {
                Toast.makeText(this, "Hãy nhập cổng kết nối hợp lệ (vd: 41523)!", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            binding.progressBar.visibility = View.VISIBLE
            lifecycleScope.launch {
                val (ok, msg) = WirelessAdbShellEngine.connectWithPort(this@MainActivity, connectPort)
                binding.progressBar.visibility = View.GONE
                appendLog("[Kết nối Cổng $connectPort] $msg")
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                refreshConnectionBanner()
                if (ok) {
                    dialog.dismiss()
                }
            }
        }

        dialog.show()
    }

    private fun startNotificationPairingAndOpenSettings() {
        val svcIntent = Intent(this, AdbPairingService::class.java).apply {
            action = AdbPairingService.ACTION_START
        }
        ContextCompat.startForegroundService(this, svcIntent)

        Toast.makeText(
            this,
            "Đã ghim thông báo chờ mã! Hãy bật 'Gỡ lỗi không dây' -> 'Ghép nối bằng mã ghép nối'.",
            Toast.LENGTH_LONG
        ).show()

        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        } catch (_: Throwable) {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            } catch (_: Throwable) {
            }
        }
    }

    private suspend fun executeShell(command: String): ShellResult {
        if (WirelessAdbShellEngine.isConnected(this)) {
            return WirelessAdbShellEngine.runShell(this, command)
        }
        val (reconnected, _) = WirelessAdbShellEngine.tryAutoConnect(this)
        if (reconnected) {
            withContext(Dispatchers.Main) { refreshConnectionBanner() }
            return WirelessAdbShellEngine.runShell(this, command)
        }
        if (shizukuManager.isBinderAlive() && shizukuManager.hasPermission()) {
            return shizukuManager.runShell(command)
        }
        return WirelessAdbShellEngine.runShell(this, command)
    }

    private fun ensureShellReady(): Boolean {
        if (WirelessAdbShellEngine.isConnected(this)) return true
        if (shizukuManager.isBinderAlive() && shizukuManager.hasPermission()) return true

        showWirelessAdbDialog()
        Toast.makeText(
            this,
            "Tính năng sâu này cần kết nối ADB (hoặc cắm cáp chạy Tool 1-Click trên PC)!",
            Toast.LENGTH_SHORT
        ).show()
        return false
    }

    // ==================== DEBLOATER TAB ====================

    private fun setupDebloatTab() {
        adapter = BloatAppAdapter {
            syncSelectedSetFromVisibleItems()
            updateSelectedCounter()
        }
        binding.rvApps.layoutManager = LinearLayoutManager(this)
        binding.rvApps.adapter = adapter

        binding.btnRefreshApps.setOnClickListener { reloadPackages() }

        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                applyFilters()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        binding.chipGroupFilter.setOnCheckedStateChangeListener { _, _ -> applyFilters() }

        binding.btnSelectRecommended.setOnClickListener {
            var countAdded = 0
            adapter.getCurrentItems().forEach { item ->
                if (item.safetyLevel == SafetyLevel.RECOMMENDED && item.state == AppInstallState.ACTIVE) {
                    item.isSelected = true
                    selectedPackages.add(item.packageName)
                    countAdded++
                }
            }
            adapter.notifyDataSetChanged()
            updateSelectedCounter()
            Toast.makeText(this, "Đã chọn $countAdded app rác khuyên xóa an toàn", Toast.LENGTH_SHORT).show()
        }

        binding.btnClearSelection.setOnClickListener {
            selectedPackages.clear()
            allScannedItems.forEach { it.isSelected = false }
            adapter.getCurrentItems().forEach { it.isSelected = false }
            adapter.notifyDataSetChanged()
            updateSelectedCounter()
        }

        binding.btnUninstallSelected.setOnClickListener { confirmAndUninstallSelected() }
        binding.btnRestoreSelected.setOnClickListener { confirmAndRestoreSelected() }
    }

    private fun syncSelectedSetFromVisibleItems() {
        adapter.getCurrentItems().forEach { item ->
            if (item.isSelected) selectedPackages.add(item.packageName)
            else selectedPackages.remove(item.packageName)
        }
    }

    private fun updateSelectedCounter() {
        binding.tvSelectedCount.text = "Đã chọn: ${selectedPackages.size} app"
    }

    private fun getInstalledPackagesCompat(): List<PackageInfo> {
        val flags = PackageManager.MATCH_UNINSTALLED_PACKAGES or PackageManager.MATCH_DISABLED_COMPONENTS
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getInstalledPackages(PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            packageManager.getInstalledPackages(flags)
        }
    }

    private fun reloadPackages() {
        binding.progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) {
                val pkgInfos = getInstalledPackagesCompat()
                val pkgMap = pkgInfos.associateBy { it.packageName }
                val result = mutableListOf<AppItemUi>()

                for (entry in ZuiBloatwareCatalog.CURATED_LIST) {
                    val info = pkgMap[entry.packageName]
                    val appInfo = info?.applicationInfo ?: continue
                    val state = when {
                        (appInfo.flags and ApplicationInfo.FLAG_INSTALLED) == 0 -> AppInstallState.UNINSTALLED
                        !appInfo.enabled -> AppInstallState.DISABLED
                        else -> AppInstallState.ACTIVE
                    }
                    result.add(
                        AppItemUi(
                            packageName = entry.packageName,
                            displayName = entry.titleVi,
                            description = entry.descriptionVi,
                            safetyLevel = entry.safetyLevel,
                            state = state,
                            isKeyboard = entry.isKeyboard,
                            isSelected = entry.packageName in selectedPackages
                        )
                    )
                }

                for (info in pkgInfos) {
                    val pkg = info.packageName
                    if (pkg in ZuiBloatwareCatalog.CURATED_BY_PKG) continue
                    if (ZuiBloatwareCatalog.isProtected(pkg)) continue

                    val uadEntry = UadDatabaseRepository.lookup(this@MainActivity, pkg)
                    if (uadEntry != null && uadEntry.removalTier.equals("Unsafe", ignoreCase = true)) {
                        continue
                    }

                    val appInfo = info.applicationInfo ?: continue
                    val state = when {
                        (appInfo.flags and ApplicationInfo.FLAG_INSTALLED) == 0 -> AppInstallState.UNINSTALLED
                        !appInfo.enabled -> AppInstallState.DISABLED
                        else -> AppInstallState.ACTIVE
                    }
                    val label = try {
                        packageManager.getApplicationLabel(appInfo).toString()
                    } catch (_: Throwable) {
                        pkg
                    }
                    val isSys = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                    val safety = if (uadEntry != null) {
                        UadDatabaseRepository.mapTierToSafety(uadEntry.removalTier)
                    } else {
                        SafetyLevel.USER_SCAN
                    }
                    val desc = when {
                        uadEntry != null && uadEntry.description.isNotEmpty() -> {
                            "[UAD-ng • ${uadEntry.removalTier}] ${uadEntry.description}"
                        }
                        isSys -> "Ứng dụng hệ thống ZUI/Android (Chỉ gỡ nếu bạn biết rõ chức năng)."
                        else -> "Ứng dụng cài thêm trên máy."
                    }
                    result.add(
                        AppItemUi(
                            packageName = pkg,
                            displayName = label,
                            description = desc,
                            safetyLevel = safety,
                            state = state,
                            isKeyboard = false,
                            isSelected = pkg in selectedPackages
                        )
                    )
                }
                result
            }

            allScannedItems.clear()
            allScannedItems.addAll(items)
            binding.progressBar.visibility = View.GONE
            applyFilters()
        }
    }

    private fun applyFilters() {
        val query = binding.etSearch.text?.toString()?.trim()?.lowercase() ?: ""
        val checkedChipId = binding.chipGroupFilter.checkedChipId

        val filtered = allScannedItems.filter { item ->
            item.isSelected = item.packageName in selectedPackages
            val matchesTab = when (checkedChipId) {
                R.id.chipInstalledBloat -> item.safetyLevel != SafetyLevel.USER_SCAN && item.state == AppInstallState.ACTIVE
                R.id.chipAllCurated -> item.safetyLevel != SafetyLevel.USER_SCAN
                R.id.chipRemovedOnly -> item.state == AppInstallState.UNINSTALLED || item.state == AppInstallState.DISABLED
                R.id.chipAllSystemScan -> true
                else -> item.safetyLevel != SafetyLevel.USER_SCAN && item.state == AppInstallState.ACTIVE
            }
            val matchesSearch = query.isEmpty() ||
                item.displayName.lowercase().contains(query) ||
                item.packageName.lowercase().contains(query) ||
                item.description.lowercase().contains(query)
            matchesTab && matchesSearch
        }

        adapter.submitList(filtered)
        binding.tvEmptyState.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        updateSelectedCounter()
    }

    private fun hasSafeAlternativeKeyboard(packagesBeingRemoved: Set<String>): Boolean {
        return try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.enabledInputMethodList.any { ime -> ime.packageName !in packagesBeingRemoved }
        } catch (_: Throwable) {
            false
        }
    }

    private fun confirmAndUninstallSelected() {
        if (selectedPackages.isEmpty()) {
            Toast.makeText(this, "Bạn chưa chọn ứng dụng nào để gỡ!", Toast.LENGTH_SHORT).show()
            return
        }
        if (!ensureShellReady()) return

        val targets = allScannedItems.filter { it.packageName in selectedPackages }
        if (targets.any { it.isKeyboard } && !hasSafeAlternativeKeyboard(selectedPackages)) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Cảnh báo an toàn bàn phím!")
                .setMessage("Máy CHƯA bật bàn phím thay thế nào khác (như Gboard hoặc Laban Key)!")
                .setPositiveButton("Đã hiểu", null)
                .show()
            return
        }

        val previewNames = targets.take(10).joinToString("\n") { "• ${it.displayName} (${it.packageName})" }
        val moreSuffix = if (targets.size > 10) "\n... và ${targets.size - 10} ứng dụng khác." else ""

        MaterialAlertDialogBuilder(this)
            .setTitle("Xác nhận gỡ ${targets.size} ứng dụng (User 0)")
            .setMessage("Các ứng dụng sau sẽ được gỡ khỏi User 0:\n\n$previewNames$moreSuffix")
            .setPositiveButton("Gỡ ngay") { _, _ -> executeBatchUninstall(targets) }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun executeBatchUninstall(targets: List<AppItemUi>) {
        binding.progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            var okCount = 0
            var failCount = 0
            for (item in targets) {
                if (ZuiBloatwareCatalog.isProtected(item.packageName)) continue
                val uninstallRes = executeShell("pm uninstall -k --user 0 ${item.packageName}")
                if (uninstallRes.success && uninstallRes.output.contains("Success", ignoreCase = true)) {
                    okCount++
                    selectedPackages.remove(item.packageName)
                    appendLog("[OK - Đã gỡ] ${item.displayName}")
                } else {
                    val disableRes = executeShell("pm disable-user --user 0 ${item.packageName}")
                    if (disableRes.success) {
                        okCount++
                        selectedPackages.remove(item.packageName)
                        appendLog("[OK - Đã đóng băng] ${item.displayName}")
                    } else {
                        failCount++
                        appendLog("[LỖI] ${item.packageName} -> ${uninstallRes.output}")
                    }
                }
            }
            binding.progressBar.visibility = View.GONE
            reloadPackages()
            Toast.makeText(this@MainActivity, "Thành công $okCount, lỗi $failCount", Toast.LENGTH_LONG).show()
        }
    }

    private fun confirmAndRestoreSelected() {
        if (selectedPackages.isEmpty()) {
            Toast.makeText(this, "Hãy tích chọn các ứng dụng cần khôi phục trước!", Toast.LENGTH_SHORT).show()
            return
        }
        if (!ensureShellReady()) return

        val targets = allScannedItems.filter { it.packageName in selectedPackages }
        MaterialAlertDialogBuilder(this)
            .setTitle("Khôi phục ${targets.size} ứng dụng")
            .setMessage("Ứng dụng sẽ được cài đặt và bật lại cho User 0 từ phân vùng hệ thống gốc.")
            .setPositiveButton("Khôi phục") { _, _ ->
                lifecycleScope.launch {
                    binding.progressBar.visibility = View.VISIBLE
                    var restored = 0
                    for (item in targets) {
                        val r1 = executeShell("cmd package install-existing ${item.packageName}")
                        val r2 = executeShell("pm enable ${item.packageName}")
                        if (r1.success || r2.success) {
                            restored++
                            selectedPackages.remove(item.packageName)
                            appendLog("[KHÔI PHỤC OK] ${item.displayName}")
                        }
                    }
                    binding.progressBar.visibility = View.GONE
                    reloadPackages()
                    Toast.makeText(this@MainActivity, "Đã khôi phục $restored/${targets.size} ứng dụng", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun setupOptimizeTab() {
        binding.btnOneClickOptimize.setOnClickListener {
            if (!ensureShellReady()) return@setOnClickListener
            runOptimizationCommands(
                title = "Tối Ưu Toàn Diện 1-Click",
                commands = listOf(
                    "settings put global window_animation_scale 0.5",
                    "settings put global transition_animation_scale 0.5",
                    "settings put global animator_duration_scale 0.5",
                    "settings put global send_action_app_error 0",
                    "settings put secure user_experience_enabled 0",
                    "dumpsys deviceidle whitelist +com.google.android.gms",
                    "dumpsys deviceidle whitelist +com.android.vending",
                    "pm trim-caches 999999999999999999"
                )
            )
        }

        binding.btnAnim05x.setOnClickListener { setAnimationScale("0.5", "Siêu mượt 0.5x") }
        binding.btnAnim075x.setOnClickListener { setAnimationScale("0.75", "Tự nhiên 0.75x") }
        binding.btnAnim1x.setOnClickListener { setAnimationScale("1.0", "Mặc định 1.0x") }

        binding.btnHz144.setOnClickListener {
            if (!ensureShellReady()) return@setOnClickListener
            runOptimizationCommands(
                title = "Ép tần số quét tối đa 144Hz",
                commands = listOf(
                    "settings put system peak_refresh_rate 144.0",
                    "settings put system min_refresh_rate 120.0"
                )
            )
        }

        binding.btnHz120.setOnClickListener {
            if (!ensureShellReady()) return@setOnClickListener
            runOptimizationCommands(
                title = "Cân bằng mượt 120Hz",
                commands = listOf(
                    "settings put system peak_refresh_rate 120.0",
                    "settings put system min_refresh_rate 60.0"
                )
            )
        }

        binding.btnHzAuto.setOnClickListener {
            if (!ensureShellReady()) return@setOnClickListener
            runOptimizationCommands(
                title = "Khôi phục tần số quét tự động ZUI",
                commands = listOf(
                    "settings delete system peak_refresh_rate",
                    "settings delete system min_refresh_rate"
                )
            )
        }

        binding.btnFixGmsNotifications.setOnClickListener {
            if (!ensureShellReady()) return@setOnClickListener
            runOptimizationCommands(
                title = "Giữ Google Services & Thông báo ổn định",
                commands = listOf(
                    "dumpsys deviceidle whitelist +com.google.android.gms",
                    "dumpsys deviceidle whitelist +com.android.vending",
                    "cmd appops set com.google.android.gms RUN_IN_BACKGROUND allow",
                    "cmd appops set com.google.android.gms RUN_ANY_IN_BACKGROUND allow"
                )
            )
        }

        binding.btnDexopt.setOnClickListener {
            if (!ensureShellReady()) return@setOnClickListener
            runOptimizationCommands(
                title = "Biên dịch tối ưu ART cho Launcher & SystemUI",
                commands = listOf(
                    "cmd package compile -m speed-profile com.zui.launcher",
                    "cmd package compile -m speed-profile com.android.systemui"
                )
            )
        }

        binding.btnTrimCache.setOnClickListener {
            if (!ensureShellReady()) return@setOnClickListener
            runOptimizationCommands(
                title = "Dọn dẹp bộ nhớ đệm (Cache) toàn hệ thống",
                commands = listOf("pm trim-caches 999999999999999999")
            )
        }
    }

    private fun setAnimationScale(scale: String, label: String) {
        if (!ensureShellReady()) return
        runOptimizationCommands(
            title = "Đặt tốc độ chuyển cảnh: $label",
            commands = listOf(
                "settings put global window_animation_scale $scale",
                "settings put global transition_animation_scale $scale",
                "settings put global animator_duration_scale $scale"
            )
        )
    }

    private fun runOptimizationCommands(title: String, commands: List<String>) {
        binding.progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            appendLog("=== $title ===")
            var allOk = true
            for (cmd in commands) {
                val res = executeShell(cmd)
                appendLog("$ $cmd\n  -> ${res.output}")
                if (!res.success) allOk = false
            }
            binding.progressBar.visibility = View.GONE
            val msg = if (allOk) "Đã áp dụng thành công: $title" else "Đã chạy xong (xem Nhật Ký)"
            Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
        }
    }

    private fun setupLogTab() {
        binding.btnClearLogs.setOnClickListener { binding.tvLogs.text = "" }
    }

    private fun appendLog(line: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        binding.tvLogs.append("[$time] $line\n")
        binding.scrollLogs.post { binding.scrollLogs.fullScroll(View.FOCUS_DOWN) }
    }

    companion object {
        const val ACTION_START_VOICE_ASSISTANT = "vn.xiaoxin.optimizer.action.START_VOICE_ASSISTANT"
        const val EXTRA_AUTO_LISTEN = "extra_auto_listen"
    }
}

package vn.xiaoxin.optimizer

import android.Manifest
import android.content.BroadcastReceiver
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
import android.view.inputmethod.InputMethodManager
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
import vn.xiaoxin.optimizer.shizuku.ShellResult
import vn.xiaoxin.optimizer.shizuku.ShizukuShellManager
import vn.xiaoxin.optimizer.ui.BloatAppAdapter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var shizukuManager: ShizukuShellManager
    private lateinit var adapter: BloatAppAdapter

    private val allScannedItems = mutableListOf<AppItemUi>()
    private val selectedPackages = mutableSetOf<String>()

    private var activeWirelessDialog: AlertDialog? = null

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        startNotificationPairingAndOpenSettings()
    }

    private val adbStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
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
            "Sẵn sàng (v2.0 — Không cần cài Shizuku). Bấm 'Ghép nối ADB' nếu dùng lần đầu hoặc 'Tự động kết nối'.\n"

        ContextCompat.registerReceiver(
            this,
            adbStatusReceiver,
            IntentFilter(AdbPairingService.ACTION_ADB_STATUS_CHANGED),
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

        setupHeaderAndTabs()
        setupDebloatTab()
        setupOptimizeTab()
        setupLogTab()

        refreshDeviceInfo()
        refreshConnectionBanner()
        reloadPackages()

        // Auto-reconnect built-in Wireless ADB if previously paired
        if (WirelessAdbShellEngine.hasPairedBefore(this) && !WirelessAdbShellEngine.isConnected(this)) {
            lifecycleScope.launch {
                val (ok, msg) = WirelessAdbShellEngine.tryAutoConnect(this@MainActivity)
                if (ok) {
                    appendLog("[Tự động kết nối] $msg")
                }
                refreshConnectionBanner()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshConnectionBanner()
        if (shizukuManager.hasPermission() && !shizukuManager.isServiceConnected()) {
            shizukuManager.bindServiceIfPossible()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            unregisterReceiver(adbStatusReceiver)
        } catch (_: Throwable) {
        }
        shizukuManager.unregisterListeners()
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
                    "Trạng thái: ✅ Đã kết nối Wireless ADB Trực Tiếp (Không cần Shizuku)"
                binding.tvShizukuStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
                binding.btnConnectShizuku.text = "Đã kết nối"
            }
            shizukuReady -> {
                binding.tvShizukuStatus.text =
                    "Trạng thái: ✅ Đang dùng quyền dự phòng (${shizukuManager.getPrivilegeLabel()})"
                binding.tvShizukuStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
                binding.btnConnectShizuku.text = "Đã sẵn sàng"
            }
            WirelessAdbShellEngine.hasPairedBefore(this) -> {
                binding.tvShizukuStatus.text =
                    "Wireless ADB: Đã từng ghép nối — Bấm 'Tự động kết nối' (nhớ bật Gỡ lỗi không dây)"
                binding.tvShizukuStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_blue))
                binding.btnConnectShizuku.text = "Tự động kết nối"
            }
            else -> {
                binding.tvShizukuStatus.text =
                    "Wireless ADB (Không cần Shizuku): Chưa ghép nối — Bấm 'Ghép nối ADB' bên phải"
                binding.tvShizukuStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
                binding.btnConnectShizuku.text = "Tự động kết nối"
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
                appendLog("[Kết nối Wireless ADB] $msg")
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
                binding.panelDebloat.visibility = if (pos == 0) View.VISIBLE else View.GONE
                binding.panelOptimize.visibility = if (pos == 1) View.VISIBLE else View.GONE
                binding.panelLogs.visibility = if (pos == 2) View.VISIBLE else View.GONE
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
        // 1. Primary: Built-in Wireless ADB (Zero Shizuku required!)
        if (WirelessAdbShellEngine.isConnected(this)) {
            return WirelessAdbShellEngine.runShell(this, command)
        }
        // Try auto-reconnect if previously paired
        if (WirelessAdbShellEngine.hasPairedBefore(this)) {
            val (reconnected, _) = WirelessAdbShellEngine.tryAutoConnect(this)
            if (reconnected) {
                withContext(Dispatchers.Main) { refreshConnectionBanner() }
                return WirelessAdbShellEngine.runShell(this, command)
            }
        }
        // 2. Secondary fallback: Shizuku if user happens to have it running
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
            "Hãy kết nối Wireless ADB trực tiếp trước khi chạy lệnh!",
            Toast.LENGTH_SHORT
        ).show()
        return false
    }

    // ==================== TAB 1: DEBLOATER ====================

    private fun setupDebloatTab() {
        adapter = BloatAppAdapter {
            syncSelectedSetFromVisibleItems()
            updateSelectedCounter()
        }
        binding.rvApps.layoutManager = LinearLayoutManager(this)
        binding.rvApps.adapter = adapter

        binding.btnRefreshApps.setOnClickListener {
            reloadPackages()
        }

        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                applyFilters()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        binding.chipGroupFilter.setOnCheckedStateChangeListener { _, _ ->
            applyFilters()
        }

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

        binding.btnUninstallSelected.setOnClickListener {
            confirmAndUninstallSelected()
        }

        binding.btnRestoreSelected.setOnClickListener {
            confirmAndRestoreSelected()
        }
    }

    private fun syncSelectedSetFromVisibleItems() {
        adapter.getCurrentItems().forEach { item ->
            if (item.isSelected) {
                selectedPackages.add(item.packageName)
            } else {
                selectedPackages.remove(item.packageName)
            }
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
                    val desc = if (isSys) {
                        "Ứng dụng hệ thống ZUI/Android (Chỉ gỡ nếu bạn biết rõ chức năng)."
                    } else {
                        "Ứng dụng cài thêm trên máy."
                    }
                    result.add(
                        AppItemUi(
                            packageName = pkg,
                            displayName = label,
                            description = desc,
                            safetyLevel = SafetyLevel.USER_SCAN,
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
                R.id.chipInstalledBloat -> {
                    item.safetyLevel != SafetyLevel.USER_SCAN && item.state == AppInstallState.ACTIVE
                }
                R.id.chipAllCurated -> {
                    item.safetyLevel != SafetyLevel.USER_SCAN
                }
                R.id.chipRemovedOnly -> {
                    item.state == AppInstallState.UNINSTALLED || item.state == AppInstallState.DISABLED
                }
                R.id.chipAllSystemScan -> {
                    true
                }
                else -> item.safetyLevel != SafetyLevel.USER_SCAN && item.state == AppInstallState.ACTIVE
            }

            val matchesSearch = if (query.isEmpty()) {
                true
            } else {
                item.displayName.lowercase().contains(query) ||
                    item.packageName.lowercase().contains(query) ||
                    item.description.lowercase().contains(query)
            }

            matchesTab && matchesSearch
        }

        adapter.submitList(filtered)
        binding.tvEmptyState.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        updateSelectedCounter()
    }

    private fun hasSafeAlternativeKeyboard(packagesBeingRemoved: Set<String>): Boolean {
        return try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            val enabledImes = imm.enabledInputMethodList
            enabledImes.any { ime -> ime.packageName !in packagesBeingRemoved }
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
        val removingKeyboard = targets.any { it.isKeyboard }
        if (removingKeyboard && !hasSafeAlternativeKeyboard(selectedPackages)) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Cảnh báo an toàn bàn phím!")
                .setMessage(
                    "Bạn đang chọn gỡ bàn phím mặc định (Sogou / Baidu) nhưng máy CHƯA bật bàn phím thay thế nào khác (như Gboard hoặc Laban Key)!\n\n" +
                        "Hãy cài và kích hoạt Gboard/Laban Key trong Cài đặt trước để tránh mất bàn phím nhập liệu."
                )
                .setPositiveButton("Đã hiểu", null)
                .show()
            return
        }

        val previewNames = targets.take(10).joinToString("\n") { "• ${it.displayName} (${it.packageName})" }
        val moreSuffix = if (targets.size > 10) "\n... và ${targets.size - 10} ứng dụng khác." else ""

        MaterialAlertDialogBuilder(this)
            .setTitle("Xác nhận gỡ ${targets.size} ứng dụng (User 0)")
            .setMessage(
                "Các ứng dụng sau sẽ được gỡ trực tiếp qua Wireless ADB nội bộ (không cần Shizuku, an toàn cho OTA và có thể Khôi phục bất kỳ lúc nào):\n\n" +
                    "$previewNames$moreSuffix"
            )
            .setPositiveButton("Gỡ ngay") { _, _ ->
                executeBatchUninstall(targets)
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun executeBatchUninstall(targets: List<AppItemUi>) {
        binding.progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            appendLog("=== BẮT ĐẦU GỠ ${targets.size} ỨNG DỤNG ===")
            var okCount = 0
            var failCount = 0

            for (item in targets) {
                if (ZuiBloatwareCatalog.isProtected(item.packageName)) {
                    appendLog("[BẢO VỆ] Bỏ qua gói hệ thống quan trọng: ${item.packageName}")
                    continue
                }

                val uninstallRes = executeShell("pm uninstall -k --user 0 ${item.packageName}")
                if (uninstallRes.success && uninstallRes.output.contains("Success", ignoreCase = true)) {
                    okCount++
                    selectedPackages.remove(item.packageName)
                    appendLog("[OK - Đã gỡ] ${item.displayName} (${item.packageName})")
                } else {
                    val disableRes = executeShell("pm disable-user --user 0 ${item.packageName}")
                    if (disableRes.success) {
                        okCount++
                        selectedPackages.remove(item.packageName)
                        appendLog("[OK - Đã đóng băng] ${item.displayName} (${item.packageName})")
                    } else {
                        failCount++
                        appendLog("[LỖI] ${item.packageName} -> ${uninstallRes.output}")
                    }
                }
            }

            appendLog("=== HOÀN TẤT: Thành công $okCount | Thất bại $failCount ===")
            binding.progressBar.visibility = View.GONE
            reloadPackages()

            Toast.makeText(
                this@MainActivity,
                "Đã xử lý xong: Thành công $okCount, lỗi $failCount",
                Toast.LENGTH_LONG
            ).show()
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
                    appendLog("=== KHÔI PHỤC ${targets.size} ỨNG DỤNG ===")
                    var restored = 0
                    for (item in targets) {
                        val r1 = executeShell("cmd package install-existing ${item.packageName}")
                        val r2 = executeShell("pm enable ${item.packageName}")
                        if (r1.success || r2.success) {
                            restored++
                            selectedPackages.remove(item.packageName)
                            appendLog("[KHÔI PHỤC OK] ${item.displayName} (${item.packageName})")
                        } else {
                            appendLog("[LỖI KHÔI PHỤC] ${item.packageName}: ${r1.output}")
                        }
                    }
                    binding.progressBar.visibility = View.GONE
                    reloadPackages()
                    Toast.makeText(
                        this@MainActivity,
                        "Đã khôi phục $restored/${targets.size} ứng dụng",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    // ==================== TAB 2: SYSTEM OPTIMIZER ====================

    private fun setupOptimizeTab() {
        binding.btnOneClickOptimize.setOnClickListener {
            if (!ensureShellReady()) return@setOnClickListener
            runOptimizationCommands(
                title = "Tối Ưu Toàn Diện 1-Click cho Xiaoxin Pad Pro 12.7 (2025)",
                commands = listOf(
                    "settings put global window_animation_scale 0.5",
                    "settings put global transition_animation_scale 0.5",
                    "settings put global animator_duration_scale 0.5",
                    "settings put global send_action_app_error 0",
                    "settings put secure upload_apk_enable 0",
                    "settings put secure user_experience_enabled 0",
                    "dumpsys deviceidle whitelist +com.google.android.gms",
                    "dumpsys deviceidle whitelist +com.android.vending",
                    "pm trim-caches 999999999999999999"
                )
            )
        }

        binding.btnAnim05x.setOnClickListener {
            setAnimationScale("0.5", "Siêu mượt 0.5x")
        }
        binding.btnAnim075x.setOnClickListener {
            setAnimationScale("0.75", "Tự nhiên 0.75x")
        }
        binding.btnAnim1x.setOnClickListener {
            setAnimationScale("1.0", "Mặc định 1.0x")
        }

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
                title = "Giữ Google Services & Thông báo ổn định trên ROM nội địa",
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
            MaterialAlertDialogBuilder(this)
                .setTitle("Biên dịch tối ưu App (ART Speed-Profile)")
                .setMessage(
                    "Quá trình tối ưu hóa mã thực thi cho toàn bộ ứng dụng trên chip Dimensity 8300 có thể mất từ 30 giây đến 2 phút. Vui lòng giữ màn hình sáng trong lúc chạy."
                )
                .setPositiveButton("Bắt đầu") { _, _ ->
                    runOptimizationCommands(
                        title = "Biên dịch tối ưu ART (speed-profile)",
                        commands = listOf(
                            "cmd package compile -m speed-profile -a"
                        )
                    )
                }
                .setNegativeButton("Hủy", null)
                .show()
        }

        binding.btnTrimCache.setOnClickListener {
            if (!ensureShellReady()) return@setOnClickListener
            runOptimizationCommands(
                title = "Dọn dẹp bộ nhớ đệm (Cache) toàn hệ thống",
                commands = listOf(
                    "pm trim-caches 999999999999999999"
                )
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
                if (!res.success) {
                    allOk = false
                }
            }
            binding.progressBar.visibility = View.GONE
            val msg = if (allOk) {
                "Đã áp dụng thành công: $title"
            } else {
                "Đã chạy xong (một số lệnh có cảnh báo, xem tab Nhật Ký)"
            }
            Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
        }
    }

    // ==================== TAB 3: CONSOLE LOG ====================

    private fun setupLogTab() {
        binding.btnClearLogs.setOnClickListener {
            binding.tvLogs.text = ""
        }
    }

    private fun appendLog(line: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        binding.tvLogs.append("[$time] $line\n")
        binding.scrollLogs.post {
            binding.scrollLogs.fullScroll(View.FOCUS_DOWN)
        }
    }
}

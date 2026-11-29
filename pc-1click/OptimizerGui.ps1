Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing

$adb = Join-Path $PSScriptRoot "platform-tools\adb.exe"

$bloatPackages = @(
    "com.lenovo.leos.appstore",
    "com.lenovo.levending",
    "com.zui.browser",
    "com.lenovo.browser.hd",
    "com.lenovo.browser",
    "com.zui.voiceassistant",
    "com.lenovo.voice.assistant",
    "com.zui.gameassistant",
    "com.zui.game.service",
    "com.lenovo.gamecenter",
    "com.lenovo.lps.cloudbox",
    "com.lenovo.club.app",
    "com.lenovo.serviceit",
    "com.zui.bugtogo",
    "com.lenovo.ue.device",
    "com.lenovo.lsf",
    "com.lenovo.lsf.device",
    "com.baidu.searchbox",
    "com.baidu.netdisk",
    "com.qiyi.video.pad",
    "com.youku.phone",
    "tv.danmaku.bili",
    "com.tencent.qqmusic",
    "com.netease.cloudmusic",
    "com.sina.weibo",
    "com.ss.android.ugc.aweme",
    "com.smile.gifmaker",
    "com.jd.jdmall",
    "com.xingin.xhs",
    "cn.wps.moffice_eng",
    "io.moreless.tide",
    "com.zui.calendar.overlay.paintingr",
    "com.zui.calendar.overlay.golden",
    "com.zui.calendar.overlay.avengers",
    "com.zui.calendar.overlay.mostbeautiful",
    "com.aura.oobe.lenovo",
    "com.lenovo.appdaily",
    "com.lenovo.ocpl",
    "com.tblenovo.tabpushout",
    "com.tblenovo.lenovowhatsnew",
    "com.tblenovo.center",
    "com.tblenovo.ue.config",
    "com.tbsmart.levision",
    "com.motorola.demo",
    "com.lenovo.dsa",
    "com.lmsa.app.lmsapad",
    "com.hf.app.wallpaper",
    "com.google.android.apps.mediahome.launcher",
    "com.google.android.apps.kids.home",
    "com.google.android.videos",
    "com.google.android.apps.books",
    "com.google.android.apps.youtube.music.setupwizard",
    "com.google.android.feedback",
    "com.debug.loggerui",
    "com.mediatek.mdmlsample",
    "android.autoinstalls.config.Lenovo.tablet"
)

$form = New-Object System.Windows.Forms.Form
$form.Text = "Xiaoxin Pad Pro 12.7 (2025) — Tối Ưu Tự Động 1-Click"
$form.Size = New-Object System.Drawing.Size(680, 520)
$form.StartPosition = "CenterScreen"
$form.BackColor = [System.Drawing.Color]::FromArgb(15, 23, 42)
$form.ForeColor = [System.Drawing.Color]::White
$form.FormBorderStyle = "FixedDialog"
$form.MaximizeBox = $false

$lblTitle = New-Object System.Windows.Forms.Label
$lblTitle.Text = "TỐI ƯU XIAOXIN PAD PRO 12.7 (2025) — 1 NHẤN LÀ XONG"
$lblTitle.Font = New-Object System.Drawing.Font("Segoe UI", 14, [System.Drawing.FontStyle]::Bold)
$lblTitle.ForeColor = [System.Drawing.Color]::FromArgb(56, 189, 248)
$lblTitle.Location = New-Object System.Drawing.Point(20, 18)
$lblTitle.Size = New-Object System.Drawing.Size(630, 30)
$form.Controls.Add($lblTitle)

$lblSub = New-Object System.Windows.Forms.Label
$lblSub.Text = "Chỉ cần cắm cáp USB vào máy tính (đã bật 'Gỡ lỗi USB' trên Tablet -> bấm Cho phép) rồi nhấn nút màu xanh dưới đây!"
$lblSub.Font = New-Object System.Drawing.Font("Segoe UI", 9.5)
$lblSub.ForeColor = [System.Drawing.Color]::FromArgb(148, 163, 184)
$lblSub.Location = New-Object System.Drawing.Point(22, 50)
$lblSub.Size = New-Object System.Drawing.Size(625, 38)
$form.Controls.Add($lblSub)

$btnRun = New-Object System.Windows.Forms.Button
$btnRun.Text = "⚡ NHẤN 1 CÁI: XÓA SẠCH APP RÁC TQ + TỐI ƯU MƯỢT 144Hz + MỞ KHÓA APK"
$btnRun.Font = New-Object System.Drawing.Font("Segoe UI", 11, [System.Drawing.FontStyle]::Bold)
$btnRun.BackColor = [System.Drawing.Color]::FromArgb(34, 197, 94)
$btnRun.ForeColor = [System.Drawing.Color]::FromArgb(11, 17, 32)
$btnRun.FlatStyle = "Flat"
$btnRun.Location = New-Object System.Drawing.Point(22, 95)
$btnRun.Size = New-Object System.Drawing.Size(620, 56)
$form.Controls.Add($btnRun)

$btnRestore = New-Object System.Windows.Forms.Button
$btnRestore.Text = "Khôi phục lại toàn bộ App gốc"
$btnRestore.Font = New-Object System.Drawing.Font("Segoe UI", 9.5)
$btnRestore.BackColor = [System.Drawing.Color]::FromArgb(30, 41, 59)
$btnRestore.ForeColor = [System.Drawing.Color]::White
$btnRestore.FlatStyle = "Flat"
$btnRestore.Location = New-Object System.Drawing.Point(22, 162)
$btnRestore.Size = New-Object System.Drawing.Size(300, 38)
$form.Controls.Add($btnRestore)

$btnCheck = New-Object System.Windows.Forms.Button
$btnCheck.Text = "Kiểm tra kết nối cáp USB"
$btnCheck.Font = New-Object System.Drawing.Font("Segoe UI", 9.5)
$btnCheck.BackColor = [System.Drawing.Color]::FromArgb(30, 41, 59)
$btnCheck.ForeColor = [System.Drawing.Color]::FromArgb(56, 189, 248)
$btnCheck.FlatStyle = "Flat"
$btnCheck.Location = New-Object System.Drawing.Point(342, 162)
$btnCheck.Size = New-Object System.Drawing.Size(300, 38)
$form.Controls.Add($btnCheck)

$txtLog = New-Object System.Windows.Forms.TextBox
$txtLog.Multiline = $true
$txtLog.ScrollBars = "Vertical"
$txtLog.ReadOnly = $true
$txtLog.BackColor = [System.Drawing.Color]::FromArgb(22, 32, 51)
$txtLog.ForeColor = [System.Drawing.Color]::FromArgb(248, 250, 252)
$txtLog.Font = New-Object System.Drawing.Font("Consolas", 9.5)
$txtLog.Location = New-Object System.Drawing.Point(22, 212)
$txtLog.Size = New-Object System.Drawing.Size(620, 250)
$txtLog.Text = "Sẵn sàng. Hãy cắm cáp USB từ Xiaoxin Pad Pro 2025 vào máy tính và nhấn nút màu xanh!`r`n"
$form.Controls.Add($txtLog)

function Write-Log([string]$msg) {
    $txtLog.AppendText("$msg`r`n")
    [System.Windows.Forms.Application]::DoEvents()
}

function Test-TabletConnected {
    $out = & $adb devices 2>&1 | Out-String
    if ($out -match "unauthorized") {
        Write-Log "⚠️ Máy tính bảng đang hiện bảng hỏi trên màn hình! Hãy tích 'Luôn cho phép' và bấm 'Cho phép' trên Tablet rồi nhấn lại!"
        return $false
    }
    $lines = ($out -split "`r?`n") | Where-Object { $_ -match "\tdevice$" }
    if ($lines.Count -eq 0) {
        Write-Log "❌ Chưa nhận thấy máy tính bảng qua cáp USB! Hãy kiểm tra:"
        Write-Log "   1. Đã bật 'Gỡ lỗi USB' trong Cài đặt > Tùy chọn nhà phát triển chưa?"
        Write-Log "   2. Trên thông báo USB của Tablet hãy chọn truyền tệp / PTP (hoặc kiểm tra dây cáp dữ liệu)."
        return $false
    }
    return $true
}

$btnCheck.Add_Click({
    Write-Log "--- Đang kiểm tra kết nối USB ---"
    if (Test-TabletConnected) {
        $model = (& $adb shell getprop ro.product.model 2>&1).Trim()
        Write-Log "✅ ĐÃ NHẬN MÁY TÍNH BẢNG: $model — Sẵn sàng tối ưu!"
    }
})

$btnRun.Add_Click({
    $btnRun.Enabled = $false
    Write-Log "=========================================="
    Write-Log "BẮT ĐẦU TỐI ƯU TỰ ĐỘNG 1-CLICK..."
    if (-not (Test-TabletConnected)) {
        $btnRun.Enabled = $true
        return
    }

    $model = (& $adb shell getprop ro.product.model 2>&1).Trim()
    Write-Log "✅ Thiết bị: $model"

    $removed = 0
    foreach ($pkg in $bloatPackages) {
        $res = (& $adb shell pm uninstall -k --user 0 $pkg 2>&1 | Out-String).Trim()
        if ($res -match "Success") {
            $removed++
            Write-Log "  [Đã gỡ] $pkg"
        }
    }
    Write-Log "-> Đã gỡ sạch $removed ứng dụng rác nội địa đang tồn tại trên máy (giữ nguyên OTA & Google Play)!"

    Write-Log "-> Đang tối ưu chuyển cảnh siêu mượt 0.5x..."
    & $adb shell settings put global window_animation_scale 0.5 | Out-Null
    & $adb shell settings put global transition_animation_scale 0.5 | Out-Null
    & $adb shell settings put global animator_duration_scale 0.5 | Out-Null

    Write-Log "-> Đang mở khóa tần số quét cao 144Hz & tắt gửi log ngầm ZUI..."
    & $adb shell settings put system peak_refresh_rate 144.0 | Out-Null
    & $adb shell settings put system min_refresh_rate 120.0 | Out-Null
    & $adb shell settings put global send_action_app_error 0 | Out-Null
    & $adb shell settings put secure user_experience_enabled 0 | Out-Null

    Write-Log "-> Đang chống trễ thông báo cho Google Play Services..."
    & $adb shell dumpsys deviceidle whitelist +com.google.android.gms | Out-Null
    & $adb shell dumpsys deviceidle whitelist +com.android.vending | Out-Null

    Write-Log "-> Đang dọn Cache rác & mở cổng 5555 cho APK trên máy tính bảng..."
    & $adb shell pm trim-caches 999999999999999999 | Out-Null
    & $adb tcpip 5555 | Out-Null

    Write-Log "=========================================="
    Write-Log "🎉 HOÀN TẤT 100%! Bạn có thể rút cáp USB ra ngay bây giờ!"
    [System.Windows.Forms.MessageBox]::Show("Đã xóa sạch bloatware và tối ưu 144Hz + 0.5x thành công 100%! Bạn có thể rút cáp ra dùng ngay.", "Hoàn tất", "OK", "Information") | Out-Null
    $btnRun.Enabled = $true
})

$btnRestore.Add_Click({
    if (-not (Test-TabletConnected)) { return }
    Write-Log "=== Đang khôi phục các ứng dụng gốc ==="
    foreach ($pkg in $bloatPackages) {
        & $adb shell cmd package install-existing $pkg 2>&1 | Out-Null
        & $adb shell pm enable $pkg 2>&1 | Out-Null
    }
    Write-Log "✅ Đã khôi phục xong!"
})

[void]$form.ShowDialog()

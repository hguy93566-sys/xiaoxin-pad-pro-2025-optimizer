package vn.xiaoxin.optimizer.data

enum class SafetyLevel {
    RECOMMENDED,
    CAUTION,
    USER_SCAN
}

enum class AppInstallState {
    ACTIVE,
    DISABLED,
    UNINSTALLED
}

data class BloatwareEntry(
    val packageName: String,
    val titleVi: String,
    val descriptionVi: String,
    val safetyLevel: SafetyLevel,
    val isKeyboard: Boolean = false
)

data class AppItemUi(
    val packageName: String,
    val displayName: String,
    val description: String,
    val safetyLevel: SafetyLevel,
    val state: AppInstallState,
    val isKeyboard: Boolean = false,
    var isSelected: Boolean = false
)

object ZuiBloatwareCatalog {

    /**
     * Danh sách các ứng dụng hệ thống quan trọng TUYỆT ĐỐI KHÔNG BAO GIỜ XÓA
     * để bảo vệ ZUI 16, cập nhật OTA, Google Play, Bút cảm ứng Lenovo Pencil, PC Mode, Chia đôi màn hình.
     */
    val PROTECTED_EXACT_PACKAGES = setOf(
        "android",
        "com.android.systemui",
        "com.android.settings",
        "com.android.phone",
        "com.android.providers.settings",
        "com.android.providers.downloads",
        "com.android.providers.media",
        "com.android.vending",
        "com.google.android.gms",
        "com.google.android.gsf",
        "com.zui.launcher",
        "com.zui.desktoplauncher",
        "com.zui.setting",
        "com.zui.ota",
        "com.lenovo.ota",
        "com.lenovo.penservice",
        "com.lenovo.screensplit",
        "com.dolby.daxservice",
        "com.dolby.dolbyvisionservice",
        "com.zui.safecenter",
        "com.zui.homesettings",
        "com.zui.wallpapersetting",
        "com.zui.freeform",
        "com.zui.continuity",
        "com.lenovo.smartengine",
        "com.zui.xlog",
        "moe.shizuku.privileged.api",
        "rikka.shizuku.privileged.api",
        "vn.xiaoxin.optimizer",
        "vn.xiaoxin.optimizer.debug"
    )

    val PROTECTED_PREFIXES = listOf(
        "com.android.cts",
        "com.android.networkstack",
        "com.android.wifi",
        "com.android.bluetooth",
        "com.android.permissioncontroller",
        "com.google.android.modulemetadata",
        "com.google.android.ext.",
        "com.zui.pen",
        "com.lenovo.pen",
        "com.lenovo.stylus",
        "com.mediatek." // Bảo vệ driver phần cứng Dimensity 8300 trên Xiaoxin Pad Pro 2025
    )

    fun isProtected(packageName: String): Boolean {
        val pkg = packageName.lowercase()
        if (pkg in PROTECTED_EXACT_PACKAGES) return true
        return PROTECTED_PREFIXES.any { pkg.startsWith(it.lowercase()) }
    }

    /**
     * Danh sách bloatware chuẩn cho Lenovo Xiaoxin Pad Pro 12.7 (2025) - ZUI 16 CN ROM.
     * Vẫn giữ nguyên OTA (com.zui.ota) và Google Play Services.
     */
    val CURATED_LIST: List<BloatwareEntry> = listOf(
        // --- GÓI RÁC TRÊN ROM QUỐC TẾ (TB373FU - Android 16 / ZUI 17.5 ROW) ---
        BloatwareEntry(
            "com.aura.oobe.lenovo",
            "Aura / IronSource AppCloud (Tự tải app quảng cáo)",
            "Gói quảng cáo ngầm khét tiếng trên ROM Quốc tế Lenovo chuyên gợi ý & tự cài game rác. Khuyên xóa ngay!",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.lenovo.appdaily",
            "Lenovo App Daily (Quảng cáo ứng dụng)",
            "Đề xuất ứng dụng quảng cáo chạy nền trên ROM Quốc tế TB373FU.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.lenovo.ocpl",
            "Lenovo One-Click Partner Preloads",
            "Trình cài đặt ứng dụng đối tác quảng cáo cài sẵn.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.tblenovo.tabpushout",
            "Lenovo Tab Push Marketing",
            "Dịch vụ đẩy thông báo tiếp thị & quảng cáo trên máy tính bảng Lenovo.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.tblenovo.lenovowhatsnew",
            "Lenovo What's New",
            "Thông báo quảng bá tính năng & dịch vụ của Lenovo.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.tblenovo.center",
            "Lenovo Tab Center / Vantage Promo",
            "Trung tâm giới thiệu dịch vụ & quảng bá phụ kiện Lenovo.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.tblenovo.ue.config",
            "Lenovo User Experience Telemetry (ROW)",
            "Thu thập dữ liệu thói quen sử dụng ngầm trên bản Quốc tế.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.tbsmart.levision",
            "Lenovo LeVision",
            "Dịch vụ màn hình chờ & video quảng bá không cần thiết.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.motorola.demo",
            "Chế độ Trưng bày Cửa hàng (Retail Demo)",
            "Ứng dụng demo trưng bày ngoài siêu thị, hoàn toàn dư thừa.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.lenovo.dsa",
            "Lenovo Digital Services Assistant",
            "Trợ lý dịch vụ hỗ trợ chạy ngầm của Lenovo.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.lmsa.app.lmsapad",
            "Lenovo Rescue & Smart Assistant Stub",
            "Ứng dụng cầu nối công cụ cứu hộ PC (không cần nếu không dùng phần mềm LMSA).",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.hf.app.wallpaper",
            "Ứng dụng Hình nền bên thứ ba cài sẵn",
            "App hình nền khuyến mãi đi kèm theo ROM.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.google.android.apps.mediahome.launcher",
            "Google Entertainment Space (Trang vuốt trái nặng máy)",
            "Trang tổng hợp phim/game quảng cáo khi vuốt sang trái màn hình chính gây khựng Launcher. Gỡ giúp vuốt màn hình chính mượt hơn hẳn!",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.google.android.apps.kids.home",
            "Google Kids Space (Không gian trẻ em)",
            "Chế độ trẻ em chạy ngầm tốn tài nguyên nếu bạn không dùng cho bé.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.google.android.videos",
            "Google TV (Phim dịch vụ thuê/mua)",
            "Ứng dụng thuê phim Google TV cài sẵn.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.google.android.apps.books",
            "Google Play Sách",
            "Ứng dụng đọc sách Google Play Books cài sẵn.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.debug.loggerui",
            "MediaTek Debug Logger UI",
            "Công cụ ghi nhật ký gỡ lỗi phần cứng chạy ngầm.",
            SafetyLevel.RECOMMENDED
        ),

        // --- KHUYÊN XÓA AN TOÀN (ROM Nội Địa CN) ---
        BloatwareEntry(
            "com.lenovo.leos.appstore",
            "Lenovo App Store (LeStore TQ)",
            "Chợ ứng dụng nội địa Trung Quốc, thường xuyên đẩy thông báo rác và tự cập nhật app TQ. Xóa an toàn khi đã dùng Google Play.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.lenovo.levending",
            "Lenovo Vending / Dịch vụ chợ TQ",
            "Dịch vụ nền đi kèm kho ứng dụng nội địa Lenovo.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.zui.browser",
            "Trình duyệt ZUI mặc định",
            "Trình duyệt nội địa chứa nhiều trang tin tức tiếng Trung và gợi ý quảng cáo. Nên dùng Chrome/Brave/Edge thay thế.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.lenovo.browser.hd",
            "Lenovo HD Browser (Bản Tablet TQ)",
            "Trình duyệt Lenovo HD cài sẵn trên dòng Pad nội địa.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.lenovo.browser",
            "Lenovo Browser",
            "Trình duyệt Lenovo mặc định bản nội địa.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.zui.voiceassistant",
            "Trợ lý ảo tiếng Trung ZUI (Xiaole / Tianxi)",
            "Trợ lý giọng nói nội địa chỉ hỗ trợ tiếng Trung, hay chạy ngầm tốn RAM.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.lenovo.voice.assistant",
            "Lenovo Voice Assistant TQ",
            "Gói nhận diện giọng nói nội địa Trung Quốc.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.zui.gameassistant",
            "ZUI Game Assistant (Trợ lý Game nội địa)",
            "Thanh công cụ game nội địa nhiều dịch vụ TQ chạy ngầm (Xóa nếu bạn không dùng overlay game của ZUI).",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.zui.game.service",
            "Dịch vụ nền ZUI Game Center",
            "Tiến trình chạy ngầm của trung tâm trò chơi nội địa.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.lenovo.gamecenter",
            "Lenovo Game Center TQ",
            "Kho game nội địa Trung Quốc cài sẵn.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.lenovo.lps.cloudbox",
            "Lenovo Cloud (Đám mây nội địa)",
            "Đồng bộ đám mây máy chủ Trung Quốc của Lenovo, không cần thiết khi dùng Google Drive.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.lenovo.club.app",
            "Lenovo Club (Diễn đàn TQ)",
            "Ứng dụng cộng đồng người dùng Lenovo nội địa tiếng Trung.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.lenovo.serviceit",
            "Lenovo Care / CSKH nội địa",
            "Ứng dụng bảo hành & hỗ trợ khách hàng nội địa Trung Quốc.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.zui.bugtogo",
            "ZUI Bug2Go (Thu thập log lỗi)",
            "Dịch vụ thu thập nhật ký lỗi hệ thống gửi về máy chủ Lenovo.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.lenovo.ue.device",
            "Lenovo User Experience Telemetry",
            "Dịch vụ theo dõi thói quen sử dụng và gửi thống kê ngầm.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.lenovo.lsf",
            "Lenovo Service Framework (Quảng cáo/Push TQ)",
            "Khung dịch vụ tài khoản & thông báo đẩy nội địa Lenovo.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.lenovo.lsf.device",
            "Lenovo Push Device Service",
            "Dịch vụ thiết bị phụ trợ của Lenovo Push nội địa.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.baidu.searchbox",
            "Baidu Search",
            "Ứng dụng tìm kiếm Baidu tiếng Trung cài sẵn.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.baidu.netdisk",
            "Baidu Netdisk (Cloud TQ)",
            "Ứng dụng lưu trữ đám mây Baidu cài sẵn.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.qiyi.video.pad",
            "iQiyi HD (Xem phim nội địa TQ)",
            "Ứng dụng xem video tiếng Trung cài sẵn trên Xiaoxin Pad.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.youku.phone",
            "Youku Video",
            "Ứng dụng xem video nội địa Trung Quốc.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "tv.danmaku.bili",
            "Bilibili bản nội địa",
            "Ứng dụng video Bilibili cài sẵn.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.tencent.qqmusic",
            "QQ Music",
            "Ứng dụng nghe nhạc nội địa Trung Quốc.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.netease.cloudmusic",
            "NetEase Cloud Music",
            "Ứng dụng nghe nhạc nội địa cài sẵn.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.sina.weibo",
            "Sina Weibo",
            "Mạng xã hội Weibo cài sẵn trên ROM nội địa.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.ss.android.ugc.aweme",
            "Douyin (TikTok nội địa TQ)",
            "Ứng dụng Douyin cài sẵn.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.smile.gifmaker",
            "Kuaishou",
            "Ứng dụng video ngắn nội địa Trung Quốc.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.jd.jdmall",
            "JD Mall (Mua sắm nội địa)",
            "Ứng dụng thương mại điện tử JingDong TQ.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.xingin.xhs",
            "Xiaohongshu (Tiểu Hồng Thư)",
            "Mạng xã hội nội địa Trung Quốc cài sẵn.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "cn.wps.moffice_eng",
            "WPS Office nội địa cài sẵn",
            "Bản WPS cài sẵn nhiều quảng cáo tiếng Trung (Có thể cài bản quốc tế trên Google Play hoặc Office thay thế).",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "io.moreless.tide",
            "Tide (Ứng dụng thư giãn cài sẵn)",
            "Ứng dụng bên thứ ba cài sẵn trên ZUI.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.zui.calendar.overlay.paintingr",
            "Theme Lịch ZUI (Painting)",
            "Gói giao diện thừa của lịch nội địa ZUI.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.zui.calendar.overlay.golden",
            "Theme Lịch ZUI (Golden)",
            "Gói giao diện thừa của lịch nội địa ZUI.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.zui.calendar.overlay.avengers",
            "Theme Lịch ZUI (Avengers)",
            "Gói giao diện thừa của lịch nội địa ZUI.",
            SafetyLevel.RECOMMENDED
        ),
        BloatwareEntry(
            "com.zui.calendar.overlay.mostbeautiful",
            "Theme Lịch ZUI (MostBeautiful)",
            "Gói giao diện thừa của lịch nội địa ZUI.",
            SafetyLevel.RECOMMENDED
        ),

        // --- CẦN CÀI APP THAY THẾ TRƯỚC KHI XÓA (CAUTION) ---
        BloatwareEntry(
            "com.sohu.inputmethod.sogou.zui",
            "Bàn phím Sogou ZUI (Tiếng Trung)",
            "CHÚ Ý: Hãy cài và bật Gboard hoặc Laban Key làm mặc định TRƯỚC khi gỡ bàn phím này!",
            SafetyLevel.CAUTION,
            isKeyboard = true
        ),
        BloatwareEntry(
            "com.sohu.inputmethod.sogou",
            "Bàn phím Sogou (Tiếng Trung)",
            "CHÚ Ý: Hãy cài và bật Gboard hoặc Laban Key làm mặc định TRƯỚC khi gỡ bàn phím này!",
            SafetyLevel.CAUTION,
            isKeyboard = true
        ),
        BloatwareEntry(
            "com.baidu.input_lenovo",
            "Bàn phím Baidu Lenovo (Tiếng Trung)",
            "CHÚ Ý: Hãy cài và bật Gboard hoặc Laban Key làm mặc định TRƯỚC khi gỡ bàn phím này!",
            SafetyLevel.CAUTION,
            isKeyboard = true
        ),
        BloatwareEntry(
            "com.zui.weather",
            "Thời tiết ZUI (Dữ liệu TQ)",
            "Ứng dụng & widget thời tiết mặc định của ZUI. Có thể gỡ nếu dùng thời tiết của Google.",
            SafetyLevel.CAUTION
        ),
        BloatwareEntry(
            "com.zui.calendar",
            "Lịch ZUI (Âm lịch/Lễ Trung Quốc)",
            "Ứng dụng lịch mặc định hiển thị ngày lễ TQ. Gỡ an toàn nếu bạn dùng Google Calendar.",
            SafetyLevel.CAUTION
        ),
        BloatwareEntry(
            "com.zui.calculator",
            "Máy tính ZUI",
            "Ứng dụng máy tính mặc định. Gỡ nếu bạn đã cài Google Calculator.",
            SafetyLevel.CAUTION
        ),
        BloatwareEntry(
            "com.zui.eBook",
            "Đọc sách ZUI eBook",
            "Trình đọc sách tiếng Trung tích hợp sẵn.",
            SafetyLevel.CAUTION
        ),
        BloatwareEntry(
            "com.zui.reader",
            "ZUI Reader",
            "Ứng dụng đọc tài liệu/sách nội địa.",
            SafetyLevel.CAUTION
        ),
        BloatwareEntry(
            "com.lenovo.menu_assistant",
            "Lenovo Menu Assistant",
            "Trợ lý menu nổi phụ trợ trên ZUI.",
            SafetyLevel.CAUTION
        ),
        BloatwareEntry(
            "com.lenovo.usercenter",
            "Tài khoản Lenovo User Center",
            "Chỉ gỡ nếu bạn KHÔNG đăng nhập tài khoản Lenovo Cloud/bút/bàn phím đồng bộ.",
            SafetyLevel.CAUTION
        )
    )

    val CURATED_BY_PKG: Map<String, BloatwareEntry> = CURATED_LIST.associateBy { it.packageName }
}

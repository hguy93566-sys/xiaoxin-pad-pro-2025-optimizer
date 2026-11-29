package vn.xiaoxin.optimizer.shizuku

import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import vn.xiaoxin.optimizer.BuildConfig

class ShizukuShellManager(
    private val onStatusChanged: () -> Unit
) {
    @Volatile
    private var shellService: IShellService? = null

    @Volatile
    private var pendingBindDeferred: CompletableDeferred<IShellService?>? = null

    private val userServiceArgs = Shizuku.UserServiceArgs(
        ComponentName(BuildConfig.APPLICATION_ID, ShellUserService::class.java.name)
    )
        .daemon(false)
        .processNameSuffix("xiaoxin_shell")
        .debuggable(BuildConfig.DEBUG)
        .version(BuildConfig.VERSION_CODE)

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder != null && binder.pingBinder()) {
                val service = IShellService.Stub.asInterface(binder)
                shellService = service
                pendingBindDeferred?.complete(service)
            } else {
                shellService = null
                pendingBindDeferred?.complete(null)
            }
            onStatusChanged()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            shellService = null
            onStatusChanged()
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        onStatusChanged()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        shellService = null
        onStatusChanged()
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { _, grantResult ->
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                bindServiceIfPossible()
            }
            onStatusChanged()
        }

    fun registerListeners() {
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(permissionResultListener)
    }

    fun unregisterListeners() {
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        Shizuku.removeRequestPermissionResultListener(permissionResultListener)
        try {
            Shizuku.unbindUserService(userServiceArgs, serviceConnection, true)
        } catch (_: Throwable) {
        }
    }

    fun isBinderAlive(): Boolean {
        return try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
    }

    fun hasPermission(): Boolean {
        if (!isBinderAlive()) return false
        return try {
            !Shizuku.isPreV11() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    fun isServiceConnected(): Boolean = shellService != null

    fun getPrivilegeLabel(): String {
        if (!isBinderAlive()) return "Chưa chạy Shizuku"
        if (!hasPermission()) return "Chưa cấp quyền cho App"
        return try {
            val uid = Shizuku.getUid()
            val mode = when (uid) {
                0 -> "ROOT (UID 0)"
                2000 -> "ADB / Wireless Debugging (UID 2000)"
                else -> "UID $uid"
            }
            if (shellService != null) "Đã kết nối: $mode" else "Đã cấp quyền ($mode) - Đang gắn kết..."
        } catch (_: Throwable) {
            "Đang kiểm tra..."
        }
    }

    fun requestPermissionOrBind(requestCode: Int = 1001) {
        if (!isBinderAlive()) return
        if (Shizuku.isPreV11()) return
        if (hasPermission()) {
            bindServiceIfPossible()
        } else {
            Shizuku.requestPermission(requestCode)
        }
    }

    fun bindServiceIfPossible() {
        if (!hasPermission()) return
        if (shellService != null) return
        try {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
        } catch (_: Throwable) {
        }
    }

    suspend fun runShell(command: String): ShellResult = withContext(Dispatchers.IO) {
        if (!isBinderAlive()) {
            return@withContext ShellResult(false, "Shizuku chưa chạy. Hãy mở app Shizuku và bật Wireless Debugging.")
        }
        if (!hasPermission()) {
            return@withContext ShellResult(false, "Chưa cấp quyền Shizuku cho ứng dụng này.")
        }

        var service = shellService
        if (service == null) {
            val deferred = CompletableDeferred<IShellService?>()
            pendingBindDeferred = deferred
            withContext(Dispatchers.Main) {
                bindServiceIfPossible()
            }
            service = withTimeoutOrNull(6000L) {
                deferred.await()
            }
            pendingBindDeferred = null
        }

        if (service == null) {
            return@withContext ShellResult(false, "Không thể kết nối ShellUserService của Shizuku (Timeout). Hãy bấm 'Cấp quyền / Kết nối' lại.")
        }

        return@withContext try {
            val raw = service.execCommand(command)
            val ok = raw.startsWith("[exit=0]") &&
                !raw.contains("Failure [", ignoreCase = true) &&
                !raw.contains("SecurityException", ignoreCase = true)
            ShellResult(ok, raw)
        } catch (e: Throwable) {
            ShellResult(false, "Lỗi thực thi: ${e.message ?: e.javaClass.simpleName}")
        }
    }
}

data class ShellResult(
    val success: Boolean,
    val output: String
)

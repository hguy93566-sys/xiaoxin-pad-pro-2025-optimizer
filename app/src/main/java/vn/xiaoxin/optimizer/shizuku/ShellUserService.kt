package vn.xiaoxin.optimizer.shizuku

import android.content.Context
import android.system.Os
import android.util.Log
import androidx.annotation.Keep
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.system.exitProcess

class ShellUserService : IShellService.Stub {

    @Keep
    constructor() {
        Log.i(TAG, "ShellUserService initialized (default)")
    }

    @Keep
    constructor(context: Context) {
        Log.i(TAG, "ShellUserService initialized with context=$context")
    }

    override fun execCommand(command: String): String {
        return try {
            val process = ProcessBuilder("sh", "-c", command)
                .redirectErrorStream(true)
                .start()

            val output = StringBuilder()
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                var line: String? = reader.readLine()
                while (line != null) {
                    output.append(line).append('\n')
                    line = reader.readLine()
                }
            }
            val exitCode = process.waitFor()
            val text = output.toString().trim()
            if (text.isEmpty()) {
                "[exit=$exitCode] OK"
            } else {
                "[exit=$exitCode] $text"
            }
        } catch (e: Exception) {
            "[exit=-1] ERROR: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    override fun getUid(): Int {
        return Os.getuid()
    }

    override fun destroy() {
        Log.i(TAG, "ShellUserService destroy called")
        exitProcess(0)
    }

    companion object {
        private const val TAG = "XiaoxinShellService"
    }
}

package com.fasha.threefingershot

import android.content.Context
import androidx.annotation.Keep
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Official Shizuku UserService fallback running under the user-authorized ADB (UID 2000) context
 * to grant developer setup permissions in one combined shell invocation.
 */
@Keep
class ShizukuSetupService : IShizukuSetupService.Stub {

    @Keep
    constructor() : super()

    @Keep
    constructor(@Suppress("UNUSED_PARAMETER") context: Context) : super()

    override fun destroy() {
        try {
            exitProcess(0)
        } catch (_: Throwable) {}
    }

    override fun grantDeveloperPermissions(pkgName: String?): Boolean {
        if (pkgName != "com.fasha.threefingershot") return false
        val script = ShizukuScriptBuilder.buildDeveloperSetupScript(pkgName, enableService = true)
        return try {
            val proc = ProcessBuilder("sh", "-c", script)
                .redirectErrorStream(true)
                .start()
            try { proc.outputStream.close() } catch (_: Throwable) {}
            val drain = Thread {
                try { proc.inputStream.readBytes() } catch (_: Throwable) {}
            }.apply {
                isDaemon = true
                start()
            }
            val finished = proc.waitFor(12, TimeUnit.SECONDS)
            if (!finished) {
                try { proc.destroyForcibly() } catch (_: Throwable) {}
                false
            } else {
                drain.join(300)
                proc.exitValue() == 0
            }
        } catch (_: Throwable) {
            false
        }
    }
}

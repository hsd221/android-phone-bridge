package io.github.hsd221.phonebridge

import java.util.concurrent.TimeUnit

/** Shizuku UserService: the only privileged action is a validated explicit app launch. */
internal class ShizukuLauncherService(private val access: ShellAccess) : IAppLauncher.Stub() {
    override fun uid() = access.requireOwner()
    override fun destroy() = access.destroy()
    override fun launch(packageName: String, activityName: String): Int {
        access.requireOwner()
        if (packageName.length > 255 || !packageName.matches(Regex("[A-Za-z][\\w]*(\\.[\\w]+)+")) ||
            !activityName.matches(Regex("[A-Za-z_][A-Za-z0-9_.$]*")) || activityName.length > 255) return -3
        // No shell interpreter, command text, user-supplied flags, or arbitrary executable.
        val process = ProcessBuilder("/system/bin/am", "start", "-n", "$packageName/$activityName").redirectErrorStream(true)
            .redirectOutput(java.io.File("/dev/null")).start()
        if (!process.waitFor(5, TimeUnit.SECONDS)) { process.destroy(); return -4 }
        return process.exitValue()
    }
}

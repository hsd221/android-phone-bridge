package io.github.hsd221.phonebridge

import java.util.concurrent.TimeUnit

/**
 * The narrow ADB-equivalent path.  It deliberately exposes only fixed input
 * primitives; there is no shell string, executable, or user supplied flag.
 */
internal class ShizukuAdbService(private val access: ShellAccess) : IAdbTools.Stub() {
    override fun uid() = access.requireOwner()
    override fun destroy() = access.destroy()

    override fun tap(x: Int, y: Int): Int {
        if (x !in 0..16384 || y !in 0..16384) return -3
        return runInput("tap", x.toString(), y.toString())
    }

    override fun swipe(fromX: Int, fromY: Int, toX: Int, toY: Int, durationMs: Int): Int {
        val minDuration = if (fromX == toX && fromY == toY) 50 else 100
        if (fromX !in 0..16384 || fromY !in 0..16384 || toX !in 0..16384 || toY !in 0..16384 ||
            durationMs !in minDuration..2000) return -3
        return runInput("swipe", fromX.toString(), fromY.toString(), toX.toString(), toY.toString(), durationMs.toString())
    }

    override fun inputText(text: String): Int {
        if (text.length !in 1..10_000 || text.any { it !in ' '..'~' }) return -3
        // `input text` uses %s for spaces. ProcessBuilder still avoids a shell;
        // percent is escaped so a caller cannot create an input escape sequence.
        val encoded = text.replace("%", "%25").replace(" ", "%s")
        return runInput("text", encoded)
    }

    override fun back(): Int = runInput("keyevent", "4")

    override fun key(key: String): Int {
        val code = when (key) {
            "HOME" -> "3"
            "BACK" -> "4"
            "ENTER" -> "66"
            "TAB" -> "61"
            else -> return -3
        }
        return runInput("keyevent", code)
    }

    private fun runInput(vararg args: String): Int {
        access.requireOwner()
        val process = try {
            ProcessBuilder(listOf("/system/bin/input") + args.toList())
                .redirectErrorStream(true).redirectOutput(java.io.File("/dev/null")).start()
        } catch (_: Exception) { return -4 }
        return try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) { process.destroy(); -4 }
            else process.exitValue()
        } catch (_: InterruptedException) { process.destroy(); -4 }
    }
}

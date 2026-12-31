package com.adam.photoframe

import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Drain stdout while the process runs. Future.get also works on Android 7. */
internal object BoundedProcess {
    fun output(argv: List<String>, timeoutMs: Long): String? {
        val process = try { ProcessBuilder(argv).redirectErrorStream(true).start() }
            catch (_: Exception) { return null }
        val reader = FutureTask<String?> {
            process.outputStream.close()
            val text = process.inputStream.bufferedReader().use { it.readText() }
            if (process.waitFor() == 0) text else null
        }
        Thread(reader, "frame-command").apply { isDaemon = true; start() }
        return try { reader.get(timeoutMs, TimeUnit.MILLISECONDS) }
        catch (_: InterruptedException) { Thread.currentThread().interrupt(); null }
        catch (_: Exception) { null }
        finally {
            if (!reader.isDone) {
                process.destroy()
                reader.cancel(true)
            }
        }
    }
}

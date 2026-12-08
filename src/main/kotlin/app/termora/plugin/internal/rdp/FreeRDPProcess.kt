package app.termora.plugin.internal.rdp

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicReference

/** Owns one client. Connection arguments, including credentials, are sent only over stdin. */
internal class FreeRDPProcess : AutoCloseable {
    companion object {
        private const val MAX_STDERR_CHARS = 4096
        private const val STDERR_JOIN_MILLIS = 500L
    }

    private val lock = Any()
    private var closed = false
    private var process: Process? = null

    fun run(
        executable: File,
        arguments: List<String>,
        onStderr: (String) -> Unit = {},
    ): Int {
        require(arguments.none { argument -> argument.any { it == '\r' || it == '\n' || it == '\u0000' } })
        val child = synchronized(lock) {
            if (closed) throw CancellationException()
            ProcessBuilder(executable.absolutePath, "/args-from:stdin")
                .apply {
                    // The bundled OpenSSL was built by Homebrew. Use the macOS system CA bundle
                    // instead of its build-machine path; retain an explicitly configured CA file.
                    if (File("/etc/ssl/cert.pem").isFile) {
                        environment().putIfAbsent("SSL_CERT_FILE", "/etc/ssl/cert.pem")
                    }
                }
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start().also { process = it }
        }
        try {
            val stderrOutput = AtomicReference(String())
            val stderrThread = Thread.ofVirtual().name("Termora-FreeRDP-Stderr").start {
                stderrOutput.set(readStderrTail(child.errorStream))
            }
            var writeFailure: IOException? = null
            try {
                child.outputStream.bufferedWriter(Charsets.UTF_8).use { writer ->
                    arguments.forEach {
                        writer.write(it)
                        writer.newLine()
                    }
                }
            } catch (e: IOException) {
                writeFailure = e
            }
            val exitCode = child.waitFor()
            stderrThread.join(STDERR_JOIN_MILLIS)
            val stderr = stderrOutput.get()
            if (stderr.isNotEmpty()) {
                onStderr(stderr)
            }
            // Prefer the process exit code when startup fails immediately after launch
            // instead of masking it with a broken stdin pipe.
            if (exitCode != 0) {
                return exitCode
            }
            writeFailure?.let { throw it }
            return exitCode
        } finally {
            close()
        }
    }

    private fun readStderrTail(stream: InputStream): String {
        val buffer = StringBuilder()
        val chunk = CharArray(1024)
        runCatching {
            stream.bufferedReader(Charsets.UTF_8).use { reader ->
                while (true) {
                    val count = reader.read(chunk)
                    if (count < 0) break
                    val overflow = buffer.length + count - MAX_STDERR_CHARS
                    if (overflow > 0) {
                        buffer.delete(0, overflow.coerceAtMost(buffer.length))
                    }
                    buffer.append(chunk, 0, count)
                }
            }
        }
        return buffer.toString().trim()
    }

    override fun close() {
        val child = synchronized(lock) {
            closed = true
            process.also { process = null }
        } ?: return
        // This also runs during application disposal. Do not block the EDT waiting for a client
        // dialog, or leave an independent RDP process alive after the owning JVM exits.
        if (child.isAlive) child.destroyForcibly()
        runCatching { child.outputStream.close() }
        runCatching { child.inputStream.close() }
        runCatching { child.errorStream.close() }
    }
}

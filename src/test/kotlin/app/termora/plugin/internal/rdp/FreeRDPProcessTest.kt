package app.termora.plugin.internal.rdp

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@EnabledOnOs(OS.MAC, OS.LINUX)
class FreeRDPProcessTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `credentials are written only to stdin with unicode and spaces intact`() {
        val argv = directory.resolve("argv")
        val input = directory.resolve("input")
        val executable = script("printf '%s\\n' \"\$@\" > ${quote(argv)}\ncat > ${quote(input)}\n")
        val arguments = listOf("/v:server:3389", "/u:域\\用户", "/p:a password:\"'\$value")

        assertEquals(0, FreeRDPProcess().use { it.run(executable, arguments) })
        assertEquals(listOf("/args-from:stdin"), argv.readLines())
        assertEquals(arguments, input.readLines())
    }

    @Test
    fun `client exit status is returned`() {
        val executable = script("cat > /dev/null\nexit 7\n")
        assertEquals(7, FreeRDPProcess().use { it.run(executable, listOf("/v:server")) })
    }

    @Test
    fun `closing a session terminates the client and unblocks its waiter`() {
        val pidFile = directory.resolve("pid")
        val executable = script("cat > /dev/null\nprintf '%s' \"\$\$\" > ${quote(pidFile)}\nexec sleep 60\n")
        FreeRDPProcess().use { client ->
            val result = CompletableFuture.supplyAsync { client.run(executable, listOf("/v:server")) }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while ((!Files.exists(pidFile) || pidFile.readText().isEmpty()) && System.nanoTime() < deadline) {
                Thread.sleep(10)
            }
            assertTrue(Files.exists(pidFile), "Client did not start")
            val pid = pidFile.readText().toLong()
            client.close()
            result.get(5, TimeUnit.SECONDS)
            ProcessHandle.of(pid).ifPresent { it.onExit().get(5, TimeUnit.SECONDS) }
            assertFalse(ProcessHandle.of(pid).map { it.isAlive }.orElse(false))
        }
    }

    @Test
    fun `closed session never starts another process`() {
        val marker = directory.resolve("started")
        val executable = script("touch ${quote(marker)}\n")
        val client = FreeRDPProcess()
        client.close()
        assertFailsWith<CancellationException> { client.run(executable, emptyList()) }
        assertFalse(Files.exists(marker))
    }

    @Test
    fun `injected stdin argument is rejected before starting client`() {
        val marker = directory.resolve("started")
        val executable = script("touch ${quote(marker)}\n")
        FreeRDPProcess().use { client ->
            assertFailsWith<IllegalArgumentException> { client.run(executable, listOf("/p:secret\n/cert:ignore")) }
        }
        assertFalse(Files.exists(marker))
    }

    @Test
    fun `packaged executable is resolved relative to the application`() {
        val contents = directory.resolve("Termora.app/Contents")
        val executable = contents.resolve("app/dylib/freerdp/bin/sdl-freerdp")
        Files.createDirectories(executable.parent)
        executable.writeText("#!/bin/sh\nexit 0\n")
        assertTrue(executable.toFile().setExecutable(true))
        assertEquals(executable.toFile(), FreeRDPClient.executable(contents.resolve("MacOS/Termora").toString(), null))
    }

    @Test
    fun `early client exit preserves exit code and captures stderr despite broken pipe`() {
        val executable = script("printf 'connection failed\\n' >&2\nexit 9\n")
        val largeArguments = List(2000) { "/v:" + "a".repeat(200) }
        var capturedStderr = ""

        val exitCode = FreeRDPProcess().use { client ->
            client.run(executable, largeArguments) { capturedStderr = it }
        }

        assertEquals(9, exitCode)
        assertTrue("connection failed" in capturedStderr, capturedStderr)
    }

    @Test
    fun `large stderr output does not deadlock and is bounded to tail`() {
        val executable = script(
            "cat > /dev/null\n" +
                "awk 'BEGIN { for (i = 0; i < 600; i++) printf \"0123456789abcdef0123456789abcdef\\n\" }' >&2\n" +
                "printf 'TAIL_MARKER\\n' >&2\n" +
                "exit 3\n"
        )
        var capturedStderr = ""

        val exitCode = FreeRDPProcess().use { client ->
            client.run(executable, listOf("/v:server")) { capturedStderr = it }
        }

        assertEquals(3, exitCode)
        assertTrue(capturedStderr.isNotEmpty())
        assertTrue(capturedStderr.length <= 4096, "Expected <= 4096 chars, got ${capturedStderr.length}")
        assertTrue(capturedStderr.endsWith("TAIL_MARKER"), capturedStderr.takeLast(64))
    }

    private fun script(body: String) = directory.resolve("client").apply {
        writeText("#!/bin/sh\n$body")
        assertTrue(toFile().setExecutable(true))
    }.toFile()

    private fun quote(path: Path): String = "'" + path.toString().replace("'", "'\\''") + "'"
}

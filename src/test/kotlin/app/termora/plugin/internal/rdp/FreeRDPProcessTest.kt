package app.termora.plugin.internal.rdp

import org.junit.jupiter.api.DisplayName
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

    /**
     * 通过模拟可执行脚本验证命令行仅携带 `/args-from:stdin`，含中文与空格的凭据全部经标准输入原样下发而不暴露在进程列表中。
     */
    @Test
    @DisplayName("FreeRDP 进程-凭据与含空格参数仅通过 stdin 传入而不上命令行")
    fun testCredentialsWrittenOnlyToStdinWithUnicodeAndSpaces() {
        val argv = directory.resolve("argv")
        val input = directory.resolve("input")
        val executable = script("printf '%s\\n' \"\$@\" > ${quote(argv)}\ncat > ${quote(input)}\n")
        val arguments = listOf("/v:server:3389", "/u:域\\用户", "/p:a password:\"'\$value")

        assertEquals(0, FreeRDPProcess().use { it.run(executable, arguments) })
        assertEquals(listOf("/args-from:stdin"), argv.readLines())
        assertEquals(arguments, input.readLines())
    }

    /**
     * 验证客户端子进程的非零退出状态码能原样透传给调用方用于失败提示。
     */
    @Test
    @DisplayName("FreeRDP 进程-原样透传子进程非零退出码")
    fun testReturnsClientExitCode() {
        val executable = script("cat > /dev/null\nexit 7\n")
        assertEquals(7, FreeRDPProcess().use { it.run(executable, listOf("/v:server")) })
    }

    /**
     * 启动阻塞中的模拟子进程后调用 `close()`，验证会强杀底层进程并解除等待线程阻塞。
     */
    @Test
    @DisplayName("FreeRDP 进程-关闭会话强杀子进程并解除等待阻塞")
    fun testCloseTerminatesChildProcessAndUnblocksWaiter() {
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

    /**
     * 验证已在关闭状态下的 `FreeRDPProcess` 再次调用 `run` 会抛出 `CancellationException` 且不会拉起任何外部进程。
     */
    @Test
    @DisplayName("FreeRDP 进程-已关闭实例拒绝再次启动子进程")
    fun testClosedSessionRefusesStartingAnotherProcess() {
        val marker = directory.resolve("started")
        val executable = script("touch ${quote(marker)}\n")
        val client = FreeRDPProcess()
        client.close()
        assertFailsWith<CancellationException> { client.run(executable, emptyList()) }
        assertFalse(Files.exists(marker))
    }

    /**
     * 验证传入包含换行符的参数时在拉起进程之前即被拦截，防止借助 stdin 行分隔协议注入伪造参数。
     */
    @Test
    @DisplayName("FreeRDP 进程-启动前拦截带换行符的 stdin 参数注入")
    fun testInjectedStdinArgumentRejectedBeforeLaunch() {
        val marker = directory.resolve("started")
        val executable = script("touch ${quote(marker)}\n")
        FreeRDPProcess().use { client ->
            assertFailsWith<IllegalArgumentException> { client.run(executable, listOf("/p:secret\n/cert:ignore")) }
        }
        assertFalse(Files.exists(marker))
    }

    /**
     * 传入超长参数列表但脚本立即报错退出以触发标准输入 broken pipe，验证仍优先返回真实退出码并完整捕获 stderr 内容。
     */
    @Test
    @DisplayName("FreeRDP 进程-早退管道破裂时仍保留真实退出码与错误输出")
    fun testEarlyExitPreservesExitCodeAndCapturesStderr() {
        val executable = script("printf 'connection failed\\n' >&2\nexit 9\n")
        val largeArguments = List(2000) { "/v:" + "a".repeat(200) }
        var capturedStderr = ""

        val exitCode = FreeRDPProcess().use { client ->
            client.run(executable, largeArguments) { capturedStderr = it }
        }

        assertEquals(9, exitCode)
        assertTrue("connection failed" in capturedStderr, capturedStderr)
    }

    /**
     * 让子进程持续输出远超 4096 字符的 stderr 后退出，验证异步消费线程不会撑爆或死锁且输出精确截断为尾部窗口。
     */
    @Test
    @DisplayName("FreeRDP 进程-大量 stderr 输出不死锁并截断保留尾部 4096 字符")
    fun testLargeStderrDoesNotDeadlockAndBoundsToTail() {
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

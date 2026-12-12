package app.termora.plugin.internal.rdp

import app.termora.I18n
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FreeRDPClientTest {

    /**
     * 构造模拟 `Termora.app/Contents` 目录布局，验证未指定系统属性覆盖时能沿相对路径解析随包附带的 `sdl-freerdp` 可执行文件。
     */
    @Test
    @DisplayName("FreeRDP 客户端-按 macOS 应用包相对目录解析内置可执行文件")
    fun testExecutableResolvesRelativeToMacAppBundle(@TempDir directory: Path) {
        val contents = directory.resolve("Termora.app/Contents")
        val executable = contents.resolve("app/dylib/freerdp/bin/sdl-freerdp")
        Files.createDirectories(executable.parent)
        executable.writeText("#!/bin/sh\nexit 0\n")
        assertTrue(executable.toFile().setExecutable(true))

        assertEquals(
            executable.toFile(),
            FreeRDPClient.executable(contents.resolve("MacOS/Termora").toString(), null),
        )
    }

    /**
     * 当同时存在有效的应用包内可执行文件与显式传入的覆盖路径时，验证显式覆盖属性优先级更高。
     */
    @Test
    @DisplayName("FreeRDP 客户端-优先选用外部指定的可执行文件覆盖路径")
    fun testExecutablePrefersOverridePropertyOverAppPath(@TempDir directory: Path) {
        val contents = directory.resolve("Termora.app/Contents")
        val bundled = contents.resolve("app/dylib/freerdp/bin/sdl-freerdp")
        Files.createDirectories(bundled.parent)
        bundled.writeText("#!/bin/sh\nexit 0\n")
        assertTrue(bundled.toFile().setExecutable(true))

        val overrideFile = directory.resolve("custom-sdl-freerdp")
        overrideFile.writeText("#!/bin/sh\nexit 0\n")
        assertTrue(overrideFile.toFile().setExecutable(true))

        assertEquals(
            overrideFile.toFile(),
            FreeRDPClient.executable(
                appPath = contents.resolve("MacOS/Termora").toString(),
                override = overrideFile.toString(),
            ),
        )
    }

    /**
     * 传入不存在路径或目录路径时，验证抛出带提示文案的 `IOException` 而不是在后续启动进程时报错。
     */
    @Test
    @DisplayName("FreeRDP 客户端-可执行文件缺失或为目录时抛出缺包异常")
    fun testExecutableThrowsWhenMissingOrDirectory(@TempDir directory: Path) {
        val expectedMessage = I18n.getString("termora.rdp.error.freerdp-missing")

        val missingError = assertFailsWith<IOException> {
            FreeRDPClient.executable(
                appPath = directory.resolve("Termora.app/Contents/MacOS/Termora").toString(),
                override = directory.resolve("missing-freerdp").toString(),
            )
        }
        assertEquals(expectedMessage, missingError.message)

        val dirError = assertFailsWith<IOException> {
            FreeRDPClient.executable(
                appPath = "",
                override = directory.toString(),
            )
        }
        assertEquals(expectedMessage, dirError.message)
    }

    /**
     * 验证尚未启动过任何 FreeRDP 会话时，`hasOpenConnections()` 返回 false。
     */
    @Test
    @DisplayName("FreeRDP 客户端-未启动连接时 hasOpenConnections 返回 false")
    fun testHasOpenConnectionsIsFalseInitially() {
        assertFalse(FreeRDPClient.hasOpenConnections())
    }
}

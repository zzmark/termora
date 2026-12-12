package app.termora.plugin.internal.rdp

import app.termora.Authentication
import app.termora.AuthenticationType
import app.termora.Host
import org.junit.jupiter.api.DisplayName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FreeRDPArgumentsTest {
    private val host = Host(
        name = "Office desktop",
        protocol = "RDP",
        host = "desktop.example.test",
        port = 3389,
        username = "EXAMPLE\\user",
    )

    /**
     * 验证经本地转发连接时保留原始 `/server-name:` 供 TLS 证书校验，同时关闭 UDP 多传输并禁用交互控制台回调绕过。
     */
    @Test
    @DisplayName("FreeRDP 参数-转发连接保留原主机身份并强制纯 TCP 传输")
    fun testForwardingPreservesServerIdentityAndForcesTcp() {
        val arguments = arguments(address = "127.0.0.1", port = 49152, isForwarded = true)

        assertTrue("/v:127.0.0.1:49152" in arguments)
        assertTrue("/server-name:desktop.example.test" in arguments)
        assertTrue("-multitransport" in arguments)
        assertTrue("-force-console-callbacks" in arguments)
        assertFalse(arguments.any { it.startsWith("/cert:") || it.startsWith("/sec:") })
    }

    /**
     * 验证 IPv6 直连地址无论传入时是否带方括号都规范为单层括号 `/v:[...]:port`，而转发场景 `/server-name:` 剥离方括号。
     */
    @Test
    @DisplayName("FreeRDP 参数-IPv6 地址保持单层括号而服务器名不加括号")
    fun testIpv6EndpointsAndServerIdentityBrackets() {
        for (address in listOf("2001:db8::1", "[2001:db8::1]")) {
            val direct = arguments(address = address)
            assertTrue("/v:[2001:db8::1]:3389" in direct)
            assertFalse(direct.any { it.startsWith("/server-name:") || it == "-multitransport" })
        }
        val forwarded = arguments(
            host = host.copy(host = "[2001:db8::1]"),
            address = "127.0.0.1",
            isForwarded = true,
        )
        assertTrue("/server-name:2001:db8::1" in forwarded)
    }

    /**
     * 验证通过 stdin 逐行传递的参数原样保留空格、引号和反斜杠等特殊字符，不做额外 Shell 转义破坏密码或标题。
     */
    @Test
    @DisplayName("FreeRDP 参数-stdin 参数原样保留空格、标点与密码字节")
    fun testStdinArgumentsPreserveSpacesPunctuationAndPasswordBytes() {
        val password = "  p:'\" \\ /cert:ignore  "
        val configured = host.copy(authentication = Authentication(AuthenticationType.Password, password))
        val arguments = arguments(host = configured)

        assertTrue("/p:$password" in arguments)
        assertTrue("/t:Office desktop" in arguments)
        assertTrue("/u:EXAMPLE\\user" in arguments)
        assertEquals(arguments, arguments.joinToString("\n", postfix = "\n").dropLast(1).lines())
    }

    /**
     * 验证未配置密码、密码为空或选用非密码认证类型时不输出 `/p:` 参数，把认证交互留给 SDL 弹窗处理。
     */
    @Test
    @DisplayName("FreeRDP 参数-无密码或非密码认证不传递密码参数")
    fun testMissingOrInactivePasswordsLeaveAuthToSdlDialog() {
        val authentications = listOf(
            Authentication.No,
            Authentication(AuthenticationType.Password, ""),
            Authentication(AuthenticationType.PublicKey, "stored-key-id"),
        )
        for (authentication in authentications) {
            assertFalse(arguments(host = host.copy(authentication = authentication)).any { it.startsWith("/p") })
        }
    }

    /**
     * 验证主机名、地址、用户名、密码及拨号目标地址中若掺入 CR/LF 或 NUL 字符会提前抛出异常，阻断 `/args-from:stdin` 参数注入。
     */
    @Test
    @DisplayName("FreeRDP 参数-拦截外部输入中的换行符与 NUL 字符注入")
    fun testLineDelimitersAndNulRejectedInExternallySuppliedArguments() {
        for (delimiter in listOf("\r", "\n", "\u0000")) {
            val value = "before${delimiter}/cert:ignore"
            val invalidHosts = listOf(
                host.copy(name = value),
                host.copy(host = value),
                host.copy(username = value),
                host.copy(authentication = Authentication(AuthenticationType.Password, value)),
            )
            for (invalid in invalidHosts) {
                assertFailsWith<IllegalArgumentException> { arguments(host = invalid) }
            }
            assertFailsWith<IllegalArgumentException> { arguments(address = value) }
        }
    }

    /**
     * 验证自适应分辨率模式下即使旧配置中开启了 `smartSizing`，也会输出 `+dynamic-resolution` 与 `-smart-sizing` 且不固定尺寸或 DPI。
     */
    @Test
    @DisplayName("FreeRDP 参数-自适应分辨率禁用不兼容缩放与固定 DPI")
    fun testAutomaticResolutionDisablesSmartSizingAndScale() {
        val arguments = arguments(settings = RDPSettings(smartSizing = true))

        assertTrue("+dynamic-resolution" in arguments)
        assertTrue("-smart-sizing" in arguments)
        assertFalse(arguments.any { it.startsWith("/size:") || it.startsWith("/scale-desktop:") })
    }

    /**
     * 验证固定分辨率下正确拼装尺寸、色深、桌面缩放比、`+smart-sizing`、音频模式、剪贴板开关与持久化位图缓存标志。
     */
    @Test
    @DisplayName("FreeRDP 参数-固定分辨率与受支持资源参数正确映射")
    fun testFixedDisplayAndResourcePreferencesApplied() {
        val arguments = arguments(
            settings = RDPSettings(
                resolution = RDPResolution(1920, 1080),
                colorDepth = 24,
                desktopScale = 150,
                smartSizing = true,
                audioMode = 2,
                redirectClipboard = false,
                bitmapCache = false,
            ),
        )

        assertTrue(
            arguments.containsAll(
                listOf(
                    "/size:1920x1080", "-dynamic-resolution", "+smart-sizing", "/bpp:24",
                    "/scale-desktop:150", "/audio-mode:2", "-clipboard", "/cache:persist:off",
                ),
            ),
        )
    }

    /**
     * 验证即使从 Windows 同步来启用了麦克风、磁盘、打印机或智能卡重定向的设置，FreeRDP 也始终关闭这些设备映射并限制剪贴板不传文件。
     */
    @Test
    @DisplayName("FreeRDP 参数-隐藏设备重定向选项不会触发硬件与文件映射")
    fun testHiddenResourcePreferencesNeverEnableDeviceRedirection() {
        val configuredArguments = arguments(
            settings = RDPSettings(
                redirectMicrophone = true,
                redirectDrives = true,
                redirectPrinters = true,
                redirectSmartCards = true,
            ),
        )

        assertTrue("/clipboard:direction-to:all,files-to:off" in configuredArguments)
        assertFalse(configuredArguments.any {
            it.contains("microphone") || it.contains("drive") || it.contains("printer") || it.contains("smartcard")
        })
        assertTrue("/cache:persist:on" in configuredArguments)
        for (audioMode in 0..2) {
            assertTrue("/audio-mode:$audioMode" in arguments(settings = RDPSettings(audioMode = audioMode)))
        }
    }

    /**
     * 验证越界端口号与空地址在启动进程前即被拒绝，避免带病参数拉起子进程或打开通道。
     */
    @Test
    @DisplayName("FreeRDP 参数-启动前校验并拒绝无效端口或空地址")
    fun testInvalidEndpointsRejectedBeforeLaunch() {
        for (port in listOf(0, 65536)) {
            assertFailsWith<IllegalArgumentException> { arguments(port = port) }
            assertFailsWith<IllegalArgumentException> { arguments(host = host.copy(port = port)) }
        }
        assertFailsWith<IllegalArgumentException> { arguments(address = "") }
        assertFailsWith<IllegalArgumentException> { arguments(host = host.copy(host = ""), isForwarded = true) }
    }

    private fun arguments(
        host: Host = this.host,
        settings: RDPSettings = RDPSettings(),
        address: String = host.host,
        port: Int = host.port,
        isForwarded: Boolean = false,
    ): List<String> = FreeRDPArguments.build(host, settings, address, port, isForwarded)
}

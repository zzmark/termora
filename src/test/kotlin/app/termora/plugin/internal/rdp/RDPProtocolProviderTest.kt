package app.termora.plugin.internal.rdp

import app.termora.Authentication
import app.termora.AuthenticationType
import app.termora.Host
import app.termora.I18n
import org.junit.jupiter.api.DisplayName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RDPProtocolProviderTest {
    private val baseHost = Host(
        name = "win-server",
        protocol = "RDP",
        host = "rdp.example.test",
        port = 3389,
        username = "Administrator",
    )

    /**
     * 验证直连配置生成的 `.rdp` 文本包含 `full address:s:`、`username:s:` 及全部显示设置行，且不附加网关禁用属性。
     */
    @Test
    @DisplayName("RDP 文件生成-直连模式输出目标地址、用户名与设置属性")
    fun testDirectConfigurationWritesAddressUsernameAndSettingsProperties() {
        val settings = RDPSettings(connectionMethod = RDPConnectionMethod.EXTERNAL, resolution = RDPResolution(1920, 1080))
        val text = RDPProtocolProvider.instance.buildMstscConfiguration(
            host = baseHost,
            settings = settings,
            address = "192.0.2.10",
            port = 3390,
            isForwarded = false,
        )

        val lines = text.trimEnd().lines()
        assertEquals("full address:s:192.0.2.10:3390", lines[0])
        assertEquals("username:s:Administrator", lines[1])
        assertTrue("desktopwidth:i:1920" in lines)
        assertTrue("desktopheight:i:1080" in lines)
        assertFalse(lines.any { it.startsWith("gatewayusagemethod:") || it.startsWith("authentication level:") })
    }

    /**
     * 验证无论传入裸 IPv6 地址还是已包含单层方括号的 IPv6 地址，生成 `full address:s:` 时都严格归一为单层方括号形式。
     */
    @Test
    @DisplayName("RDP 文件生成-IPv6 地址规范化为单层方括号格式")
    fun testIpv6AddressNormalizedToSingleBracketPair() {
        for (inputAddress in listOf("2001:db8::1", "[2001:db8::1]")) {
            val text = RDPProtocolProvider.instance.buildMstscConfiguration(
                host = baseHost,
                settings = RDPSettings(),
                address = inputAddress,
                port = 3389,
                isForwarded = false,
            )
            assertEquals("full address:s:[2001:db8::1]:3389", text.lineSequence().first())
        }
    }

    /**
     * 验证通过代理或跳板本地回环端口连接时，自动写入 `authentication level` 与关闭网关探测属性以避免走系统网关路径。
     */
    @Test
    @DisplayName("RDP 文件生成-转发模式追加安全认证级别与禁用网关属性")
    fun testForwardedConfigurationAppendsAuthLevelAndGatewayProperties() {
        val text = RDPProtocolProvider.instance.buildMstscConfiguration(
            host = baseHost,
            settings = RDPSettings(),
            address = "127.0.0.1",
            port = 49152,
            isForwarded = true,
        )
        val lines = text.trimEnd().lines()

        assertTrue("full address:s:127.0.0.1:49152" in lines)
        assertTrue("authentication level:i:2" in lines)
        assertTrue("gatewayprofileusagemethod:i:1" in lines)
        assertTrue("gatewayusagemethod:i:0" in lines)
    }

    /**
     * 验证主机名、用户名或拨号地址中包含 CR/LF 或 NUL 控制字符时直接拒绝生成配置，阻止行注入攻击。
     */
    @Test
    @DisplayName("RDP 文件生成-拒绝主机地址或用户名中的换行符与 NUL 字符")
    fun testControlCharactersInHostUsernameOrAddressRejected() {
        for (delimiter in listOf("\r", "\n", "\u0000")) {
            val injected = "safe${delimiter}alternate shell:s:calc.exe"
            val hostError = assertFailsWith<IllegalArgumentException> {
                RDPProtocolProvider.instance.buildMstscConfiguration(
                    host = baseHost.copy(host = injected),
                    settings = RDPSettings(),
                    address = "127.0.0.1",
                    port = 3389,
                    isForwarded = false,
                )
            }
            assertEquals(I18n.getString("termora.new-host.rdp.invalid-address"), hostError.message)

            assertFailsWith<IllegalArgumentException> {
                RDPProtocolProvider.instance.buildMstscConfiguration(
                    host = baseHost.copy(username = injected),
                    settings = RDPSettings(),
                    address = "127.0.0.1",
                    port = 3389,
                    isForwarded = false,
                )
            }
            assertFailsWith<IllegalArgumentException> {
                RDPProtocolProvider.instance.buildMstscConfiguration(
                    host = baseHost,
                    settings = RDPSettings(),
                    address = injected,
                    port = 3389,
                    isForwarded = false,
                )
            }
        }
    }

    /**
     * 验证密码以 UTF-16LE 传入加密器并以小写十六进制写入 `password 51:b:`，且加密完成后会立即将明文字节缓冲区全部擦除为零。
     */
    @Test
    @DisplayName("RDP 文件生成-加密密码输出十六进制行并原地清零明文缓冲区")
    fun testPasswordEncryptionFormatsHexAndZeroesPlaintextBuffer() {
        lateinit var capturedBuffer: ByteArray
        var plainSnapshot: ByteArray? = null
        val hostWithPass = baseHost.copy(
            authentication = Authentication(AuthenticationType.Password, "P@ss123"),
        )

        val text = RDPProtocolProvider.instance.buildMstscConfiguration(
            host = hostWithPass,
            settings = RDPSettings(),
            address = "127.0.0.1",
            port = 3389,
            isForwarded = false,
            passwordEncryptor = { plaintext ->
                capturedBuffer = plaintext
                plainSnapshot = plaintext.copyOf()
                byteArrayOf(0x01, 0xAB.toByte(), 0xFF.toByte())
            },
        )

        assertTrue(plainSnapshot?.contentEquals("P@ss123".toByteArray(Charsets.UTF_16LE)) == true)
        assertTrue(capturedBuffer.all { it == 0.toByte() }, "Plaintext buffer was not zeroed")
        assertTrue("password 51:b:01abff" in text.trimEnd().lines())
    }

    /**
     * 验证未选密码认证、空密码以及 DPAPI 加密返回空值时均省略 `password 51:b:`，即使加密器抛空前仍保证缓冲区被清零。
     */
    @Test
    @DisplayName("RDP 文件生成-无密码或加密失败时不输出密码行")
    fun testInactiveEmptyOrFailedPasswordEncryptionOmitsPasswordLine() {
        val noPassCases = listOf(
            baseHost.copy(authentication = Authentication.No),
            baseHost.copy(authentication = Authentication(AuthenticationType.Password, "")),
            baseHost.copy(authentication = Authentication(AuthenticationType.PublicKey, "key-id")),
        )
        for (caseHost in noPassCases) {
            val text = RDPProtocolProvider.instance.buildMstscConfiguration(
                host = caseHost,
                settings = RDPSettings(),
                address = "127.0.0.1",
                port = 3389,
                isForwarded = false,
                passwordEncryptor = { error("Encryptor should not be invoked") },
            )
            assertFalse("password 51:b:" in text)
        }

        lateinit var capturedBuffer: ByteArray
        val failedEncryptionText = RDPProtocolProvider.instance.buildMstscConfiguration(
            host = baseHost.copy(authentication = Authentication(AuthenticationType.Password, "secret")),
            settings = RDPSettings(),
            address = "127.0.0.1",
            port = 3389,
            isForwarded = false,
            passwordEncryptor = { plaintext ->
                capturedBuffer = plaintext
                null
            },
        )
        assertTrue(capturedBuffer.all { it == 0.toByte() })
        assertFalse("password 51:b:" in failedEncryptionText)
    }
}

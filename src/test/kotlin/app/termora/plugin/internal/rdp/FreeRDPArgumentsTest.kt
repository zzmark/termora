package app.termora.plugin.internal.rdp

import app.termora.Authentication
import app.termora.AuthenticationType
import app.termora.Host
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

    @Test
    fun `forwarding keeps the original server identity and uses only TCP`() {
        val arguments = arguments(address = "127.0.0.1", port = 49152, isForwarded = true)

        assertTrue("/v:127.0.0.1:49152" in arguments)
        assertTrue("/server-name:desktop.example.test" in arguments)
        assertTrue("-multitransport" in arguments)
        assertTrue("-force-console-callbacks" in arguments)
        assertFalse(arguments.any { it.startsWith("/cert:") || it.startsWith("/sec:") })
    }

    @Test
    fun `IPv6 endpoints have one pair of brackets while server identity has none`() {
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

    @Test
    fun `stdin arguments preserve spaces punctuation and password bytes without shell quoting`() {
        val password = "  p:'\" \\ /cert:ignore  "
        val configured = host.copy(authentication = Authentication(AuthenticationType.Password, password))
        val arguments = arguments(host = configured)

        assertTrue("/p:$password" in arguments)
        assertTrue("/t:Office desktop" in arguments)
        assertTrue("/u:EXAMPLE\\user" in arguments)
        assertEquals(arguments, arguments.joinToString("\n", postfix = "\n").dropLast(1).lines())
    }

    @Test
    fun `missing or inactive passwords leave authentication to the SDL dialog`() {
        val authentications = listOf(
            Authentication.No,
            Authentication(AuthenticationType.Password, ""),
            Authentication(AuthenticationType.PublicKey, "stored-key-id"),
        )
        for (authentication in authentications) {
            assertFalse(arguments(host = host.copy(authentication = authentication)).any { it.startsWith("/p") })
        }
    }

    @Test
    fun `line delimiters and NUL are rejected in every externally supplied argument`() {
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

    @Test
    fun `automatic resolution does not enable incompatible smart sizing or force DPI`() {
        val arguments = arguments(settings = RDPSettings(smartSizing = true))

        assertTrue("+dynamic-resolution" in arguments)
        assertTrue("-smart-sizing" in arguments)
        assertFalse(arguments.any { it.startsWith("/size:") || it.startsWith("/scale-desktop:") })
    }

    @Test
    fun `fixed display and supported resource preferences are applied`() {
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

    @Test
    fun `hidden resource preferences never enable device or file redirection`() {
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

    @Test
    fun `invalid endpoints are rejected before launch`() {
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

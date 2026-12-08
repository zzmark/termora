package app.termora.plugin.internal.rdp

import app.termora.AuthenticationType
import app.termora.Host
import app.termora.I18n

internal object FreeRDPArguments {
    /**
     * FreeRDP 3.34.1 arguments for /args-from:stdin, one argument per line.
     * The returned values may contain a password: never log them or pass them in the process argv.
     */
    fun build(
        host: Host,
        settings: RDPSettings,
        address: String,
        port: Int,
        isForwarded: Boolean,
    ): List<String> {
        listOf(host.host, host.name, host.username, address, host.authentication.password).forEach(::validateValue)
        require(host.host.isNotBlank() && address.isNotBlank()) {
            I18n.getString("termora.new-host.rdp.invalid-address")
        }
        require(port in 1..65535 && host.port in 1..65535) {
            I18n.getString("termora.rdp.error.proxy-port")
        }
        require(settings.colorDepth in RDPSettings.colorDepths)
        require(settings.desktopScale in RDPSettings.desktopScales)
        require(settings.audioMode in 0..2)
        settings.resolution?.let { require(it.width in 200..8192 && it.height in 200..8192) }

        val hostname = address.removeSurrounding("[", "]")
        val endpoint = if (':' in hostname) "[$hostname]" else hostname
        return buildList {
            add("/v:$endpoint:$port")
            add("/t:${host.name.ifBlank { host.host }}")
            if (host.username.isNotEmpty()) add("/u:${host.username}")
            if (host.authentication.type == AuthenticationType.Password && host.authentication.password.isNotEmpty()) {
                add("/p:${host.authentication.password}")
            }
            if (isForwarded) {
                add("/server-name:${host.host.removeSurrounding("[", "]")}")
                // The existing HTTP, SOCKS5 and SSH routes forward TCP only.
                add("-multitransport")
            }

            // Keep certificate validation and the SDL authentication/certificate dialogs enabled.
            add("-force-console-callbacks")
            add("/log-level:WARN")
            add("/bpp:${settings.colorDepth}")
            if (settings.desktopScale != 0) add("/scale-desktop:${settings.desktopScale}")
            if (settings.resolution == null) {
                add("+dynamic-resolution")
                // FreeRDP rejects smart sizing together with dynamic resolution.
                add("-smart-sizing")
            } else {
                add("/size:${settings.resolution}")
                add("-dynamic-resolution")
                add(if (settings.smartSizing) "+smart-sizing" else "-smart-sizing")
            }
            add("/audio-mode:${settings.audioMode}")
            add(if (settings.redirectClipboard) "/clipboard:direction-to:all,files-to:off" else "-clipboard")
            add("/cache:persist:${if (settings.bitmapCache) "on" else "off"}")
            // Microphone, drives, printers and smart cards are not in the bundled macOS client.
        }.also { it.forEach(::validateValue) }
    }

    private fun validateValue(value: String) {
        require(value.none { it == '\r' || it == '\n' || it == '\u0000' }) {
            I18n.getString("termora.rdp.error.invalid-argument")
        }
    }
}

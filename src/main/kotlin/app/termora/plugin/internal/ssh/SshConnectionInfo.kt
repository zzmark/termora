package app.termora.plugin.internal.ssh

import app.termora.Host
import app.termora.I18n
import org.apache.sshd.client.session.ClientConnectionService
import org.apache.sshd.client.session.ClientSession
import org.apache.sshd.common.kex.KexProposalOption

internal enum class SshConnectionState {
    Connecting,
    Connected,
    Disconnected,
}

internal data class SshHopConnectionSnapshot(
    val hostName: String,
    val targetHost: String,
    val targetPort: Int,
    val username: String,
    val serverVersion: String,
    val keyExchange: String,
    val hostKeyType: String,
    val cipher: String,
    val mac: String,
    val compression: String,
    val hop: SshClients.ConnectionHop,
    val proxy: SshClients.ConnectionProxyInfo,
    val localForwardAddress: String? = null,
    val forwardTarget: String? = null,
    val activeChannels: Int = 0,
    val open: Boolean = false,
)

internal data class SshConnectionInfoSnapshot(
    val state: SshConnectionState,
    val target: SshHopConnectionSnapshot,
    val jumpHops: List<SshHopConnectionSnapshot> = emptyList(),
    val sharedSessions: Int = 0,
) {
    fun markDisconnected(): SshConnectionInfoSnapshot = copy(
        state = SshConnectionState.Disconnected,
        sharedSessions = 0,
        target = target.copy(activeChannels = 0, open = false),
        jumpHops = jumpHops.map { it.copy(activeChannels = 0, open = false) },
    )
}

internal data class SshConnectionInfoRow(
    val label: String,
    val value: String,
    val isSectionHeader: Boolean = false,
)

internal fun formatSshAlgorithmPair(c2s: String?, s2c: String?): String {
    val clientToServer = c2s.orEmpty().trim()
    val serverToClient = s2c.orEmpty().trim()
    if (clientToServer.isBlank() && serverToClient.isBlank()) {
        return "-"
    }
    if (clientToServer == serverToClient) {
        return clientToServer
    }
    return "C2S: ${clientToServer.ifBlank { "-" }} / S2C: ${serverToClient.ifBlank { "-" }}"
}

internal fun sshProxyValueDisplay(
    proxy: SshClients.ConnectionProxyInfo,
    hop: SshClients.ConnectionHop = SshClients.ConnectionHop.Direct,
): String {
    if (proxy.active) {
        return I18n.getString(
            "termora.visual-window.connection-information.proxy-active",
            proxy.configuredType.name,
            sshEndpointDisplay(proxy.host, proxy.port, proxy.username),
        )
    }
    return when (proxy.bypassReason) {
        SshClients.ProxyBypassReason.JumpHostForwarding -> I18n.getString(
            "termora.visual-window.connection-information.proxy-bypassed-by-jump",
            hop.viaJumpHost.orEmpty(),
            proxy.configuredType.name,
            sshEndpointDisplay(proxy.host, proxy.port, proxy.username),
        )

        SshClients.ProxyBypassReason.LoopbackTarget -> I18n.getString(
            "termora.visual-window.connection-information.proxy-bypassed-loopback",
            proxy.configuredType.name,
            sshEndpointDisplay(proxy.host, proxy.port, proxy.username),
        )

        null -> {
            val viaJumpHost = hop.viaJumpHost
            if (!viaJumpHost.isNullOrBlank()) {
                I18n.getString("termora.visual-window.connection-information.proxy-none-via-jump", viaJumpHost)
            } else {
                I18n.getString("termora.visual-window.connection-information.proxy-none-direct")
            }
        }
    }
}

internal fun activeSshChannelCount(session: ClientSession?): Int {
    val service = runCatching { session?.getService(ClientConnectionService::class.java) }.getOrNull() ?: return 0
    return service.channels.count { channel ->
        channel.isOpen && channel.getAttribute(SshSystemMonitor.INTERNAL_PROBE_CHANNEL) != true
    }
}

internal fun buildHopConnectionSnapshot(
    record: SshClients.ConnectionHopRecord,
    activeChannels: Int = activeSshChannelCount(record.session),
    forwardTarget: String? = null,
): SshHopConnectionSnapshot {
    val kex = runCatching { record.session.kexNegotiationResult }.getOrNull().orEmpty()
    val serverVersion = runCatching { record.session.serverVersion }.getOrNull().orEmpty().trim().ifBlank { "-" }
    val open = runCatching { record.session.isOpen }.getOrDefault(false)
    return SshHopConnectionSnapshot(
        hostName = record.hostName,
        targetHost = record.targetHost,
        targetPort = record.targetPort,
        username = record.username,
        serverVersion = serverVersion,
        keyExchange = kex[KexProposalOption.ALGORITHMS].orEmpty().trim().ifBlank { "-" },
        hostKeyType = kex[KexProposalOption.SERVERKEYS].orEmpty().trim().ifBlank { "-" },
        cipher = formatSshAlgorithmPair(kex[KexProposalOption.C2SENC], kex[KexProposalOption.S2CENC]),
        mac = formatSshAlgorithmPair(kex[KexProposalOption.C2SMAC], kex[KexProposalOption.S2CMAC]),
        compression = formatSshAlgorithmPair(kex[KexProposalOption.C2SCOMP], kex[KexProposalOption.S2CCOMP]),
        hop = record.hop,
        proxy = record.proxy,
        localForwardAddress = record.localForwardAddress,
        forwardTarget = forwardTarget,
        activeChannels = if (open) activeChannels else 0,
        open = open,
    )
}

internal fun buildPendingConnectionSnapshot(
    host: Host,
    state: SshConnectionState = SshConnectionState.Connecting,
): SshConnectionInfoSnapshot {
    val hop = SshClients.connectionHopForIndex(0, 0, host, null)
    return SshConnectionInfoSnapshot(
        state = state,
        target = SshHopConnectionSnapshot(
            hostName = host.name,
            targetHost = host.host,
            targetPort = host.port,
            username = host.username,
            serverVersion = "-",
            keyExchange = "-",
            hostKeyType = "-",
            cipher = "-",
            mac = "-",
            compression = "-",
            hop = hop,
            proxy = SshClients.resolveConnectionProxy(host, host.host, viaJumpHost = false),
            activeChannels = 0,
            open = false,
        ),
        jumpHops = emptyList(),
        sharedSessions = 0,
    )
}

internal fun buildLiveConnectionSnapshot(host: Host, session: ClientSession): SshConnectionInfoSnapshot {
    val chain = runCatching { session.getAttribute(SshClients.CONNECTION_CHAIN_KEY) }.getOrNull()
    val targetSnapshot: SshHopConnectionSnapshot
    val jumpSnapshots: List<SshHopConnectionSnapshot>
    if (chain != null) {
        jumpSnapshots = chain.jumpHops.mapIndexed { index, record ->
            val next = chain.jumpHops.getOrNull(index + 1) ?: chain.target
            val forwardTarget = sshEndpointDisplay(next.targetHost, next.targetPort)
            buildHopConnectionSnapshot(record, forwardTarget = forwardTarget)
        }
        targetSnapshot = buildHopConnectionSnapshot(chain.target)
    } else {
        val fallbackRecord = SshClients.ConnectionHopRecord(
            hostName = host.name,
            targetHost = host.host,
            targetPort = host.port,
            username = runCatching { session.username }.getOrNull().orEmpty().ifBlank { host.username },
            hop = SshClients.connectionHopForIndex(0, 0, host, null),
            proxy = SshClients.resolveConnectionProxy(host, host.host, viaJumpHost = false),
            session = session,
        )
        jumpSnapshots = emptyList()
        targetSnapshot = buildHopConnectionSnapshot(fallbackRecord)
    }

    val open = runCatching { session.isOpen }.getOrDefault(false)
    val shared = if (open) SshSessionPool.referenceCount(session).coerceAtLeast(1) else 0
    return SshConnectionInfoSnapshot(
        state = if (open) SshConnectionState.Connected else SshConnectionState.Disconnected,
        target = targetSnapshot,
        jumpHops = jumpSnapshots,
        sharedSessions = shared,
    )
}

internal fun buildConnectionInfoRows(snapshot: SshConnectionInfoSnapshot): List<SshConnectionInfoRow> {
    val target = snapshot.target
    val rows = mutableListOf<SshConnectionInfoRow>()
    rows += SshConnectionInfoRow(
        I18n.getString("termora.visual-window.connection-information.target"),
        formatHostDisplay(target.hostName, target.targetHost, target.targetPort, target.username),
    )
    rows += SshConnectionInfoRow(
        I18n.getString("termora.visual-window.connection-information.server-version"),
        target.serverVersion,
    )
    rows += SshConnectionInfoRow(
        I18n.getString("termora.new-host.ssh.key-exchange"),
        target.keyExchange,
    )
    rows += SshConnectionInfoRow(
        I18n.getString("termora.new-host.ssh.host-key"),
        target.hostKeyType,
    )
    rows += SshConnectionInfoRow(
        I18n.getString("termora.new-host.ssh.cipher"),
        target.cipher,
    )
    rows += SshConnectionInfoRow(
        I18n.getString("termora.new-host.ssh.mac"),
        target.mac,
    )
    rows += SshConnectionInfoRow(
        I18n.getString("termora.new-host.ssh.compression"),
        target.compression,
    )
    rows += SshConnectionInfoRow(
        I18n.getString("termora.visual-window.connection-information.sessions"),
        if (snapshot.jumpHops.isEmpty()) {
            I18n.getString(
                "termora.visual-window.connection-information.sessions-value",
                snapshot.sharedSessions.toString(),
                target.activeChannels.toString(),
            )
        } else {
            I18n.getString(
                "termora.visual-window.connection-information.sessions-value-with-jumps",
                snapshot.sharedSessions.toString(),
                target.activeChannels.toString(),
                (1 + snapshot.jumpHops.size).toString(),
            )
        },
    )
    rows += SshConnectionInfoRow(
        I18n.getString("termora.visual-window.connection-information.proxy"),
        sshProxyValueDisplay(target.proxy, target.hop),
    )
    rows += SshConnectionInfoRow(
        I18n.getString("termora.visual-window.connection-information.jump-hosts"),
        if (snapshot.jumpHops.isEmpty()) {
            I18n.getString("termora.visual-window.connection-information.jump-hosts-none")
        } else {
            val names = snapshot.jumpHops.joinToString(" → ") {
                it.hostName.ifBlank { sshEndpointDisplay(it.targetHost, it.targetPort) }
            }
            I18n.getString(
                "termora.visual-window.connection-information.jump-hosts-summary",
                snapshot.jumpHops.size.toString(),
                names,
            )
        },
    )

    for (jump in snapshot.jumpHops) {
        val label = if (jump.hop.jumpTotal > 1 && jump.hop.jumpIndex > 0) {
            I18n.getString(
                "termora.ssh.connection.jump-prefix-indexed",
                jump.hop.jumpIndex.toString(),
                jump.hop.jumpTotal.toString(),
            )
        } else {
            I18n.getString("termora.ssh.connection.jump-prefix")
        }
        rows += SshConnectionInfoRow(
            label = label,
            value = formatHostDisplay(jump.hostName, jump.targetHost, jump.targetPort, jump.username),
            isSectionHeader = true,
        )
        rows += SshConnectionInfoRow(
            I18n.getString("termora.visual-window.connection-information.status"),
            I18n.getString(
                if (jump.open) {
                    "termora.visual-window.connection-information.state.connected"
                } else {
                    "termora.visual-window.connection-information.state.disconnected"
                }
            ),
        )
        rows += SshConnectionInfoRow(
            I18n.getString("termora.visual-window.connection-information.server-version"),
            jump.serverVersion,
        )
        rows += SshConnectionInfoRow(
            I18n.getString("termora.visual-window.connection-information.proxy"),
            sshProxyValueDisplay(jump.proxy, jump.hop),
        )
        if (!jump.localForwardAddress.isNullOrBlank() && !jump.forwardTarget.isNullOrBlank()) {
            rows += SshConnectionInfoRow(
                I18n.getString("termora.visual-window.connection-information.port-forwarding"),
                "${jump.localForwardAddress} → ${jump.forwardTarget}",
            )
        }
        rows += SshConnectionInfoRow(
            I18n.getString("termora.new-host.ssh.key-exchange"),
            jump.keyExchange,
        )
        rows += SshConnectionInfoRow(
            I18n.getString("termora.new-host.ssh.host-key"),
            jump.hostKeyType,
        )
        rows += SshConnectionInfoRow(
            I18n.getString("termora.new-host.ssh.cipher"),
            jump.cipher,
        )
        rows += SshConnectionInfoRow(
            I18n.getString("termora.new-host.ssh.mac"),
            jump.mac,
        )
        rows += SshConnectionInfoRow(
            I18n.getString("termora.new-host.ssh.compression"),
            jump.compression,
        )
        rows += SshConnectionInfoRow(
            I18n.getString("termora.visual-window.connection-information.active-channels"),
            jump.activeChannels.toString(),
        )
    }

    return rows
}

internal fun formatConnectionInfoText(snapshot: SshConnectionInfoSnapshot): String {
    val lines = mutableListOf<String>()
    for (row in buildConnectionInfoRows(snapshot)) {
        if (row.isSectionHeader) {
            if (lines.isNotEmpty()) {
                lines += ""
            }
            lines += "[${row.label}] ${row.value}"
        } else {
            lines += "${row.label}: ${row.value}"
        }
    }
    return lines.joinToString("\n")
}

private fun formatHostDisplay(hostName: String, targetHost: String, targetPort: Int, username: String): String {
    if (targetHost.isBlank()) {
        return hostName.ifBlank { "-" }
    }
    val endpoint = sshEndpointDisplay(targetHost, targetPort, username.ifBlank { null })
    return if (hostName.isNotBlank() && hostName != targetHost && hostName != endpoint) {
        "$hostName ($endpoint)"
    } else {
        endpoint
    }
}

package app.termora.plugin.internal.ssh

import app.termora.Host
import app.termora.HostManager
import app.termora.I18n
import app.termora.ProxyType
import app.termora.database.DatabaseManager
import org.apache.sshd.client.SshClient
import org.apache.sshd.client.session.ClientSession
import org.apache.sshd.common.kex.KexProposalOption
import java.awt.Window

internal enum class SshTestStepStatus {
    Success,
    Failed,
    Skipped,
}

internal data class SshTestAlgorithmSummary(
    val keyExchange: String,
    val hostKey: String,
    val cipher: String,
    val mac: String,
    val compression: String,
)

internal data class SshTestStep(
    val title: String,
    val detail: String,
    val status: SshTestStepStatus,
    val durationMs: Long? = null,
    val error: String? = null,
    val hint: String? = null,
    val algorithms: SshTestAlgorithmSummary? = null,
)

internal data class SshTestHopReport(
    val isJumpHost: Boolean,
    val jumpIndex: Int,
    val jumpTotal: Int,
    val hostName: String,
    val endpoint: String,
    val proxyTag: String? = null,
    val status: SshTestStepStatus,
    val durationMs: Long? = null,
    val steps: List<SshTestStep>,
)

internal data class SshConnectionTestReport(
    val success: Boolean,
    val targetName: String,
    val targetEndpoint: String,
    val totalDurationMs: Long,
    val summaryError: String? = null,
    val hops: List<SshTestHopReport>,
)

internal fun runSshConnectionTest(
    host: Host,
    owner: Window? = null,
    clientFactory: (Host, Window?) -> SshClient = { h, w ->
        if (w != null) SshClients.openClient(h, w) else SshClients.openClient(h)
    },
    jumpHostResolver: (String) -> Host? = ::resolveSshJumpHost,
): SshConnectionTestReport {
    val plannedJumpHosts = host.options.jumpHosts.mapNotNull(jumpHostResolver)
    val recorder = SshConnectionTestReportRecorder(host, plannedJumpHosts)
    var client: SshClient? = null
    var session: ClientSession? = null
    return try {
        client = clientFactory(host, owner)
        session = SshClients.openSessionWithJumpHostResolver(
            host,
            client,
            recorder,
            jumpHostResolver,
            promptOnAuthFailure = false,
        )
        recorder.buildSucceeded(session.getAttribute(SshClients.CONNECTION_CHAIN_KEY))
    } catch (e: Exception) {
        recorder.buildFailed(e)
    } finally {
        runCatching { session?.close() }
        runCatching { client?.close() }
    }
}

private fun resolveSshJumpHost(id: String): Host? {
    if (id.isBlank() || DatabaseManager.getInstanceOrNull() == null) return null
    return HostManager.getInstance().getHost(id)
}

internal class SshConnectionTestReportRecorder(
    private val targetHost: Host,
    jumpHosts: List<Host>,
    private val clockNanos: () -> Long = System::nanoTime,
) : SshClients.ConnectionProgressListener {

    private class HopState(
        val plannedHost: Host,
        val isJumpHost: Boolean,
        val jumpIndex: Int,
        val jumpTotal: Int,
    ) {
        var started = false
        var session: ClientSession? = null
        var startedAtNanos: Long? = null
        var endedAtNanos: Long? = null
        var proxyInfo: SshClients.ConnectionProxyInfo? = null
        var viaJumpHost: String? = null
        var transportConnectedAtNanos: Long? = null
        var serverIdentifiedAtNanos: Long? = null
        var serverVersion: String? = null
        var algorithmsNegotiatedAtNanos: Long? = null
        var algorithms: SshTestAlgorithmSummary? = null
        var kexFailureError: Throwable? = null
        var authenticatingAtNanos: Long? = null
        var authMethod: String? = null
        var authUsername: String? = null
        var authenticatedAtNanos: Long? = null
        var forwardingStartedAtNanos: Long? = null
        var forwardingEndedAtNanos: Long? = null
        var forwardingCompleted = false
        var forwardTarget: String? = null
        var localForwardAddress: String? = null

        fun resetForAttempt(nowNanos: Long) {
            started = true
            session = null
            startedAtNanos = nowNanos
            endedAtNanos = null
            proxyInfo = null
            viaJumpHost = null
            transportConnectedAtNanos = null
            serverIdentifiedAtNanos = null
            serverVersion = null
            algorithmsNegotiatedAtNanos = null
            algorithms = null
            kexFailureError = null
            authenticatingAtNanos = null
            authMethod = null
            authUsername = null
            authenticatedAtNanos = null
            forwardingStartedAtNanos = null
            forwardingEndedAtNanos = null
            forwardingCompleted = false
            forwardTarget = null
            localForwardAddress = null
        }
    }

    private val testStartedAtNanos = clockNanos()
    private val hopStates: List<HopState> = buildList {
        val jumpTotal = jumpHosts.size
        jumpHosts.forEachIndexed { index, jump ->
            add(HopState(jump, isJumpHost = true, jumpIndex = index + 1, jumpTotal = jumpTotal))
        }
        add(HopState(targetHost, isJumpHost = false, jumpIndex = 0, jumpTotal = jumpTotal))
    }
    private var activeIndex = -1

    override fun onProgress(progress: SshClients.ConnectionProgress) {
        val now = clockNanos()
        val hop = progress.hop
        val index = if (hop.isJumpHost) {
            (hop.jumpIndex - 1).takeIf { it in 0 until hopStates.size - 1 } ?: return
        } else {
            hopStates.lastIndex
        }
        val state = hopStates[index]

        when (progress.stage) {
            SshClients.ConnectionStage.Connecting -> {
                if (activeIndex in 0 until index) {
                    val prev = hopStates[activeIndex]
                    if (prev.forwardingStartedAtNanos != null && !prev.forwardingCompleted) {
                        prev.forwardingCompleted = true
                        prev.forwardingEndedAtNanos = now
                        prev.endedAtNanos = now
                    }
                }
                activeIndex = index
                state.resetForAttempt(now)
                state.viaJumpHost = hop.viaJumpHost
                state.proxyInfo = progress.proxy ?: SshClients.resolveConnectionProxy(
                    progress.host,
                    progress.host.host,
                    hop.viaJumpHost != null,
                )
            }

            SshClients.ConnectionStage.TransportConnected -> {
                if (state.transportConnectedAtNanos == null) {
                    state.transportConnectedAtNanos = now
                }
            }

            SshClients.ConnectionStage.ServerIdentified -> {
                if (state.serverIdentifiedAtNanos == null) {
                    state.serverIdentifiedAtNanos = now
                }
                progress.session?.let { state.session = it }
                state.serverVersion = progress.session?.serverVersion?.trim()?.takeIf { it.isNotBlank() }
            }

            SshClients.ConnectionStage.AlgorithmsNegotiated -> {
                progress.session?.let { state.session = it }
                state.algorithmsNegotiatedAtNanos = now
                state.algorithms = progress.algorithms?.toAlgorithmSummary()
            }

            SshClients.ConnectionStage.KeyExchangeFailed -> {
                if (state.kexFailureError == null) {
                    state.kexFailureError = progress.error
                }
            }

            SshClients.ConnectionStage.Authenticating -> {
                progress.session?.let { state.session = it }
                state.authenticatingAtNanos = now
                state.authMethod = sshAuthenticationMethodName(progress.host.authentication.type)
                state.authUsername = progress.host.username
            }

            SshClients.ConnectionStage.Authenticated -> {
                state.authenticatedAtNanos = now
                if (!state.isJumpHost) {
                    state.endedAtNanos = now
                }
            }

            SshClients.ConnectionStage.JumpForwarding -> {
                state.forwardingStartedAtNanos = now
                state.forwardTarget = progress.forwardTarget
            }

            SshClients.ConnectionStage.ClientAlgorithmsOffered,
            SshClients.ConnectionStage.ServerAlgorithmsOffered,
            SshClients.ConnectionStage.AlgorithmWarning,
            SshClients.ConnectionStage.AgentSigning,
            SshClients.ConnectionStage.SecurityKeySigning -> Unit
        }
    }

    fun buildSucceeded(chainInfo: SshClients.ConnectionChainInfo?): SshConnectionTestReport {
        val finishedAt = clockNanos()
        if (chainInfo != null) {
            chainInfo.jumpHops.forEachIndexed { index, record ->
                hopStates.getOrNull(index)?.let { state ->
                    state.localForwardAddress = record.localForwardAddress
                }
            }
        }
        val targetState = hopStates.last()
        if (targetState.endedAtNanos == null) {
            targetState.endedAtNanos = finishedAt
        }
        val hopReports = hopStates.mapIndexed { index, state ->
            buildHopReport(state, isFailedHop = false, failure = null, failedAtNanos = finishedAt, isPreStartFailure = false, hopListIndex = index)
        }
        return SshConnectionTestReport(
            success = true,
            targetName = targetHost.name,
            targetEndpoint = sshEndpointDisplay(targetHost.host, targetHost.port, targetHost.username),
            totalDurationMs = elapsedMs(testStartedAtNanos, finishedAt) ?: 0L,
            summaryError = null,
            hops = hopReports,
        )
    }

    fun buildFailed(error: Throwable): SshConnectionTestReport {
        val finishedAt = clockNanos()
        val isPreStartFailure = activeIndex < 0
        val failedIndex = if (isPreStartFailure) 0 else activeIndex
        val hopReports = hopStates.mapIndexed { index, state ->
            when {
                index < failedIndex -> buildHopReport(
                    state = state,
                    isFailedHop = false,
                    failure = null,
                    failedAtNanos = finishedAt,
                    isPreStartFailure = false,
                    hopListIndex = index,
                )

                index == failedIndex -> buildHopReport(
                    state = state,
                    isFailedHop = true,
                    failure = error,
                    failedAtNanos = finishedAt,
                    isPreStartFailure = isPreStartFailure,
                    hopListIndex = index,
                )

                else -> buildSkippedHopReport(state)
            }
        }
        val failedHop = hopStates[failedIndex]
        val rootError = failedHop.kexFailureError ?: error
        return SshConnectionTestReport(
            success = false,
            targetName = targetHost.name,
            targetEndpoint = sshEndpointDisplay(targetHost.host, targetHost.port, targetHost.username),
            totalDurationMs = elapsedMs(testStartedAtNanos, finishedAt) ?: 0L,
            summaryError = formatFailureMessage(rootError),
            hops = hopReports,
        )
    }

    private fun buildSkippedHopReport(state: HopState): SshTestHopReport {
        val host = state.plannedHost
        return SshTestHopReport(
            isJumpHost = state.isJumpHost,
            jumpIndex = state.jumpIndex,
            jumpTotal = state.jumpTotal,
            hostName = host.name,
            endpoint = sshEndpointDisplay(host.host, host.port, host.username),
            proxyTag = null,
            status = SshTestStepStatus.Skipped,
            durationMs = null,
            steps = emptyList(),
        )
    }

    private fun buildHopReport(
        state: HopState,
        isFailedHop: Boolean,
        failure: Throwable?,
        failedAtNanos: Long,
        isPreStartFailure: Boolean,
        hopListIndex: Int,
    ): SshTestHopReport {
        val host = state.plannedHost
        val targetDisplay = sshEndpointDisplay(host.host, host.port)
        val fullEndpoint = sshEndpointDisplay(host.host, host.port, host.username)
        val proxyInfo = state.proxyInfo ?: SshClients.resolveConnectionProxy(
            host,
            host.host,
            viaJumpHost = hopListIndex > 0,
        )
        val hasProxyConfigured = proxyInfo.configuredType != ProxyType.No
        val hasActiveProxy = proxyInfo.active
        val skippedText = I18n.getString("termora.ssh.test-report.status.skipped")

        val steps = mutableListOf<SshTestStep>()
        var priorFailedOrSkipped = false

        // 1. 代理连接（仅配置了代理时展示）
        if (hasProxyConfigured) {
            val proxyEndpoint = sshEndpointDisplay(proxyInfo.host, proxyInfo.port, proxyInfo.username)
            if (hasActiveProxy) {
                val proxyDetail = "${proxyInfo.configuredType.name} $proxyEndpoint"
                val proxySucceeded = !isPreStartFailure && state.serverIdentifiedAtNanos != null
                if (proxySucceeded) {
                    steps += SshTestStep(
                        title = I18n.getString("termora.ssh.test-report.step.proxy"),
                        detail = proxyDetail,
                        status = SshTestStepStatus.Success,
                        durationMs = elapsedMs(state.startedAtNanos, state.transportConnectedAtNanos),
                    )
                } else if (isFailedHop) {
                    val cause = state.kexFailureError ?: failure
                    steps += SshTestStep(
                        title = I18n.getString("termora.ssh.test-report.step.proxy"),
                        detail = proxyDetail,
                        status = SshTestStepStatus.Failed,
                        durationMs = elapsedMs(state.startedAtNanos ?: testStartedAtNanos, failedAtNanos),
                        error = cause?.let(::formatFailureMessage),
                    )
                    priorFailedOrSkipped = true
                } else {
                    steps += SshTestStep(
                        title = I18n.getString("termora.ssh.test-report.step.proxy"),
                        detail = proxyDetail,
                        status = SshTestStepStatus.Skipped,
                    )
                    priorFailedOrSkipped = true
                }
            } else {
                val skipDetail = when (proxyInfo.bypassReason) {
                    SshClients.ProxyBypassReason.JumpHostForwarding -> I18n.getString(
                        "termora.ssh.test-report.detail.proxy-skipped-jump",
                        state.viaJumpHost.orEmpty(),
                        "${proxyInfo.configuredType.name} $proxyEndpoint",
                    )

                    SshClients.ProxyBypassReason.LoopbackTarget -> I18n.getString(
                        "termora.ssh.test-report.detail.proxy-skipped-loopback",
                        "${proxyInfo.configuredType.name} $proxyEndpoint",
                    )

                    null -> "${proxyInfo.configuredType.name} $proxyEndpoint"
                }
                steps += SshTestStep(
                    title = I18n.getString("termora.ssh.test-report.step.proxy"),
                    detail = skipDetail,
                    status = SshTestStepStatus.Skipped,
                )
            }
        }

        // 2. 建立连接
        val connectDetail = when {
            !state.viaJumpHost.isNullOrBlank() -> I18n.getString(
                "termora.ssh.test-report.detail.via-jump",
                state.viaJumpHost.orEmpty(),
                targetDisplay,
            )

            hasActiveProxy -> I18n.getString(
                "termora.ssh.test-report.detail.via-proxy",
                targetDisplay,
                proxyInfo.configuredType.name,
            )

            else -> targetDisplay
        }
        val connectReached = if (hasActiveProxy) {
            state.serverIdentifiedAtNanos != null
        } else {
            state.transportConnectedAtNanos != null || state.serverIdentifiedAtNanos != null
        }
        when {
            priorFailedOrSkipped -> {
                steps += SshTestStep(
                    title = I18n.getString("termora.ssh.test-report.step.connect"),
                    detail = skippedText,
                    status = SshTestStepStatus.Skipped,
                )
            }

            !isPreStartFailure && connectReached -> {
                val connectDuration = if (hasActiveProxy) {
                    elapsedMs(state.transportConnectedAtNanos, state.serverIdentifiedAtNanos)
                } else {
                    elapsedMs(state.startedAtNanos, state.transportConnectedAtNanos ?: state.serverIdentifiedAtNanos)
                }
                steps += SshTestStep(
                    title = I18n.getString("termora.ssh.test-report.step.connect"),
                    detail = connectDetail,
                    status = SshTestStepStatus.Success,
                    durationMs = connectDuration,
                )
            }

            isFailedHop -> {
                val cause = state.kexFailureError ?: failure
                steps += SshTestStep(
                    title = I18n.getString("termora.ssh.test-report.step.connect"),
                    detail = connectDetail,
                    status = SshTestStepStatus.Failed,
                    durationMs = elapsedMs(state.startedAtNanos ?: testStartedAtNanos, failedAtNanos),
                    error = cause?.let(::formatFailureMessage),
                )
                priorFailedOrSkipped = true
            }

            else -> {
                steps += SshTestStep(
                    title = I18n.getString("termora.ssh.test-report.step.connect"),
                    detail = skippedText,
                    status = SshTestStepStatus.Skipped,
                )
                priorFailedOrSkipped = true
            }
        }

        // 3. SSH 握手与协商
        val connectEndAt = if (hasActiveProxy) {
            state.serverIdentifiedAtNanos
        } else {
            state.transportConnectedAtNanos ?: state.serverIdentifiedAtNanos
        }
        val handshakeSucceeded = !priorFailedOrSkipped && (
                state.authenticatingAtNanos != null ||
                        state.authenticatedAtNanos != null ||
                        state.forwardingStartedAtNanos != null ||
                        (!isFailedHop && state.algorithmsNegotiatedAtNanos != null)
                )
        val handshakeEndAt = state.algorithmsNegotiatedAtNanos ?: state.authenticatingAtNanos ?: state.authenticatedAtNanos
        when {
            priorFailedOrSkipped -> {
                steps += SshTestStep(
                    title = I18n.getString("termora.ssh.test-report.step.handshake"),
                    detail = skippedText,
                    status = SshTestStepStatus.Skipped,
                )
            }

            handshakeSucceeded -> {
                val versionDetail = state.serverVersion ?: I18n.getString("termora.ssh.connection.server-identified")
                steps += SshTestStep(
                    title = I18n.getString("termora.ssh.test-report.step.handshake"),
                    detail = versionDetail,
                    status = SshTestStepStatus.Success,
                    durationMs = elapsedMs(connectEndAt, handshakeEndAt),
                    algorithms = state.algorithms,
                )
            }

            isFailedHop -> {
                val cause = state.kexFailureError ?: failure
                val versionDetail = state.serverVersion ?: I18n.getString("termora.ssh.connection.server-identified")
                steps += SshTestStep(
                    title = I18n.getString("termora.ssh.test-report.step.handshake"),
                    detail = versionDetail,
                    status = SshTestStepStatus.Failed,
                    durationMs = elapsedMs(connectEndAt ?: state.startedAtNanos, failedAtNanos),
                    error = cause?.let(::formatFailureMessage),
                    algorithms = state.algorithms,
                )
                priorFailedOrSkipped = true
            }

            else -> {
                steps += SshTestStep(
                    title = I18n.getString("termora.ssh.test-report.step.handshake"),
                    detail = skippedText,
                    status = SshTestStepStatus.Skipped,
                )
                priorFailedOrSkipped = true
            }
        }

        // 4. 身份认证
        val authMethod = state.authMethod ?: sshAuthenticationMethodName(host.authentication.type)
        val authUser = state.authUsername?.takeIf { it.isNotBlank() } ?: host.username
        val authDetail = if (authUser.isNotBlank()) "$authMethod · $authUser" else authMethod
        val authSucceeded = !priorFailedOrSkipped &&
                (state.authenticatedAtNanos != null || state.forwardingStartedAtNanos != null)
        when {
            priorFailedOrSkipped -> {
                steps += SshTestStep(
                    title = I18n.getString("termora.ssh.test-report.step.auth"),
                    detail = skippedText,
                    status = SshTestStepStatus.Skipped,
                )
            }

            authSucceeded -> {
                steps += SshTestStep(
                    title = I18n.getString("termora.ssh.test-report.step.auth"),
                    detail = authDetail,
                    status = SshTestStepStatus.Success,
                    durationMs = elapsedMs(state.authenticatingAtNanos ?: handshakeEndAt, state.authenticatedAtNanos),
                )
            }

            isFailedHop -> {
                val serverMethods = state.session?.getAttribute(SshClients.SERVER_AUTH_METHODS_KEY)
                    ?.takeIf { it.isNotEmpty() }
                val hint = serverMethods?.let {
                    I18n.getString("termora.ssh.test-report.auth.server-methods", it.joinToString(", "))
                }
                steps += SshTestStep(
                    title = I18n.getString("termora.ssh.test-report.step.auth"),
                    detail = authDetail,
                    status = SshTestStepStatus.Failed,
                    durationMs = elapsedMs(state.authenticatingAtNanos ?: handshakeEndAt, failedAtNanos),
                    error = failure?.let(::formatFailureMessage),
                    hint = hint,
                )
                priorFailedOrSkipped = true
            }

            else -> {
                steps += SshTestStep(
                    title = I18n.getString("termora.ssh.test-report.step.auth"),
                    detail = skippedText,
                    status = SshTestStepStatus.Skipped,
                )
                priorFailedOrSkipped = true
            }
        }

        // 5. 端口转发（仅跳板机展示）
        if (state.isJumpHost) {
            val forwardTarget = state.forwardTarget
            val forwardDetail = when {
                !state.localForwardAddress.isNullOrBlank() && !forwardTarget.isNullOrBlank() ->
                    "${state.localForwardAddress} → $forwardTarget"

                !forwardTarget.isNullOrBlank() -> "→ $forwardTarget"
                else -> skippedText
            }
            when {
                priorFailedOrSkipped -> {
                    steps += SshTestStep(
                        title = I18n.getString("termora.ssh.test-report.step.forwarding"),
                        detail = skippedText,
                        status = SshTestStepStatus.Skipped,
                    )
                }

                state.forwardingCompleted || (!isFailedHop && state.forwardingStartedAtNanos != null) -> {
                    steps += SshTestStep(
                        title = I18n.getString("termora.ssh.test-report.step.forwarding"),
                        detail = forwardDetail,
                        status = SshTestStepStatus.Success,
                        durationMs = elapsedMs(
                            state.forwardingStartedAtNanos ?: state.authenticatedAtNanos,
                            state.forwardingEndedAtNanos ?: state.endedAtNanos,
                        ),
                    )
                }

                isFailedHop -> {
                    steps += SshTestStep(
                        title = I18n.getString("termora.ssh.test-report.step.forwarding"),
                        detail = forwardDetail,
                        status = SshTestStepStatus.Failed,
                        durationMs = elapsedMs(state.forwardingStartedAtNanos ?: state.authenticatedAtNanos, failedAtNanos),
                        error = failure?.let(::formatFailureMessage),
                    )
                }

                else -> {
                    steps += SshTestStep(
                        title = I18n.getString("termora.ssh.test-report.step.forwarding"),
                        detail = skippedText,
                        status = SshTestStepStatus.Skipped,
                    )
                }
            }
        }

        val hopStatus = if (isFailedHop) SshTestStepStatus.Failed else SshTestStepStatus.Success
        val hopEndNanos = if (isFailedHop) failedAtNanos else (state.endedAtNanos ?: failedAtNanos)
        val hopDurationMs = elapsedMs(state.startedAtNanos ?: testStartedAtNanos, hopEndNanos)

        return SshTestHopReport(
            isJumpHost = state.isJumpHost,
            jumpIndex = state.jumpIndex,
            jumpTotal = state.jumpTotal,
            hostName = host.name,
            endpoint = fullEndpoint,
            proxyTag = if (hasActiveProxy) proxyInfo.configuredType.name else null,
            status = hopStatus,
            durationMs = hopDurationMs,
            steps = steps,
        )
    }

    private fun Map<KexProposalOption, String>.toAlgorithmSummary(): SshTestAlgorithmSummary {
        return SshTestAlgorithmSummary(
            keyExchange = this[KexProposalOption.ALGORITHMS].orEmpty().trim().ifBlank { "-" },
            hostKey = this[KexProposalOption.SERVERKEYS].orEmpty().trim().ifBlank { "-" },
            cipher = formatSshAlgorithmPair(this[KexProposalOption.C2SENC], this[KexProposalOption.S2CENC]),
            mac = formatSshAlgorithmPair(this[KexProposalOption.C2SMAC], this[KexProposalOption.S2CMAC]),
            compression = formatSshAlgorithmPair(this[KexProposalOption.C2SCOMP], this[KexProposalOption.S2CCOMP]),
        )
    }

    private fun formatFailureMessage(error: Throwable): String {
        val root = generateSequence(error) { it.cause }.last()
        val msg = root.message?.trim()?.takeIf { it.isNotEmpty() }
            ?: error.message?.trim()?.takeIf { it.isNotEmpty() }
        return if (msg != null) "${root.javaClass.simpleName}: $msg" else root.javaClass.simpleName
    }

    private fun elapsedMs(startNanos: Long?, endNanos: Long?): Long? {
        if (startNanos == null || endNanos == null) return null
        return ((endNanos - startNanos).coerceAtLeast(0L)) / 1_000_000L
    }
}

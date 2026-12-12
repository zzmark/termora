package app.termora.plugin.internal.ssh

import org.eclipse.jgit.internal.transport.sshd.agent.connector.PageantConnector
import org.eclipse.jgit.internal.transport.sshd.agent.connector.UnixDomainSocketConnector
import org.junit.jupiter.api.DisplayName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SshAgentConfigurationTest {

    /**
     * 验证非 Windows 平台上不会把系统默认 `SSH_AUTH_SOCK` 占位值持久化到共享配置中，避免覆盖其它平台端。
     */
    @Test
    @DisplayName("SSH Agent-非 Windows 平台不持久化默认 SSH_AUTH_SOCK")
    fun testMacOsDoesNotPersistSshAuthSock() {
        assertEquals(
            String(),
            SshAgentConfiguration.persistedValue(
                UnixDomainSocketConnector.DESCRIPTOR.identityAgent,
                isWindows = false,
            ),
        )
    }

    /**
     * 验证在 Windows 上读取到同步过来的 Unix 默认值时，解析结果返回 null 以回退到 Windows 系统默认代理。
     */
    @Test
    @DisplayName("SSH Agent-Windows 忽略旧版 Unix 默认值并回退系统默认")
    fun testLegacyUnixValueFallsBackToWindowsDefault() {
        assertNull(
            SshAgentConfiguration.resolve(
                UnixDomainSocketConnector.DESCRIPTOR.identityAgent,
                isWindows = true,
                isMacOS = false,
            )
        )
    }

    /**
     * 验证在 macOS 上读取到同步过来的 Pageant 端点时，解析结果返回 null 以回退到 Unix 默认逻辑。
     */
    @Test
    @DisplayName("SSH Agent-Unix 忽略 Windows Pageant 值并回退系统默认")
    fun testLegacyWindowsValueFallsBackToUnixDefault() {
        assertNull(
            SshAgentConfiguration.resolve(
                PageantConnector.DESCRIPTOR.identityAgent,
                isWindows = false,
                isMacOS = true,
            )
        )
    }

    /**
     * 验证在 macOS 上没有兼容的显式配置与全局默认时，自动优先采用应用内建的特殊 Agent socket。
     */
    @Test
    @DisplayName("SSH Agent-macOS 存在内建专用 Socket 时优先选用")
    fun testMacOsSpecialSocketHasPriorityOverIncompatibleEndpoint() {
        assertEquals(
            "/tmp/termora-agent.sock",
            SshAgentConfiguration.resolve(
                PageantConnector.DESCRIPTOR.identityAgent,
                isWindows = false,
                isMacOS = true,
                specialMacSocket = "/tmp/termora-agent.sock",
            )
        )
    }

    /**
     * 验证 Windows 端点识别同时兼容正斜杠、反斜杠、大小写混合命名管道与 Pageant 标识。
     */
    @Test
    @DisplayName("SSH Agent-Windows 兼容正斜杠与大小写混合命名管道")
    fun testWindowsAcceptsForwardSlashAndMixedCaseEndpoints() {
        for (endpoint in listOf("//./pipe/openssh-ssh-agent", "\\\\.\\PIPE\\openssh-ssh-agent", "\\\\.\\Pageant")) {
            assertEquals(
                endpoint,
                SshAgentConfiguration.resolve(endpoint, isWindows = true, isMacOS = false),
                endpoint,
            )
        }
    }

    /**
     * 验证 Unix/macOS 识别并拒绝正斜杠写法的 Windows 命名管道，防止误把其当作本地路径传给连接器。
     */
    @Test
    @DisplayName("SSH Agent-Unix 拒绝正斜杠写法的 Windows 命名管道")
    fun testUnixRejectsForwardSlashWindowsPipe() {
        assertNull(
            SshAgentConfiguration.resolve(
                "//./pipe/openssh-ssh-agent",
                isWindows = false,
                isMacOS = true,
            )
        )
    }

    /**
     * 验证自定义 Unix domain socket 路径在 Unix 端保留并在 Windows 端被过滤回退。
     */
    @Test
    @DisplayName("SSH Agent-自定义 Unix Socket 在本平台保留且在 Windows 被忽略")
    fun testCustomUnixSocketPreservedOnUnixAndRejectedOnWindows() {
        assertEquals(
            "/tmp/custom-agent.sock",
            SshAgentConfiguration.resolve(
                "/tmp/custom-agent.sock",
                isWindows = false,
                isMacOS = true,
            )
        )
        assertNull(
            SshAgentConfiguration.resolve(
                "/tmp/custom-agent.sock",
                isWindows = true,
                isMacOS = false,
            )
        )
    }

    /**
     * 验证三层解析优先级（主机显式值 > 本平台全局设置 > macOS 专用 Socket > 系统默认）以及跨平台不兼容值自动跳过机制。
     */
    @Test
    @DisplayName("SSH Agent-按主机设置、全局默认与系统顺序三层解析")
    fun testThreeLayerPriorityPrefersHostThenSettingsThenMacSocketThenSystemDefault() {
        assertEquals(
            "\\\\.\\pipe\\host-agent",
            SshAgentConfiguration.resolve(
                persistedValue = "\\\\.\\pipe\\host-agent",
                isWindows = true,
                isMacOS = false,
                defaultSettingValue = "\\\\.\\pipe\\settings-agent",
            ),
        )
        assertEquals(
            "\\\\.\\pipe\\settings-agent",
            SshAgentConfiguration.resolve(
                persistedValue = "",
                isWindows = true,
                isMacOS = false,
                defaultSettingValue = "\\\\.\\pipe\\settings-agent",
            ),
        )
        assertEquals(
            "/Users/mark/.1password/agent.sock",
            SshAgentConfiguration.resolve(
                persistedValue = "\\\\.\\pipe\\windows-only",
                isWindows = false,
                isMacOS = true,
                specialMacSocket = "/tmp/termora-agent.sock",
                defaultSettingValue = "/Users/mark/.1password/agent.sock",
            ),
        )
        assertEquals(
            "/tmp/termora-agent.sock",
            SshAgentConfiguration.resolve(
                persistedValue = "",
                isWindows = false,
                isMacOS = true,
                specialMacSocket = "/tmp/termora-agent.sock",
                defaultSettingValue = "",
            ),
        )
        assertNull(
            SshAgentConfiguration.resolve(
                persistedValue = "SSH_AUTH_SOCK",
                isWindows = false,
                isMacOS = false,
                defaultSettingValue = "\\\\.\\pipe\\windows-only",
            )
        )
    }

    /**
     * 验证在其他平台编辑并保存主机配置时，除非用户主动改过 SSH Agent 字段，否则原样保留不兼容的对端平台端点以免丢失同步配置。
     */
    @Test
    @DisplayName("SSH Agent-未主动修改时保存主机配置保留其它平台端点")
    fun testPersistedHostValuePreservesIncompatibleEndpointUnlessModified() {
        assertEquals(
            "\\\\.\\pipe\\openssh-ssh-agent",
            SshAgentConfiguration.persistedHostValue(
                selectedExplicitValue = "",
                userModified = false,
                originalPersistedValue = "\\\\.\\pipe\\openssh-ssh-agent",
                isWindows = false,
            ),
        )
        assertEquals(
            "",
            SshAgentConfiguration.persistedHostValue(
                selectedExplicitValue = "",
                userModified = true,
                originalPersistedValue = "\\\\.\\pipe\\openssh-ssh-agent",
                isWindows = false,
            ),
        )
        assertEquals(
            "/Users/mark/.1password/agent.sock",
            SshAgentConfiguration.persistedHostValue(
                selectedExplicitValue = "/Users/mark/.1password/agent.sock",
                userModified = true,
                originalPersistedValue = "\\\\.\\pipe\\openssh-ssh-agent",
                isWindows = false,
            ),
        )
    }

    /**
     * 验证持久化值过滤与有效默认值展示文本同时支持自定义 Unix socket 与 macOS 专用 socket 回退显示。
     */
    @Test
    @DisplayName("SSH Agent-持久化过滤与默认显示文本兼容自定义 Socket")
    fun testPersistedValueAndEffectiveDefaultDisplaySupportCustomUnixSocket() {
        assertEquals(
            "/Users/mark/.1password/agent.sock",
            SshAgentConfiguration.persistedValue("/Users/mark/.1password/agent.sock", isWindows = false),
        )
        assertEquals(
            "",
            SshAgentConfiguration.persistedValue("SSH_AUTH_SOCK", isWindows = false),
        )
        assertEquals(
            "/Users/mark/.1password/agent.sock",
            SshAgentConfiguration.effectiveDefaultDisplay(
                defaultSettingValue = "/Users/mark/.1password/agent.sock",
                isWindows = false,
                isMacOS = true,
                specialMacSocket = "/tmp/termora-agent.sock",
            ),
        )
        assertEquals(
            "/tmp/termora-agent.sock",
            SshAgentConfiguration.effectiveDefaultDisplay(
                defaultSettingValue = "\\\\.\\pipe\\incompatible",
                isWindows = false,
                isMacOS = true,
                specialMacSocket = "/tmp/termora-agent.sock",
            ),
        )
        assertNull(
            SshAgentConfiguration.effectiveDefaultDisplay(
                defaultSettingValue = "",
                isWindows = true,
                isMacOS = false,
            )
        )
    }
}

package app.termora

import org.apache.commons.lang3.LocaleUtils
import org.junit.jupiter.api.DisplayName
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class I18nTest {

    private val allBundles = listOf(
        "i18n/messages.properties",
        "i18n/messages_zh_CN.properties",
        "i18n/messages_zh_TW.properties",
        "i18n/messages_de_DE.properties",
        "i18n/messages_pt_BR.properties",
        "i18n/messages_ru_RU.properties",
    )

    private val coreBundles = listOf(
        "i18n/messages.properties",
        "i18n/messages_zh_CN.properties",
        "i18n/messages_zh_TW.properties",
    )

    /**
     * 验证简体中文 `ResourceBundle` 能正确解析并读取基础确认词条。
     */
    @Test
    @DisplayName("国际化-加载简体中文词库读取确认词条")
    fun testZhCnConfirmText() {
        val bundle = ResourceBundle.getBundle("i18n/messages", LocaleUtils.toLocale("zh_CN"))
        assertEquals("确认", bundle.getString("termora.confirm"))
    }

    /**
     * 验证繁体中文 `ResourceBundle` 能正确解析并读取基础确认词条。
     */
    @Test
    @DisplayName("国际化-加载繁体中文词库读取确认词条")
    fun testZhTwConfirmText() {
        val bundle = ResourceBundle.getBundle("i18n/messages", LocaleUtils.toLocale("zh_TW"))
        assertEquals("確定", bundle.getString("termora.confirm"))
    }

    /**
     * 验证德语 `ResourceBundle` 能正确解析并读取语言设置词条。
     */
    @Test
    @DisplayName("国际化-加载德语词库读取语言设置词条")
    fun testDeDeLanguageText() {
        val bundle = ResourceBundle.getBundle("i18n/messages", LocaleUtils.toLocale("de_DE"))
        assertEquals("Sprache", bundle.getString("termora.settings.appearance.language"))
    }

    /**
     * 直接读取全部 6 套 `.properties` 资源文件（不经过父级语言回落），校验 SSH 设置与 Agent 词条均已补齐且非空。
     */
    @Test
    @DisplayName("国际化-SSH 设置与算法词条在全部语言包中完整存在")
    fun testSshSettingsI18nKeysExistAcrossAllBundles() {
        val keys = listOf(
            "termora.new-host.ssh.customized-description-global",
            "termora.new-host.ssh.restore-upper-defaults",
            "termora.new-host.ssh.agent-default-with-value",
            "termora.new-host.ssh.agent-default-system",
            "termora.settings.ssh.agent-default",
            "termora.settings.ssh.agent-system-default",
            "termora.settings.ssh.agent-description",
            "termora.settings.ssh.algorithms-customized",
            "termora.settings.ssh.algorithms-customized-description",
        )
        assertKeysPresentInBundles(allBundles, keys)
    }

    /**
     * 校验 SSH 连接阶段与代理状态日志文案在默认与繁简体核心语言包中完整存在。
     */
    @Test
    @DisplayName("国际化-SSH 连接状态词条在默认与繁简体语言包中完整存在")
    fun testSshConnectionStatusI18nKeysExistAcrossCoreBundles() {
        val keys = listOf(
            "termora.ssh.connection.jump-prefix",
            "termora.ssh.connection.jump-prefix-indexed",
            "termora.ssh.connection.jump-forwarding",
            "termora.ssh.connection.proxy-active",
            "termora.ssh.connection.proxy-none-direct",
            "termora.ssh.connection.proxy-none-via-jump",
            "termora.ssh.connection.proxy-bypassed-by-jump",
            "termora.ssh.connection.proxy-bypassed-loopback",
        )
        assertKeysPresentInBundles(coreBundles, keys)
    }

    /**
     * 校验等待 SSH Agent 签名连接状态词条在全部 6 套语言包中完整存在，且简体中文文案精确匹配预期。
     */
    @Test
    @DisplayName("国际化-SSH Agent 等待签名词条在全部语言包中完整存在")
    fun testSshAgentSigningI18nKeyExistsAcrossAllBundles() {
        assertKeysPresentInBundles(allBundles, listOf("termora.ssh.connection.agent-signing"))
        val zhCn = ResourceBundle.getBundle("i18n/messages", LocaleUtils.toLocale("zh_CN"))
        assertEquals("正在等待 SSH Agent 签名", zhCn.getString("termora.ssh.connection.agent-signing"))
    }

    /**
     * 校验 FIDO2 安全密钥（连接状态、密钥管理器与设置状态面板）全部词条在全部 6 套语言包中完整存在。
     */
    @Test
    @DisplayName("国际化-FIDO2 安全密钥全部词条在全部语言包中完整存在")
    fun testFido2AndSkI18nKeysExistAcrossAllBundles() {
        val keys = listOf(
            "termora.ssh.connection.sk-signing",
            "termora.settings.ssh.fido2.title",
            "termora.settings.ssh.fido2.refresh",
            "termora.settings.ssh.fido2.checking",
            "termora.settings.ssh.fido2.algorithms",
            "termora.settings.ssh.fido2.operations",
            "termora.settings.ssh.fido2.empty",
            "termora.fido2.source.external-usb",
            "termora.fido2.source.windows-hello",
            "termora.fido2.source.mac-secure-enclave",
            "termora.fido2.status.available",
            "termora.fido2.status.unavailable",
            "termora.fido2.reason.os-version-too-low",
            "termora.fido2.reason.library-missing",
            "termora.fido2.reason.permission-denied",
            "termora.fido2.reason.hardware-unavailable",
            "termora.fido2.reason.unsupported-by-platform",
            "termora.fido2.reason.not-implemented",
            "termora.fido2.operation.enroll",
            "termora.fido2.operation.sign",
            "termora.fido2.operation.list-resident",
            "termora.fido2.operation.hmac-secret",
            "termora.keymgr.fido2.source",
            "termora.keymgr.fido2.application",
            "termora.keymgr.fido2.verify-required",
            "termora.keymgr.fido2.resident-key",
            "termora.keymgr.fido2.enrolling",
            "termora.keymgr.fido2.algorithm-unsupported",
            "termora.keymgr.fido2.no-source",
            "termora.keymgr.fido2.read-resident",
            "termora.keymgr.fido2.read-resident.title",
            "termora.keymgr.fido2.read-resident.load",
            "termora.keymgr.fido2.read-resident.loading",
            "termora.keymgr.fido2.read-resident.empty",
            "termora.keymgr.fido2.read-resident.select-hint",
            "termora.keymgr.fido2.export-platform-warning",
        )
        assertKeysPresentInBundles(allBundles, keys)
        val zhCn = ResourceBundle.getBundle("i18n/messages", LocaleUtils.toLocale("zh_CN"))
        assertEquals("正在等待安全密钥验证…", zhCn.getString("termora.ssh.connection.sk-signing"))
    }

    /**
     * 校验多槽位主密码与 FIDO2 `hmac-secret` 全部新增词条在全部 6 套语言包中完整存在。
     */
    @Test
    @DisplayName("国际化-多槽位主密码全部词条在全部语言包中完整存在")
    fun testMasterPasswordMultiSlotI18nKeysExistAcrossAllBundles() {
        val keys = listOf(
            "termora.masterpassword.change",
            "termora.masterpassword.new-password",
            "termora.masterpassword.confirm-password",
            "termora.masterpassword.password-mismatch",
            "termora.masterpassword.change-success",
            "termora.masterpassword.test-success-generic",
            "termora.masterpassword.slots.title",
            "termora.masterpassword.slot.add-fido2",
            "termora.masterpassword.slot.add-ssh",
            "termora.masterpassword.slot.set-default",
            "termora.masterpassword.slot.clear-default",
            "termora.masterpassword.slot.remove",
            "termora.masterpassword.slot.remove-confirm",
            "termora.masterpassword.slot.as-default",
            "termora.masterpassword.slot.default-badge",
            "termora.masterpassword.slot.col.name",
            "termora.masterpassword.slot.col.type",
            "termora.masterpassword.slot.col.detail",
            "termora.masterpassword.slot.col.default",
            "termora.masterpassword.slot.type.fido2",
            "termora.masterpassword.slot.type.ssh",
            "termora.masterpassword.slot.type.unknown",
            "termora.masterpassword.slot.unknown-type",
            "termora.masterpassword.slot.unavailable.platform",
            "termora.masterpassword.slot.other-device",
            "termora.masterpassword.fido2.require-uv",
            "termora.masterpassword.fido2.unsupported",
            "termora.masterpassword.fido2.step1",
            "termora.masterpassword.fido2.step2",
            "termora.masterpassword.fido2.add-success",
            "termora.masterpassword.unlock.use-password",
            "termora.masterpassword.unlock.use-key",
            "termora.masterpassword.unlock.slot-label",
            "termora.masterpassword.unlock.slot-progress",
            "termora.masterpassword.unlock.slot-failed",
            "termora.masterpassword.unlock.cancelled",
            "termora.masterpassword.ssh.non-deterministic",
        )
        assertKeysPresentInBundles(allBundles, keys)
    }

    /**
     * 校验 SSH 弱算法确认框（含公钥认证签名）词条在全部 6 套语言包中完整存在。
     */
    @Test
    @DisplayName("国际化-SSH 弱算法警告词条在全部语言包中完整存在")
    fun testSshAlgorithmWarningI18nKeysExistAcrossAllBundles() {
        val keys = listOf(
            "termora.ssh.warning.title",
            "termora.ssh.warning.server",
            "termora.ssh.warning.algorithms",
            "termora.ssh.warning.description",
            "termora.ssh.warning.continue-once",
            "termora.ssh.warning.cancel",
            "termora.ssh.warning.cancelled",
            "termora.ssh.warning.pubkey-auth",
            "termora.ssh.warning.pubkey-auth-description",
        )
        assertKeysPresentInBundles(allBundles, keys)
    }

    /**
     * 校验 SSH 连接信息浮窗使用的全部标签与状态词条在默认与繁简体核心语言包中完整存在。
     */
    @Test
    @DisplayName("国际化-SSH 连接信息浮窗词条在默认与繁简体语言包中完整存在")
    fun testSshConnectionInfoI18nKeysExistAcrossCoreBundles() {
        val keys = listOf(
            "termora.visual-window.connection-information",
            "termora.visual-window.connection-information.item",
            "termora.visual-window.connection-information.value",
            "termora.visual-window.connection-information.target",
            "termora.visual-window.connection-information.server-version",
            "termora.visual-window.connection-information.sessions",
            "termora.visual-window.connection-information.sessions-value",
            "termora.visual-window.connection-information.sessions-value-with-jumps",
            "termora.visual-window.connection-information.active-channels",
            "termora.visual-window.connection-information.proxy",
            "termora.visual-window.connection-information.proxy-active",
            "termora.visual-window.connection-information.proxy-none-direct",
            "termora.visual-window.connection-information.proxy-none-via-jump",
            "termora.visual-window.connection-information.proxy-bypassed-by-jump",
            "termora.visual-window.connection-information.proxy-bypassed-loopback",
            "termora.visual-window.connection-information.jump-hosts",
            "termora.visual-window.connection-information.jump-hosts-none",
            "termora.visual-window.connection-information.jump-hosts-summary",
            "termora.visual-window.connection-information.port-forwarding",
            "termora.visual-window.connection-information.status",
            "termora.visual-window.connection-information.state.connecting",
            "termora.visual-window.connection-information.state.connected",
            "termora.visual-window.connection-information.state.disconnected",
            "termora.visual-window.connection-information.copy-value",
            "termora.visual-window.connection-information.copy-all",
            "termora.visual-window.connection-information.refresh",
        )
        assertKeysPresentInBundles(coreBundles, keys)
    }

    /**
     * 校验 SSH 测试连接报告弹窗词条在默认与繁简体核心语言包中完整存在。
     */
    @Test
    @DisplayName("国际化-SSH 测试连接报告词条在默认与繁简体语言包中完整存在")
    fun testSshTestReportI18nKeysExistAcrossCoreBundles() {
        val keys = listOf(
            "termora.ssh.test-report.title",
            "termora.ssh.test-report.failed",
            "termora.ssh.test-report.target",
            "termora.ssh.test-report.status.success",
            "termora.ssh.test-report.status.failed",
            "termora.ssh.test-report.status.skipped",
            "termora.ssh.test-report.step.proxy",
            "termora.ssh.test-report.step.connect",
            "termora.ssh.test-report.step.handshake",
            "termora.ssh.test-report.step.auth",
            "termora.ssh.test-report.auth.server-methods",
            "termora.ssh.test-report.step.forwarding",
            "termora.ssh.test-report.detail.via-proxy",
            "termora.ssh.test-report.detail.via-jump",
            "termora.ssh.test-report.detail.proxy-skipped-jump",
            "termora.ssh.test-report.detail.proxy-skipped-loopback",
            "termora.ssh.test-report.algorithms.show",
            "termora.ssh.test-report.algorithms.hide",
        )
        assertKeysPresentInBundles(coreBundles, keys)
    }

    /**
     * 校验 RDP 连接方式配置与代理/跳板机错误提示词条在默认与繁简体核心语言包中完整存在。
     */
    @Test
    @DisplayName("国际化-RDP 配置与错误词条在默认与繁简体语言包中完整存在")
    fun testRdpI18nKeysExistAcrossCoreBundles() {
        val keys = listOf(
            "termora.rdp.error.proxy-conflict",
            "termora.rdp.error.jump-host-unavailable",
            "termora.rdp.error.freerdp-missing",
            "termora.rdp.error.freerdp-exit",
            "termora.rdp.error.proxy-port",
            "termora.rdp.error.proxy-response",
            "termora.rdp.error.http-proxy",
            "termora.rdp.error.socks-auth",
            "termora.rdp.error.socks-proxy",
            "termora.new-host.rdp.invalid-address",
            "termora.new-host.rdp.connection-activex",
            "termora.new-host.rdp.connection-external",
            "termora.new-host.rdp.connection-freerdp",
        )
        assertKeysPresentInBundles(coreBundles, keys)
    }

    private fun assertKeysPresentInBundles(bundlePaths: List<String>, keys: List<String>) {
        val classLoader = Thread.currentThread().contextClassLoader
        for (path in bundlePaths) {
            val properties = Properties()
            val stream = assertNotNull(classLoader.getResourceAsStream(path), "Missing resource $path")
            stream.use { input ->
                InputStreamReader(input, StandardCharsets.UTF_8).use { reader ->
                    properties.load(reader)
                }
            }
            for (key in keys) {
                val value = properties.getProperty(key)
                assertNotNull(value, "Missing key $key in $path")
                assertTrue(value.isNotBlank(), "Blank key $key in $path")
            }
        }
    }
}

package app.termora.plugin.internal.rdp

import app.termora.Authentication
import app.termora.AuthenticationType
import app.termora.Disposer
import app.termora.Host
import app.termora.I18n
import app.termora.Options
import app.termora.account.AccountOwner
import app.termora.database.OwnerType
import app.termora.plugin.internal.JumpHostsOption
import com.formdev.flatlaf.FlatLightLaf
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.awt.Component
import java.awt.Container
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.SwingUtilities
import javax.swing.UIManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RDPHostOptionsPaneTest {

    /**
     * 在 macOS 界面编辑分辨率和跳板机后保存，验证 Windows 专用连接方式、隐藏的设备重定向标志以及未知扩展字段都会原样保留。
     */
    @Test
    @EnabledOnOs(OS.MAC)
    @DisplayName("RDP 主机配置-macOS 保存分辨率与跳板机时保留 Windows 专属与未知字段")
    fun testMacOsEditsPreserveWindowsPreferencesAndUnknownExtras() = withPane { pane ->
        val extras = RDPSettings(
            connectionMethod = RDPConnectionMethod.EXTERNAL,
            resolution = RDPResolution(1920, 1080),
            redirectMicrophone = true,
            redirectPrinters = true,
            redirectDrives = true,
            redirectSmartCards = true,
        ).toExtras() + ("rdp.futureOption" to "keep-me")
        pane.setHost(host(extras))

        val display = descendants(pane).filterIsInstance<RDPDisplayOption>().single()
        display.resolutionField.text = "2560 × 1440"
        val jumps = descendants(pane).filterIsInstance<JumpHostsOption>().single()
        // 直接写入组件状态，避免打开 HostManager 或弹窗选择主机
        jumps.setHosts(
            listOf(
                Host(id = "first-jump", name = "First jump", protocol = "SSH"),
                Host(id = "second-jump", name = "Second jump", protocol = "SSH"),
            )
        )

        val saved = pane.getHost()
        assertEquals("keep-me", saved.options.extras["rdp.futureOption"])
        assertEquals("external", saved.options.extras["rdp.connectionMethod"])
        assertEquals(RDPResolution(2560, 1440), RDPSettings.fromExtras(saved.options.extras).resolution)
        assertEquals(listOf("first-jump", "second-jump"), saved.options.jumpHosts)
        for (key in listOf("redirectMicrophone", "redirectPrinters", "redirectDrives", "redirectSmartCards")) {
            assertEquals("true", saved.options.extras["rdp.$key"], key)
        }
        val checkboxLabels = descendants(display).filterIsInstance<JCheckBox>().map { it.text }.toSet()
        for (key in listOf("microphone", "printers", "drives", "smart-cards")) {
            assertFalse(I18n.getString("termora.new-host.rdp.$key") in checkboxLabels, key)
        }
    }

    /**
     * 验证 macOS 上未包含连接方式或存在高版本未知连接方式时，加载并保存主机配置不篡改原有 `rdp.connectionMethod` 键与值。
     */
    @Test
    @EnabledOnOs(OS.MAC)
    @DisplayName("RDP 主机配置-macOS 保留缺失或未来版本的 Windows 连接方式")
    fun testMacOsKeepsMissingAndFutureWindowsConnectionMethodsUnchanged() = withPane { pane ->
        for (method in listOf(null, "future-windows-client")) {
            val extras = mapOf("rdp.futureOption" to "keep-me") +
                (method?.let { mapOf("rdp.connectionMethod" to it) } ?: emptyMap())
            pane.setHost(host(extras))

            val saved = pane.getHost()
            assertEquals(method, saved.options.extras["rdp.connectionMethod"])
            assertEquals(method != null, saved.options.extras.containsKey("rdp.connectionMethod"))
            assertEquals("keep-me", saved.options.extras["rdp.futureOption"])
            assertTrue(saved.options.jumpHosts.isEmpty())
        }
    }

    /**
     * 验证 macOS 下从固定分辨率切回自适应时禁用自适应缩放控件并清空已保存桌面尺寸，切回固定模式后恢复原尺寸值。
     */
    @Test
    @EnabledOnOs(OS.MAC)
    @DisplayName("RDP 主机配置-macOS 自适应分辨率禁用适配开关且保留原尺寸偏好")
    fun testMacOsAutomaticResolutionDisablesFittingWhileRetainingResolution() = withPane { pane ->
        pane.setHost(host(RDPSettings(resolution = RDPResolution(1920, 1080), smartSizing = true).toExtras()))
        val display = descendants(pane).filterIsInstance<RDPDisplayOption>().single()
        val mode = descendants(display).filterIsInstance<JComboBox<*>>().single {
            it.itemCount == 2 && it.getItemAt(0) == I18n.getString("termora.new-host.rdp.automatic")
        }
        val fitting = descendants(display).filterIsInstance<JCheckBox>().single {
            it.text == I18n.getString("termora.new-host.rdp.smart-sizing")
        }

        mode.selectedIndex = 0
        assertFalse(display.resolutionField.isEnabled)
        assertFalse(fitting.isEnabled)
        assertTrue(fitting.isSelected)
        assertEquals("", pane.getHost().options.extras[RDPSettings.DESKTOP])
        assertEquals("true", pane.getHost().options.extras["rdp.smartSizing"])

        mode.selectedIndex = 1
        assertTrue(display.resolutionField.isEnabled)
        assertTrue(fitting.isEnabled)
        assertEquals("1920x1080", pane.getHost().options.extras[RDPSettings.DESKTOP])
    }

    /**
     * 在 Windows 上验证连接方式下拉框与麦克风、打印机、驱动器、智能卡全部重定向复选框均可见，切换至外部程序及修改选项后与未知扩展字段一并持久化。
     */
    @Test
    @EnabledOnOs(OS.WINDOWS)
    @DisplayName("RDP 主机配置-Windows 保存连接方式、设备重定向复选框与跳板机配置")
    fun testWindowsConnectionMethodAndRedirectionPersistence() = withPane { pane ->
        val extras = RDPSettings(
            connectionMethod = RDPConnectionMethod.MSTSCAX,
            resolution = RDPResolution(1920, 1080),
        ).toExtras() + ("rdp.futureOption" to "keep-win")
        pane.setHost(host(extras))

        val methodCombo = descendants(pane).filterIsInstance<JComboBox<*>>().single {
            it.itemCount == 2 && it.getItemAt(0) == I18n.getString("termora.new-host.rdp.connection-activex")
        }
        methodCombo.selectedIndex = RDPConnectionMethod.EXTERNAL.ordinal

        val display = descendants(pane).filterIsInstance<RDPDisplayOption>().single()
        display.resolutionField.text = "2560x1440"
        val checkboxes = descendants(display).filterIsInstance<JCheckBox>().associateBy { it.text }
        for (key in listOf("clipboard", "microphone", "printers", "drives", "smart-cards")) {
            val checkbox = assertNotNullOrFail(checkboxes[I18n.getString("termora.new-host.rdp.$key")], "Missing checkbox $key")
            checkbox.isSelected = true
        }

        val jumps = descendants(pane).filterIsInstance<JumpHostsOption>().single()
        jumps.setHosts(listOf(Host(id = "win-jump-1", name = "Win jump", protocol = "SSH")))

        val saved = pane.getHost()
        assertEquals("keep-win", saved.options.extras["rdp.futureOption"])
        assertEquals("external", saved.options.extras["rdp.connectionMethod"])
        assertEquals(RDPResolution(2560, 1440), RDPSettings.fromExtras(saved.options.extras).resolution)
        assertEquals(listOf("win-jump-1"), saved.options.jumpHosts)
        for (key in listOf("redirectClipboard", "redirectMicrophone", "redirectPrinters", "redirectDrives", "redirectSmartCards")) {
            assertEquals("true", saved.options.extras["rdp.$key"], key)
        }
    }

    /**
     * 在 Windows 上切到自适应分辨率时验证分辨率输入框禁用且清空 `desktop` 键值，但 `smartSizing` 保持可操作且保留原选中状态。
     */
    @Test
    @EnabledOnOs(OS.WINDOWS)
    @DisplayName("RDP 主机配置-Windows 自适应分辨率清空桌面尺寸并保持自适应缩放可用")
    fun testWindowsAutomaticResolutionClearsDesktopAndKeepsSmartSizingEnabled() = withPane { pane ->
        pane.setHost(host(RDPSettings(resolution = RDPResolution(1920, 1080), smartSizing = true).toExtras()))
        val display = descendants(pane).filterIsInstance<RDPDisplayOption>().single()
        val mode = descendants(display).filterIsInstance<JComboBox<*>>().single {
            it.itemCount == 2 && it.getItemAt(0) == I18n.getString("termora.new-host.rdp.automatic")
        }
        val fitting = descendants(display).filterIsInstance<JCheckBox>().single {
            it.text == I18n.getString("termora.new-host.rdp.smart-sizing")
        }

        mode.selectedIndex = 0
        assertFalse(display.resolutionField.isEnabled)
        assertTrue(fitting.isEnabled)
        assertTrue(fitting.isSelected)
        assertEquals("", pane.getHost().options.extras[RDPSettings.DESKTOP])
        assertEquals("true", pane.getHost().options.extras["rdp.smartSizing"])

        mode.selectedIndex = 1
        assertTrue(display.resolutionField.isEnabled)
        assertTrue(fitting.isEnabled)
        assertEquals("1920x1080", pane.getHost().options.extras[RDPSettings.DESKTOP])
    }

    /**
     * 在 Windows 面板填写基础信息并选中固定分辨率模式，验证非法尺寸输入导致 `validateFields()` 校验失败，修正为合法分辨率后通过。
     */
    @Test
    @EnabledOnOs(OS.WINDOWS)
    @DisplayName("RDP 主机配置-Windows 固定分辨率输入非法尺寸时拦截保存")
    fun testWindowsInvalidFixedResolutionFailsValidation() = withPane { pane ->
        pane.setHost(
            host(
                extras = RDPSettings(resolution = RDPResolution(1920, 1080)).toExtras(),
                authentication = Authentication(AuthenticationType.Password, "secret"),
            )
        )
        val display = descendants(pane).filterIsInstance<RDPDisplayOption>().single()
        display.resolutionField.text = "100x50"

        assertFalse(pane.validateFields())

        display.resolutionField.text = "1920x1080"
        assertTrue(pane.validateFields())
    }

    private fun host(
        extras: Map<String, String>,
        authentication: Authentication = Authentication.No,
    ) = Host(
        id = "rdp-settings-test",
        name = "Test desktop",
        protocol = "RDP",
        host = "desktop.example.test",
        port = 3389,
        username = "test-user",
        authentication = authentication,
        options = Options.Default.copy(extras = extras),
    )

    private fun descendants(component: Component): Sequence<Component> = sequence {
        yield(component)
        if (component is Container) {
            for (child in component.components) yieldAll(descendants(child))
        }
    }

    private fun withPane(block: (RDPHostOptionsPane) -> Unit) {
        val action = Runnable {
            val previousLookAndFeel = UIManager.getLookAndFeel()
            FlatLightLaf.setup()
            val pane = RDPHostOptionsPane(AccountOwner("rdp-ui-test", "Guest", OwnerType.User))
            try {
                block(pane)
            } finally {
                Disposer.dispose(pane)
                if (previousLookAndFeel != null) {
                    UIManager.setLookAndFeel(previousLookAndFeel)
                }
            }
        }
        if (SwingUtilities.isEventDispatchThread()) action.run() else SwingUtilities.invokeAndWait(action)
    }

    private fun <T> assertNotNullOrFail(value: T?, message: String): T {
        return value ?: kotlin.test.fail(message)
    }
}

package app.termora.plugin.internal.ssh

import app.termora.Host
import org.junit.jupiter.api.DisplayName
import java.awt.Component
import java.awt.Container
import javax.swing.JLabel
import javax.swing.JScrollPane
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SshSystemStatusBarTest {
    private fun labels(component: Component): List<JLabel> = when (component) {
        is JLabel -> listOf(component)
        is Container -> component.components.flatMap(::labels)
        else -> emptyList()
    }

    private fun scrollPane(component: Component): JScrollPane? = when (component) {
        is JScrollPane -> component
        is Container -> component.components.firstNotNullOfOrNull(::scrollPane)
        else -> null
    }

    /**
     * 在 EDT 上给 CPU、内存与网络上传/下载标签写入不同位数和单位的样例文本，验证各模块宽度固定且文本不会溢出截断。
     */
    @Test
    @DisplayName("状态栏-数值位数与单位变化时关键指标保持固定宽度")
    fun testPreservesModuleWidthsWhenDigitsAndUnitsChange() {
        SwingUtilities.invokeAndWait {
            val monitor = SshSystemMonitor()
            val bar = SshSystemStatusBar(Host(name = "test", protocol = "SSH"), monitor, StatusBarPreferences("") {})
            try {
                for (module in listOf(StatusModule.Cpu, StatusModule.Memory, StatusModule.Upload, StatusModule.Download)) {
                    val label = labels(bar).first { it.accessibleContext.accessibleName.startsWith(module.title() + ":") }
                    val samples = when (module) {
                        StatusModule.Cpu -> listOf("-", "0%", "9%", "100%")
                        StatusModule.Memory -> listOf("-", "0.00B / 8.00GB", "99.99GB / 1023GB")
                        else -> listOf("-", "0.00B/s", "99.99KB/s", "1023GB/s")
                    }
                    val width = label.preferredSize.width
                    for (sample in samples) {
                        label.text = sample
                        assertEquals(width, label.preferredSize.width)
                        assertEquals(width, label.minimumSize.width)
                        assertEquals(width, label.maximumSize.width)
                        val available = width - label.insets.left - label.insets.right - label.icon.iconWidth - label.iconTextGap
                        assertTrue(label.getFontMetrics(label.font).stringWidth(sample) <= available)
                    }
                }
            } finally {
                bar.dispose()
                monitor.dispose()
            }
        }
    }

    /**
     * 验证字节容量格式化规则：小于 100 时保留两位小数、100 起切换整数显示，并在 1024 进位与 `Long.MAX_VALUE` 边界正确换算单位。
     */
    @Test
    @DisplayName("状态栏-字节格式化小数阈值与单位进位边界正确")
    fun testFormatsBytesAcrossDecimalThresholdsAndUnitBoundaries() {
        val cases = mapOf(
            0L to "0.00B",
            99L to "99.00B",
            100L to "100B",
            1023L to "1023B",
            1024L to "1.00KB",
            102_389L to "99.99KB",
            102_399L to "100KB",
            102_400L to "100KB",
            102_912L to "101KB",
            1_048_063L to "1023KB",
            1_048_064L to "1.00MB",
            Long.MAX_VALUE to "8.00EB",
        )
        val decimalSeparator = String.format("%.2f", 1.5).first { !it.isDigit() }
        for ((bytes, expected) in cases) {
            assertEquals(expected.replace('.', decimalSeparator), formatStatusBytes(bytes))
        }
    }

    /**
     * 验证隐藏/显示状态栏模块时会持久化编码字符串、触发所有注册监听器，并能从已保存字符串完整恢复勾选状态。
     */
    @Test
    @DisplayName("状态栏-模块显隐偏好持久化保存、恢复并通知订阅者")
    fun testRestoresSavedModulePreferencesAndNotifiesSubscribers() {
        var saved = ""
        val preferences = StatusBarPreferences("") { saved = it }
        var first = 0
        var second = 0
        preferences.listeners.add { first++ }
        preferences.listeners.add { second++ }
        preferences.toggle(StatusModule.Cpu)
        preferences.toggle(StatusModule.Storage)
        val restored = StatusBarPreferences(saved) {}
        assertFalse(restored.visible(StatusModule.Cpu))
        assertFalse(restored.visible(StatusModule.Storage))
        assertTrue(restored.visible(StatusModule.Memory))
        assertEquals(2, first)
        assertEquals(2, second)
        preferences.toggle(StatusModule.Cpu)
        assertTrue(preferences.visible(StatusModule.Cpu))
    }

    /**
     * 在 EDT 上切换状态栏宽度为宽屏与窄屏，验证原生横向滚动条始终隐藏、溢出时自动出现并驱动左右滚动按钮、变宽后归位隐藏。
     */
    @Test
    @DisplayName("状态栏-隐藏原生滚动条并在窄屏溢出时启用左右滚动按钮")
    fun testHidesHorizontalScrollbarAndControlsOverflowScrollButtons() {
        SwingUtilities.invokeAndWait {
            val monitor = SshSystemMonitor()
            val bar = SshSystemStatusBar(Host(name = "test", protocol = "SSH"), monitor, StatusBarPreferences("") {})
            try {
                val scroll = assertNotNull(scrollPane(bar))
                assertEquals(JScrollPane.HORIZONTAL_SCROLLBAR_NEVER, scroll.horizontalScrollBarPolicy)
                assertEquals(JScrollPane.VERTICAL_SCROLLBAR_NEVER, scroll.verticalScrollBarPolicy)

                bar.setSize(1600, 29)
                bar.doLayout()
                assertFalse(bar.scrollControls.isVisible)
                assertEquals(0, scroll.viewport.viewPosition.x)

                bar.setSize(320, 29)
                bar.doLayout()
                assertTrue(bar.scrollControls.isVisible)
                assertFalse(bar.leftScrollButton.isEnabled)
                assertTrue(bar.rightScrollButton.isEnabled)

                bar.rightScrollButton.doClick()
                assertTrue(scroll.viewport.viewPosition.x > 0)
                assertTrue(bar.leftScrollButton.isEnabled)

                repeat(10) {
                    if (bar.leftScrollButton.isEnabled) {
                        bar.leftScrollButton.doClick()
                    }
                }
                assertEquals(0, scroll.viewport.viewPosition.x)
                assertFalse(bar.leftScrollButton.isEnabled)

                bar.setSize(1600, 29)
                bar.doLayout()
                assertFalse(bar.scrollControls.isVisible)
                assertEquals(0, scroll.viewport.viewPosition.x)
            } finally {
                bar.dispose()
                monitor.dispose()
            }
        }
    }

    /**
     * 验证主机名超长时状态栏限制该模块显示宽度不超过 `MAX_HOST_WIDTH`，同时在标签文本和悬停 Tooltip 中保留完整主机名。
     */
    @Test
    @DisplayName("状态栏-超长主机名限制显示宽度并保留完整文本与悬停详情")
    fun testCapsHostLabelWidthAndPreservesFullHostnameInTooltip() {
        SwingUtilities.invokeAndWait {
            val longName = "very-long-production-kubernetes-worker-node-hostname-01.example.internal"
            val monitor = SshSystemMonitor()
            val bar = SshSystemStatusBar(Host(name = longName, host = "10.0.0.12", protocol = "SSH"), monitor, StatusBarPreferences("") {})
            try {
                val hostLabel = labels(bar).first { it.accessibleContext.accessibleName.startsWith(StatusModule.Host.title() + ":") }
                assertTrue(hostLabel.preferredSize.width <= SshSystemStatusBar.MAX_HOST_WIDTH)
                assertEquals(longName, hostLabel.text)
                assertTrue(hostLabel.toolTipText.contains(longName))
            } finally {
                bar.dispose()
                monitor.dispose()
            }
        }
    }
}

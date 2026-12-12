package app.termora.plugin.internal.ssh

import app.termora.mergeHostExtras
import app.termora.ssh.SshExtensions
import com.formdev.flatlaf.FlatLightLaf
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import java.awt.Component
import java.awt.Container
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JTabbedPane
import javax.swing.SwingUtilities
import javax.swing.UIManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SshAlgorithmsEditorPanelTest {

    @BeforeEach
    fun setUp() {
        SshExtensions.register()
    }

    /**
     * 在 EDT 上验证当某一算法分类仅剩最后一个可用且启用的算法时，`AlgorithmOrderPanel` 会阻止将其移入禁用区。
     */
    @Test
    @DisplayName("算法配置面板-阻止将最后一个可用已启用算法移入禁用区")
    fun testBlocksMovingLastAvailableEnabledAlgorithmToDisabled() = withEdt {
        val catalog = SshAlgorithms.catalog(SshAlgorithmCategory.Compression)
        val first = catalog.available.first()
        val second = catalog.available.drop(1).first()
        val panel = AlgorithmOrderPanel(catalog)
        panel.setCustomizationEnabled(true)

        panel.setPolicy(
            SshAlgorithmPolicy(
                warn = listOf(first),
                disabled = catalog.available.filter { it != first },
            )
        )
        val onlyAlgIndex = panel.indexOfAlgorithm(first)
        val disabledMarkerIndex = panel.indexOfDisabledMarker()
        assertFalse(panel.canMoveForTest(onlyAlgIndex, disabledMarkerIndex))
        assertFalse(panel.canMoveForTest(disabledMarkerIndex, onlyAlgIndex))

        panel.setPolicy(
            SshAlgorithmPolicy(
                normal = listOf(first),
                warn = listOf(second),
                disabled = catalog.available.filter { it != first && it != second },
            )
        )
        val secondIndex = panel.indexOfAlgorithm(second)
        val twoDisabledIndex = panel.indexOfDisabledMarker()
        assertTrue(panel.canMoveForTest(secondIndex, twoDisabledIndex))
    }

    /**
     * 验证警告分隔线与禁用分隔线不可跨越互换，且未勾选自定义开关时任何条目移动操作均被禁用。
     */
    @Test
    @DisplayName("算法配置面板-禁止分隔线互换并在未启用自定义时锁定移动")
    fun testBlocksSwappingMarkersAndMovesWhenCustomizationDisabled() = withEdt {
        val catalog = SshAlgorithms.catalog(SshAlgorithmCategory.Compression)
        val first = catalog.available.first()
        val panel = AlgorithmOrderPanel(catalog)

        panel.setPolicy(
            SshAlgorithmPolicy(
                normal = listOf(first),
                warn = emptyList(),
                disabled = catalog.available.filter { it != first },
            )
        )
        val disabledMarkerIndex = panel.indexOfDisabledMarker()
        val warnMarkerIndex = disabledMarkerIndex - 1

        panel.setCustomizationEnabled(true)
        assertFalse(panel.canMoveForTest(warnMarkerIndex, disabledMarkerIndex))
        assertFalse(panel.canMoveForTest(disabledMarkerIndex, warnMarkerIndex))

        panel.setCustomizationEnabled(false)
        assertFalse(panel.canMoveForTest(0, 1))
        assertFalse(panel.canMoveForTest(1, 0))
    }

    /**
     * 验证编辑面板加载自定义加密策略后，取消并重新勾选自定义开关时仍能保留之前编辑过的覆盖配置。
     */
    @Test
    @DisplayName("算法配置面板-切换自定义开关时保留已编辑的用户覆盖策略")
    fun testEditorPanelPreservesSavedOverridesWhenTogglingCustomized() = withEdt {
        val cipherCatalog = SshAlgorithms.catalog(SshAlgorithmCategory.Cipher)
        val reorderedCipher = cipherCatalog.defaultPolicy().copy(normal = cipherCatalog.minaDefaults.reversed())
        val initialExtras = mapOf(
            SshAlgorithms.CUSTOMIZED_KEY to "true",
            SshAlgorithmCategory.Cipher.policyKey to SshAlgorithms.encodePolicy(reorderedCipher),
        )

        val panel = SshAlgorithmsEditorPanel(
            customizedLabel = "Custom",
            customizedDescription = "Description",
        )
        panel.load(initialExtras)

        val checkBox = descendants(panel).filterIsInstance<JCheckBox>().single()
        assertTrue(checkBox.isSelected)
        assertEquals("true", panel.getExtras()[SshAlgorithms.CUSTOMIZED_KEY])

        // 取消勾选时界面切回默认基准，但仍把未保存的自定义策略缓存在面板内部以便再次启用恢复
        checkBox.doClick()
        assertFalse(checkBox.isSelected)
        val disabledExtras = panel.getExtras()
        assertEquals("false", disabledExtras[SshAlgorithms.CUSTOMIZED_KEY])
        assertEquals(
            reorderedCipher.normalized(cipherCatalog.available),
            SshAlgorithms.savedCustomPolicies(disabledExtras)[SshAlgorithmCategory.Cipher],
        )

        checkBox.doClick()
        assertTrue(checkBox.isSelected)
        assertEquals(
            reorderedCipher.normalized(cipherCatalog.available),
            SshAlgorithms.policy(SshAlgorithmCategory.Cipher, panel.getExtras()),
        )
    }

    /**
     * 验证编辑已有主机时点击单个分类的恢复默认按钮并保持自定义开关开启，经 `mergeHostExtras` 合并后不会残留该分类旧策略，
     * 同时仍保留其他分类的自定义配置与非算法 `extras` 键值。
     */
    @Test
    @DisplayName("算法配置面板-恢复单类默认策略后保存合并清除旧策略残留")
    fun testResetCategoryClearsStalePolicyAfterHostExtrasMerge() = withEdt {
        val hostKeyCatalog = SshAlgorithms.catalog(SshAlgorithmCategory.HostKey)
        val restrictedHostKey = SshAlgorithmPolicy(
            normal = listOf("ssh-ed25519"),
            disabled = hostKeyCatalog.available.filter { it != "ssh-ed25519" },
        )
        val cipherCatalog = SshAlgorithms.catalog(SshAlgorithmCategory.Cipher)
        val reorderedCipher = cipherCatalog.defaultPolicy().copy(normal = cipherCatalog.minaDefaults.reversed())
        val existingExtras = mapOf(
            SshAlgorithms.CUSTOMIZED_KEY to "true",
            SshAlgorithmCategory.HostKey.policyKey to SshAlgorithms.encodePolicy(restrictedHostKey),
            SshAlgorithmCategory.Cipher.policyKey to SshAlgorithms.encodePolicy(reorderedCipher),
            "customFlag" to "keep",
        )

        val panel = SshAlgorithmsEditorPanel(
            customizedLabel = "Custom",
            customizedDescription = "Description",
        )
        panel.load(existingExtras)

        val tabs = descendants(panel).filterIsInstance<JTabbedPane>().single()
        val hostKeyTab = tabs.getComponentAt(SshAlgorithmCategory.HostKey.ordinal)
        descendants(hostKeyTab).filterIsInstance<JButton>().last().doClick()

        val updated = panel.getExtras()
        assertFalse(SshAlgorithmCategory.HostKey.policyKey in updated)

        val merged = mergeHostExtras(existingExtras, updated, SshAlgorithms.managedExtraKeys())
        assertEquals("keep", merged["customFlag"])
        assertEquals("true", merged[SshAlgorithms.CUSTOMIZED_KEY])
        assertFalse(SshAlgorithmCategory.HostKey.policyKey in merged)
        assertEquals(hostKeyCatalog.defaultPolicy(), SshAlgorithms.policy(SshAlgorithmCategory.HostKey, merged))
        assertEquals(
            reorderedCipher.normalized(cipherCatalog.available),
            SshAlgorithms.policy(SshAlgorithmCategory.Cipher, merged),
        )
    }

    private fun descendants(component: Component): Sequence<Component> = sequence {
        yield(component)
        if (component is Container) {
            for (child in component.components) yieldAll(descendants(child))
        }
    }

    private fun withEdt(block: () -> Unit) {
        val action = Runnable {
            val previousLookAndFeel = UIManager.getLookAndFeel()
            FlatLightLaf.setup()
            try {
                block()
            } finally {
                if (previousLookAndFeel != null) {
                    UIManager.setLookAndFeel(previousLookAndFeel)
                }
            }
        }
        if (SwingUtilities.isEventDispatchThread()) action.run() else SwingUtilities.invokeAndWait(action)
    }
}

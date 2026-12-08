package app.termora.plugin.internal.rdp

import app.termora.Disposer
import app.termora.Host
import app.termora.I18n
import app.termora.Options
import app.termora.account.AccountOwner
import app.termora.database.OwnerType
import app.termora.plugin.internal.JumpHostsOption
import com.formdev.flatlaf.FlatLightLaf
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

@EnabledOnOs(OS.MAC)
class RDPHostOptionsPaneTest {
    @Test
    fun `macOS edits preserve Windows preferences while saving display and jump hosts`() = withPane { pane ->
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
        // Populate the option directly, without opening HostManager or the host-selection dialog.
        jumps.setHosts(listOf(
            Host(id = "first-jump", name = "First jump", protocol = "SSH"),
            Host(id = "second-jump", name = "Second jump", protocol = "SSH"),
        ))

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

    @Test
    fun `macOS keeps missing and future Windows connection methods unchanged`() = withPane { pane ->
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

    @Test
    fun `automatic resolution disables fitting without losing the fixed-resolution preference`() = withPane { pane ->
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

    private fun host(extras: Map<String, String>) = Host(
        id = "rdp-settings-test",
        name = "Test desktop",
        protocol = "RDP",
        host = "desktop.example.test",
        port = 3389,
        username = "test-user",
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
                UIManager.setLookAndFeel(previousLookAndFeel)
            }
        }
        if (SwingUtilities.isEventDispatchThread()) action.run() else SwingUtilities.invokeAndWait(action)
    }
}

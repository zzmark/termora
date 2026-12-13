package app.termora.split

import app.termora.ApplicationScope
import app.termora.Disposer
import app.termora.GlassPaneExtension
import app.termora.Host
import app.termora.HostTerminalTab
import app.termora.I18n
import app.termora.Icons
import app.termora.OpenHostActionEvent
import app.termora.OpenHostTarget
import app.termora.PropertyTerminalTab
import app.termora.TerminalTabbed
import app.termora.TerminalTabbedManager
import app.termora.TerminalTab
import app.termora.TerminalPanelFactory
import app.termora.TermoraFrame
import app.termora.TermoraFrameManager
import app.termora.WelcomePanel
import app.termora.WindowScope
import app.termora.actions.ActionManager
import app.termora.actions.AnActionEvent
import app.termora.actions.DataProviders
import app.termora.actions.MultipleAction
import app.termora.actions.OpenHostAction
import app.termora.actions.TerminalCloseAction
import app.termora.database.DatabaseManager
import app.termora.plugin.ExtensionManager
import app.termora.plugin.internal.extension.DynamicExtensionHandler
import app.termora.plugin.internal.rdp.RDPTerminalTab
import app.termora.protocol.GenericProtocolProvider
import app.termora.protocol.ProtocolProvider
import app.termora.protocol.ProtocolProviderExtension
import app.termora.terminal.DataKey
import app.termora.terminal.pty.PtyConnector
import app.termora.terminal.pty.PtyInputRejected
import app.termora.terminal.VisualTerminal
import app.termora.terminal.panel.TerminalWriter
import app.termora.terminal.panel.wrapToast
import app.termora.tlog.LogViewerTerminalTab
import com.formdev.flatlaf.FlatLightLaf
import org.apache.commons.lang3.StringUtils
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIf
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.awt.Point
import java.awt.Window
import java.awt.event.MouseEvent
import java.awt.event.WindowEvent
import java.awt.event.WindowListener
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.EventObject
import java.util.Properties
import javax.swing.JDialog
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.UIManager
import javax.swing.text.JTextComponent
import kotlin.test.*

/** Swing and integration tests for [SplitContainerTab], tab/window integration, and split i18n bundles. */
@EnabledIf("desktopAvailable")
class SplitContainerTabTest {

    companion object {
        private val SPLIT_I18N_KEYS = listOf(
            "termora.split.workspace",
            "termora.split.new-workspace",
            "termora.split.split-right",
            "termora.split.split-down",
            "termora.split.split-right-local",
            "termora.split.split-down-local",
            "termora.split.open-split-right",
            "termora.split.open-split-down",
            "termora.split.open-in-workspace",
            "termora.split.move-to-workspace",
            "termora.split.extract-to-tab",
            "termora.split.maximize-pane",
            "termora.split.restore-pane",
            "termora.split.toggle-maximize",
            "termora.split.switch-pane",
            "termora.split.broadcast",
            "termora.split.layouts",
            "termora.split.layout.two-columns",
            "termora.split.layout.three-columns",
            "termora.split.layout.two-rows",
            "termora.split.layout.grid-2x2",
            "termora.split.layout.one-left-two-right",
            "termora.split.layout.one-top-two-bottom",
            "termora.split.empty-hint",
            "termora.split.swap-hint",
            "termora.split.close-workspace-prompt",
        )

        private val I18N_FILES = listOf(
            "i18n/messages.properties",
            "i18n/messages_zh_CN.properties",
            "i18n/messages_zh_TW.properties",
            "i18n/messages_de_DE.properties",
            "i18n/messages_pt_BR.properties",
            "i18n/messages_ru_RU.properties",
        )

        @JvmStatic
        fun desktopAvailable(): Boolean = !GraphicsEnvironment.isHeadless()

        @JvmStatic
        @BeforeAll
        fun initializeIsolatedApplication() {
            System.setProperty("termora.base-data-dir", Files.createTempDirectory("termora-split-test-").toString())
            System.setProperty("tinylog.writer_file", "console")
            SwingUtilities.invokeAndWait {
                FlatLightLaf.setup()
                UIManager.put("Tree.rowHeight", 24)
                DatabaseManager.getInstance().appearance.backgroundRunning = false
                DatabaseManager.getInstance().appearance.confirmTabClose = false
                DatabaseManager.getInstance().sftp.defaultDirectory = System.getProperty("termora.base-data-dir")
            }
        }
    }

    private class TestHostTab(
        scope: WindowScope,
        name: String = "test-host",
        protocol: String = "SSH",
    ) : HostTerminalTab(
        scope,
        Host(name = name, protocol = protocol),
        VisualTerminal(),
    ) {
        private val panel = JPanel()
        override fun getJComponent() = panel
    }

    private class RecordingPtyConnector : PtyConnector {
        private val output = ByteArrayOutputStream()
        var busy = false
        override fun read(buffer: CharArray): Int = -1
        override fun write(buffer: ByteArray, offset: Int, len: Int) {
            if (busy) throw PtyInputRejected()
            output.write(buffer, offset, len)
        }
        override fun resize(rows: Int, cols: Int) = Unit
        override fun waitFor(): Int = 0
        override fun close() = Unit
        fun writtenText(): String = output.toString(StandardCharsets.UTF_8)
    }

    private class BroadcastHostTab(
        scope: WindowScope,
        name: String,
    ) : HostTerminalTab(
        scope,
        Host(name = name, protocol = "SSH"),
        VisualTerminal(),
    ) {
        val connector = RecordingPtyConnector()
        val terminalPanel = TerminalPanelFactory.getInstance().createTerminalPanel(this, terminal, connector)

        override fun getJComponent() = terminalPanel

        @Suppress("UNCHECKED_CAST")
        override fun <T : Any> getData(dataKey: DataKey<T>): T? {
            if (dataKey == DataProviders.TerminalPanel) {
                return terminalPanel as T
            }
            if (dataKey == DataProviders.TerminalWriter) {
                return terminalPanel.getData(DataKey.TerminalWriter) as T?
            }
            return super.getData(dataKey)
        }

        override fun dispose() {
            Disposer.dispose(terminalPanel)
            super.dispose()
        }
    }

    private fun ordinaryTab(closable: Boolean = true, title: String = "ordinary") = object : PropertyTerminalTab() {
        private val panel = JPanel()
        override fun getJComponent() = panel
        override fun getTitle() = title
        override fun getIcon() = Icons.empty
        override fun canClose() = closable
        override fun <T : Any> getData(dataKey: DataKey<T>): T? = null
    }

    private data class TestWindow(val frame: TermoraFrame, val closing: WindowListener) {
        val scope get() = ApplicationScope.forWindowScope(frame)
        val tabbed get() = scope.get(TerminalTabbedManager::class) as TerminalTabbed
        val tabs: TerminalTabbedManager get() = tabbed

        fun closeAndObservePrompt(answer: Int = JOptionPane.NO_OPTION): Boolean {
            var prompted = false
            val timer = Timer(30, null)
            timer.addActionListener {
                for (dialog in Window.getWindows().filterIsInstance<JDialog>().filter { it.isShowing }) {
                    findOptionPane(dialog)?.let { pane ->
                        prompted = true
                        pane.value = answer
                    }
                }
            }
            timer.start()
            try {
                closing.windowClosing(WindowEvent(frame, WindowEvent.WINDOW_CLOSING))
            } finally {
                timer.stop()
            }
            return prompted
        }

        fun disposeWindow() {
            frame.dispose()
            Disposer.disposeChildren(scope, null)
            Disposer.dispose(scope)
        }

        companion object {
            private fun findOptionPane(component: Component): JOptionPane? {
                if (component is JOptionPane) return component
                return (component as? Container)?.components?.firstNotNullOfOrNull(::findOptionPane)
            }
        }
    }

    private fun createTestWindow(attachNativePeer: Boolean = true): TestWindow {
        val manager = TermoraFrameManager()
        val frame = manager.createWindow()
        val listener = frame.windowListeners.first { it.javaClass.name.startsWith("app.termora.TermoraFrameManager$") }
        // Detach close hook that terminates the JVM when the last window closes.
        frame.removeWindowListener(listener)
        frame.setSize(900, 600)
        if (attachNativePeer) {
            frame.addNotify()
        }
        return TestWindow(frame, listener)
    }

    private fun withWindow(attachNativePeer: Boolean = true, block: (TestWindow) -> Unit) {
        val action = Runnable {
            val window = createTestWindow(attachNativePeer)
            try {
                block(window)
            } finally {
                window.disposeWindow()
            }
        }
        if (SwingUtilities.isEventDispatchThread()) action.run() else SwingUtilities.invokeAndWait(action)
    }

    @Test
    fun `wrapping regular tab and splitting preserves tab and syncs titles`() = withWindow { window ->
        val tab1 = TestHostTab(window.scope, "alpha")
        window.tabs.addTerminalTab(tab1, selected = true)
        val originalIndex = window.tabs.indexOfTerminalTab(tab1)
        assertTrue(originalIndex >= 0)

        val container = window.tabbed.wrapInWorkspace(tab1)
        assertNotNull(container)
        assertEquals(originalIndex, window.tabs.indexOfTerminalTab(container))
        assertSame(container, window.tabs.getSelectedTerminalTab())
        assertSame(tab1, window.tabs.getActiveTerminalTab())
        assertEquals(1, container.paneCount())
        assertTrue(container.containsTab(tab1))
        assertFalse(Disposer.isDisposed(tab1))
        assertTrue(window.tabs.getAllTerminalTabs().contains(tab1))
        assertFalse(window.tabs.getAllTerminalTabs().contains(container))

        val tab2 = TestHostTab(window.scope, "beta")
        val splitContainer = window.tabbed.splitTab(tab1, tab2, SplitDirection.Horizontal)
        assertSame(container, splitContainer)
        assertEquals(2, container.paneCount())
        assertSame(tab2, container.getActiveTab())
        assertSame(tab2, window.tabs.getActiveTerminalTab())

        // Verify DataProvider keys and ProportionalSplitPane layout + wrapper reuse
        assertSame(container, container.getData(SplitContainerTab.SplitContainerKey))
        assertEquals(container.getPaneId(tab2), container.getData(SplitContainerTab.SplitPaneKey))
        assertSame(tab2, container.getData(DataProviders.TerminalTab))
        window.frame.validate()
        val rootSplit = assertIs<ProportionalSplitPane>(container.getJComponent().getComponent(0))
        assertEquals(0.5, rootSplit.branch.ratio, 1e-6)

        val pane1Wrapper = tab1.getJComponent().parent
        assertIs<SplitPaneWrapper>(pane1Wrapper)
        assertSame(tab1, pane1Wrapper.getData(DataProviders.TerminalTab))
        assertSame(container, pane1Wrapper.getData(SplitContainerTab.SplitContainerKey))
        container.applyPreset(SplitPreset.TwoRows)
        assertSame(pane1Wrapper, tab1.getJComponent().parent)

        // Verify SplitSwitchPaneAction and SplitToggleMaximizeAction
        val switchAction = assertNotNull(ActionManager.getInstance().getAction(app.termora.Actions.SPLIT_SWITCH_PANE))
        val switchEvt = AnActionEvent(container.getJComponent(), StringUtils.EMPTY, EventObject(container.getJComponent()))
        switchAction.actionPerformed(switchEvt)
        assertTrue(switchEvt.isConsumed)
        assertSame(tab1, container.getActiveTab())

        val maxAction = assertNotNull(ActionManager.getInstance().getAction(app.termora.Actions.SPLIT_TOGGLE_MAXIMIZE))
        val maxEvt = AnActionEvent(container.getJComponent(), StringUtils.EMPTY, EventObject(container.getJComponent()))
        maxAction.actionPerformed(maxEvt)
        assertTrue(maxEvt.isConsumed)
        assertTrue(container.isMaximized)
        maxAction.actionPerformed(AnActionEvent(container.getJComponent(), StringUtils.EMPTY, EventObject(container.getJComponent())))
        assertFalse(container.isMaximized)

        // Verify workspace top-tab title synchronization on add/close/custom rename
        val tabbedPane = assertNotNull(window.frame.getData(DataProviders.TabbedPane))
        val newWsAction = assertNotNull(ActionManager.getInstance().getAction(app.termora.Actions.NEW_WORKSPACE))
        val newWsEvt = AnActionEvent(window.tabs, StringUtils.EMPTY, EventObject(window.tabs))
        newWsAction.actionPerformed(newWsEvt)
        assertTrue(newWsEvt.isConsumed)
        val dynamicWs = assertIs<SplitContainerTab>(window.tabs.getSelectedTerminalTab())
        val dynamicWsIndex = window.tabs.indexOfTerminalTab(dynamicWs)
        assertEquals(I18n.getString("termora.split.workspace"), tabbedPane.getTitleAt(dynamicWsIndex))

        val d1 = TestHostTab(window.scope, "alpha")
        val d2 = TestHostTab(window.scope, "beta")
        dynamicWs.addTab(d1)
        assertEquals("alpha", tabbedPane.getTitleAt(dynamicWsIndex))
        dynamicWs.addTab(d2)
        assertEquals("beta (+1)", tabbedPane.getTitleAt(dynamicWsIndex))
        assertTrue(dynamicWs.closePane(d2, disposable = true, reconnect = true))
        assertEquals("alpha", tabbedPane.getTitleAt(dynamicWsIndex))

        container.setWorkspaceTitle("custom-ws")
        assertEquals("custom-ws", container.getTitle())
        assertEquals("custom-ws", tabbedPane.getTitleAt(originalIndex))
    }

    @Test
    fun `replaceTerminalTab performs in-place reconnect inside workspace and top bar`() = withWindow { window ->
        val tab1 = TestHostTab(window.scope, "session-1")
        val tab2 = TestHostTab(window.scope, "session-2")
        val container = window.tabbed.createWorkspaceTab(listOf(tab1, tab2), selected = true)
        val originalPane1Id = container.getPaneId(tab1)
        assertNotNull(originalPane1Id)
        assertTrue(container.focusTab(tab1))

        val reconnected1 = TestHostTab(window.scope, "session-1-reconnected")
        assertTrue(window.tabs.replaceTerminalTab(tab1, reconnected1))

        assertTrue(Disposer.isDisposed(tab1))
        assertFalse(Disposer.isDisposed(reconnected1))
        assertFalse(container.containsTab(tab1))
        assertTrue(container.containsTab(reconnected1))
        assertEquals(originalPane1Id, container.getPaneId(reconnected1))
        assertEquals(2, container.paneCount())
        assertSame(reconnected1, container.getActiveTab())

        val topTab = TestHostTab(window.scope, "top-session")
        window.tabs.addTerminalTab(topTab, selected = true)
        val topIndex = window.tabs.indexOfTerminalTab(topTab)
        val topReconnected = TestHostTab(window.scope, "top-session-reconnected")

        assertTrue(window.tabs.replaceTerminalTab(topTab, topReconnected))
        assertTrue(Disposer.isDisposed(topTab))
        assertFalse(Disposer.isDisposed(topReconnected))
        assertEquals(topIndex, window.tabs.indexOfTerminalTab(topReconnected))
        assertSame(topReconnected, window.tabs.getSelectedTerminalTab())
    }

    @Test
    fun `TerminalCloseAction closes active pane and closes workspace on last or empty pane`() = withWindow { window ->
        val closeAction = assertNotNull(ActionManager.getInstance().getAction(TerminalCloseAction.CLOSE))

        val tab1 = TestHostTab(window.scope, "pane-1")
        val tab2 = TestHostTab(window.scope, "pane-2")
        val container = window.tabbed.createWorkspaceTab(listOf(tab1, tab2), selected = true)
        assertTrue(container.focusTab(tab2))

        val closeSecondEvent = AnActionEvent(container.getJComponent(), StringUtils.EMPTY, EventObject(container.getJComponent()))
        closeAction.actionPerformed(closeSecondEvent)

        assertTrue(closeSecondEvent.isConsumed)
        assertTrue(Disposer.isDisposed(tab2))
        assertFalse(Disposer.isDisposed(tab1))
        assertFalse(Disposer.isDisposed(container))
        assertEquals(1, container.paneCount())
        assertSame(tab1, container.getActiveTab())
        assertTrue(window.tabs.getTerminalTabs().contains(container))

        val closeLastEvent = AnActionEvent(container.getJComponent(), StringUtils.EMPTY, EventObject(container.getJComponent()))
        closeAction.actionPerformed(closeLastEvent)

        assertTrue(closeLastEvent.isConsumed)
        assertTrue(Disposer.isDisposed(tab1))
        assertTrue(Disposer.isDisposed(container))
        assertFalse(window.tabs.getTerminalTabs().contains(container))

        val emptyWorkspace = window.tabbed.createWorkspaceTab(selected = true)
        assertTrue(emptyWorkspace.isEmpty())
        val closeEmptyEvent = AnActionEvent(window.tabs, StringUtils.EMPTY, EventObject(window.tabs))
        closeAction.actionPerformed(closeEmptyEvent)

        assertTrue(closeEmptyEvent.isConsumed)
        assertTrue(Disposer.isDisposed(emptyWorkspace))
        assertFalse(window.tabs.getTerminalTabs().contains(emptyWorkspace))
    }

    @Test
    fun `hasOpenConnectionTabs inspects nested workspace tabs and triggers exit prompt`() = withWindow { window ->
        val emptyContainer = SplitContainerTab(window.scope)
        assertFalse(TermoraFrameManager.hasOpenConnectionTabs(listOf(emptyContainer)))

        val replayFile = Files.createTempFile("split-replay-", ".tlog").toFile()
        val replay = LogViewerTerminalTab(window.scope, replayFile)
        emptyContainer.addTab(replay)
        assertFalse(TermoraFrameManager.hasOpenConnectionTabs(listOf(emptyContainer)))
        Disposer.dispose(emptyContainer)

        val workspace = window.tabbed.createWorkspaceTab(selected = true)
        val hostTab = TestHostTab(window.scope, "db-server")
        workspace.addTab(hostTab)

        assertTrue(TermoraFrameManager.hasOpenConnectionTabs(window.tabs.getTerminalTabs()))
        assertTrue(window.closeAndObservePrompt(JOptionPane.NO_OPTION))
        assertTrue(window.frame.isDisplayable)
    }

    @Test
    fun `non-disposing reparenting preserves Disposer liveness and updates dynamic windowScope`() {
        val run = Runnable {
            val frame1 = createTestWindow()
            val frame2 = createTestWindow()
            var frame1Disposed = false
            try {
                val ws1 = frame1.tabbed.createWorkspaceTab(selected = true)
                val ws2 = frame1.tabbed.createWorkspaceTab(selected = false)
                val movingTab = TestHostTab(frame1.scope, "movable")
                val anchorTab = TestHostTab(frame1.scope, "anchor")
                val paneToDetach = ws1.addTab(movingTab)
                ws1.addTab(anchorTab)
                assertSame(frame1.scope, movingTab.windowScope)
                assertSame(frame1.scope, ws1.getWindowScope())

                // Container -> top bar -> second container in same window
                val detached = ws1.detachPane(paneToDetach.id)
                assertSame(movingTab, detached)
                assertFalse(Disposer.isDisposed(movingTab))
                assertEquals(1, ws1.paneCount())

                frame1.tabs.addTerminalTab(movingTab, selected = true)
                assertFalse(Disposer.isDisposed(movingTab))
                assertTrue(ws1.closePane(anchorTab, disposable = true, reconnect = true))
                assertTrue(Disposer.isDisposed(ws1))
                assertFalse(Disposer.isDisposed(movingTab))

                assertTrue(frame1.tabbed.detachTabWithoutDispose(movingTab))
                val paneInWs2 = ws2.dockTab(movingTab, null, DockZone.Right)
                assertFalse(Disposer.isDisposed(movingTab))
                assertTrue(ws2.containsTab(movingTab))

                // Cross-window single pane detach -> frame2 workspace
                val detachedForFrame2 = ws2.detachPane(paneInWs2.id)
                assertSame(movingTab, detachedForFrame2)
                assertFalse(Disposer.isDisposed(movingTab))
                val frame2Ws = frame2.tabbed.createWorkspaceTab(selected = true)
                frame2Ws.dockTab(movingTab, null, DockZone.Left)
                assertFalse(Disposer.isDisposed(movingTab))
                assertSame(frame2.scope, movingTab.windowScope)

                // Cross-window whole SplitContainerTab reparenting
                val innerTab = TestHostTab(frame1.scope, "inner-cross-window")
                val crossWorkspace = frame1.tabbed.createWorkspaceTab(listOf(innerTab), selected = true)
                assertSame(frame1.scope, crossWorkspace.getWindowScope())
                assertSame(frame1.scope, innerTab.windowScope)

                assertTrue(frame1.tabbed.detachTabWithoutDispose(crossWorkspace))
                frame2.tabs.addTerminalTab(crossWorkspace, selected = true)
                assertFalse(Disposer.isDisposed(crossWorkspace))
                assertFalse(Disposer.isDisposed(innerTab))
                assertSame(frame2.scope, crossWorkspace.getWindowScope())
                assertSame(frame2.scope, innerTab.windowScope)

                // Disposing frame1 must not dispose tabs reparented to frame2
                frame1.disposeWindow()
                frame1Disposed = true
                assertFalse(Disposer.isDisposed(movingTab))
                assertFalse(Disposer.isDisposed(crossWorkspace))
                assertFalse(Disposer.isDisposed(innerTab))
            } finally {
                if (!frame1Disposed) {
                    frame1.disposeWindow()
                }
                frame2.disposeWindow()
            }
        }
        if (SwingUtilities.isEventDispatchThread()) run.run() else SwingUtilities.invokeAndWait(run)
    }

    @Test
    @DisplayName("终端广播-首个分栏拒收粘贴时其余分栏仍收到完整内容")
    fun testBusyBroadcastTarget() = withWindow { window ->
        val slow = BroadcastHostTab(window.scope, "same")
        val ready = BroadcastHostTab(window.scope, "same")
        val workspace = window.tabbed.createWorkspaceTab(listOf(slow, ready), selected = true)
        workspace.broadcastEnabled = true
        workspace.setPaneTitle(assertNotNull(workspace.getPaneId(slow)), "慢连接")
        val title = window.tabbed.broadcastTargetName(slow)
        assertTrue(title.endsWith(".1 慢连接"))
        val message = "请稍后仅在以下分栏重试 $title"
        val metrics = slow.terminalPanel.getFontMetrics(slow.terminalPanel.font)
        val lines = wrapToast(message, metrics, 100)
        assertTrue(lines.size > 1)
        assertEquals(message, lines.joinToString(""))
        slow.connector.busy = true
        val text = "测试".repeat(32768)
        slow.terminalPanel.paste(text)
        assertEquals("", slow.connector.writtenText())
        assertEquals(text, ready.connector.writtenText())
    }

    @Test
    fun `container broadcast isolates to workspace while window broadcast reaches all tabs`() = withWindow { window ->
        val paneA1 = BroadcastHostTab(window.scope, "a1")
        val paneA2 = BroadcastHostTab(window.scope, "a2")
        val paneB1 = BroadcastHostTab(window.scope, "b1")
        val topTab = BroadcastHostTab(window.scope, "c1")

        val ws1 = window.tabbed.createWorkspaceTab(listOf(paneA1, paneA2), selected = true)
        val ws2 = window.tabbed.createWorkspaceTab(listOf(paneB1), selected = false)
        window.tabs.addTerminalTab(topTab, selected = false)

        val multipleAction = MultipleAction.getInstance()
        try {
            multipleAction.setSelected(window.scope, false)
            ws1.broadcastEnabled = true
            ws2.broadcastEnabled = false

            val writerA1 = assertNotNull(paneA1.getData(DataProviders.TerminalWriter))
            writerA1.write(TerminalWriter.WriteRequest.fromKeyboard("ping\n".toByteArray()))

            assertEquals("ping\n", paneA1.connector.writtenText())
            assertEquals("ping\n", paneA2.connector.writtenText())
            assertEquals("", paneB1.connector.writtenText())
            assertEquals("", topTab.connector.writtenText())

            val writerB1 = assertNotNull(paneB1.getData(DataProviders.TerminalWriter))
            writerB1.write(TerminalWriter.WriteRequest.fromKeyboard("solo\n".toByteArray()))
            assertEquals("solo\n", paneB1.connector.writtenText())
            assertEquals("ping\n", paneA1.connector.writtenText())
            assertEquals("", topTab.connector.writtenText())

            ws1.broadcastEnabled = false
            multipleAction.setSelected(window.scope, true)
            writerA1.write(TerminalWriter.WriteRequest.fromKeyboard("all\n".toByteArray()))

            assertEquals("ping\nall\n", paneA1.connector.writtenText())
            assertEquals("ping\nall\n", paneA2.connector.writtenText())
            assertEquals("solo\nall\n", paneB1.connector.writtenText())
            assertEquals("all\n", topTab.connector.writtenText())
        } finally {
            multipleAction.setSelected(window.scope, false)
        }
    }

    @Test
    fun `SplitSupport canSplit rejects WelcomePanel, SplitContainerTab, RDPTerminalTab, and unclosable tabs`() =
        withWindow { window ->
            val welcome = window.tabs.getTerminalTabs().firstOrNull { it is WelcomePanel }
                ?: WelcomePanel().also { Disposer.register(window.scope, it) }
            val workspace = SplitContainerTab(window.scope)
            val rdp = RDPTerminalTab(window.scope, Host(name = "rdp-host", protocol = "RDP"))
            val unclosable = ordinaryTab(closable = false, title = "pinned")
            val regular = ordinaryTab(closable = true, title = "closable")
            val hostTab = TestHostTab(window.scope, "ssh-host")

            try {
                assertFalse(SplitSupport.canSplit(welcome))
                assertFalse(SplitSupport.canSplit(workspace))
                assertFalse(SplitSupport.canSplit(rdp))
                assertFalse(SplitSupport.canSplit(unclosable))

                assertTrue(SplitSupport.canSplit(regular))
                assertTrue(SplitSupport.canSplit(hostTab))

                assertNull(window.tabbed.wrapInWorkspace(welcome))
                assertNull(window.tabbed.wrapInWorkspace(workspace))
                assertNull(window.tabbed.wrapInWorkspace(rdp))
                assertNull(window.tabbed.splitTab(hostTab, rdp))
            } finally {
                Disposer.dispose(workspace)
                Disposer.dispose(rdp)
                Disposer.dispose(unclosable)
                Disposer.dispose(regular)
                Disposer.dispose(hostTab)
            }
        }

    @Test
    fun `all 26 split i18n keys exist and are non-blank in all 6 message bundles`() {
        assertEquals(26, SPLIT_I18N_KEYS.toSet().size)
        val classLoader = SplitContainerTabTest::class.java.classLoader

        for (resourcePath in I18N_FILES) {
            val props = Properties()
            val stream = assertNotNull(classLoader.getResourceAsStream(resourcePath), "Missing bundle $resourcePath")
            stream.use { input ->
                InputStreamReader(input, StandardCharsets.UTF_8).use { reader ->
                    props.load(reader)
                }
            }

            for (key in SPLIT_I18N_KEYS) {
                val value = props.getProperty(key)
                assertNotNull(value, "Missing key '$key' in $resourcePath")
                assertTrue(value.isNotBlank(), "Blank value for key '$key' in $resourcePath")
            }
        }

        for (key in SPLIT_I18N_KEYS) {
            assertTrue(I18n.getString(key).isNotBlank(), "I18n.getString('$key') returned blank")
        }
        val prompt2 = I18n.getString("termora.split.close-workspace-prompt", 2)
        assertTrue(prompt2.contains("2"))
        assertFalse(prompt2.contains("{0}"))
    }

    @Test
    fun `TabDragManager registers SplitDropOverlay, drag installs are idempotent, and MyTabbedPane computes insert indices`() =
        withWindow { window ->
            val dragManager = TabDragManager.getInstance()
            assertFalse(dragManager.isDragging())

            val dynamicGlassExtensions = DynamicExtensionHandler.getInstance()
                .getExtensions(GlassPaneExtension::class.java)
            assertTrue(dynamicGlassExtensions.any { it is SplitDropOverlay })

            val extensionManager = ExtensionManager.getInstance()
            val loadedGlassExtensions = extensionManager.getExtensions(GlassPaneExtension::class.java)
            assertTrue(
                loadedGlassExtensions.any { ext ->
                    extensionManager.isExtension(ext, SplitDropOverlay::class)
                }
            )

            val tabbedPane = assertNotNull(window.frame.getData(DataProviders.TabbedPane))
            val topMouseBefore = tabbedPane.mouseListeners.size
            val topMotionBefore = tabbedPane.mouseMotionListeners.size
            dragManager.installTopTabDrag(tabbedPane)
            dragManager.installTopTabDrag(tabbedPane)
            assertEquals(topMouseBefore, tabbedPane.mouseListeners.size)
            assertEquals(topMotionBefore, tabbedPane.mouseMotionListeners.size)

            val dragHandle = JPanel()
            val stubContainer = SplitContainerTab(window.scope)
            val stubTab = ordinaryTab(title = "drag-stub")
            try {
                val handleMouseBefore = dragHandle.mouseListeners.size
                val handleMotionBefore = dragHandle.mouseMotionListeners.size
                dragManager.installPaneHeaderDrag(dragHandle, { stubContainer }, { "p1" }, { stubTab })
                assertEquals(handleMouseBefore + 1, dragHandle.mouseListeners.size)
                assertEquals(handleMotionBefore + 1, dragHandle.mouseMotionListeners.size)

                dragManager.installPaneHeaderDrag(dragHandle, { stubContainer }, { "p1" }, { stubTab })
                assertEquals(handleMouseBefore + 1, dragHandle.mouseListeners.size)
                assertEquals(handleMotionBefore + 1, dragHandle.mouseMotionListeners.size)
            } finally {
                Disposer.dispose(stubContainer)
                Disposer.dispose(stubTab)
            }

            val tab1 = TestHostTab(window.scope, "drag-tab-1")
            val tab2 = TestHostTab(window.scope, "drag-tab-2")
            window.tabs.addTerminalTab(tab1, selected = true)
            window.tabs.addTerminalTab(tab2, selected = false)

            try {
                window.frame.setSize(1000, 700)
                window.frame.isVisible = true
                window.frame.validate()
                tabbedPane.doLayout()

                val idx1 = window.tabs.indexOfTerminalTab(tab1)
                val idx2 = window.tabs.indexOfTerminalTab(tab2)
                val barBounds = assertNotNull(tabbedPane.getTabBarBoundsOnScreen())
                assertTrue(barBounds.width > 0 && barBounds.height > 0)

                val tab1Bounds = assertNotNull(
                    tabbedPane.getTabBoundsOnScreen(idx1),
                    "idx1=$idx1, tabCount=${tabbedPane.tabCount}, tabbedSize=${tabbedPane.size}, " +
                        "rawBounds=${runCatching { tabbedPane.getBoundsAt(idx1) }.getOrNull()}, " +
                        "leading=${tabbedPane.leadingComponent?.let { "${it.isVisible}:${it.bounds}" }}, " +
                        "trailing=${tabbedPane.trailingComponent?.let { "${it.isVisible}:${it.bounds}" }}"
                )
                val tab2Bounds = assertNotNull(tabbedPane.getTabBoundsOnScreen(idx2))

                assertEquals(
                    idx1,
                    tabbedPane.indexAtScreenLocation(
                        Point(tab1Bounds.x + tab1Bounds.width / 2, tab1Bounds.y + tab1Bounds.height / 2)
                    ),
                )
                assertEquals(
                    idx2,
                    tabbedPane.indexAtScreenLocation(
                        Point(tab2Bounds.x + tab2Bounds.width / 2, tab2Bounds.y + tab2Bounds.height / 2)
                    ),
                )
                assertEquals(
                    -1,
                    tabbedPane.indexAtScreenLocation(
                        Point(barBounds.x + barBounds.width / 2, barBounds.y + barBounds.height + 50)
                    ),
                )

                val (beforeTab1Index, beforeTab1Rect) = tabbedPane.computeInsertIndex(
                    Point(tab1Bounds.x + 2, tab1Bounds.y + tab1Bounds.height / 2)
                )
                assertEquals(idx1, beforeTab1Index)
                assertNotNull(beforeTab1Rect)
                assertEquals(2, beforeTab1Rect.width)
                assertTrue(beforeTab1Rect.height > 0)

                val (afterTab2Index, afterTab2Rect) = tabbedPane.computeInsertIndex(
                    Point(tab2Bounds.x + tab2Bounds.width - 2, tab2Bounds.y + tab2Bounds.height / 2)
                )
                assertEquals(idx2 + 1, afterTab2Index)
                assertNotNull(afterTab2Rect)

                if (idx1 > 0 && !tabbedPane.isTabClosable(0)) {
                    tabbedPane.getTabBoundsOnScreen(0)?.let { welcomeBounds ->
                        val (clampedIdx, _) = tabbedPane.computeInsertIndex(
                            Point(welcomeBounds.x + 2, welcomeBounds.y + welcomeBounds.height / 2)
                        )
                        assertTrue(clampedIdx >= 1)
                    }
                }
            } finally {
                window.frame.isVisible = false
            }
        }

    @Test
    fun `OpenHostAction routes NewTab, Workspace, SplitRight, SplitDown and falls back for non-splittable RDP`() =
        withWindow(attachNativePeer = false) { window ->
            assertTrue(ProtocolProvider.valueOf("Local") is GenericProtocolProvider)

            val splittableProtocol = "TestSplitProto"
            val rdpProtocol = "TestRdpProto"
            val splittableProvider = object : GenericProtocolProvider {
                override fun getProtocol(): String = splittableProtocol
                override fun createTerminalTab(
                    dataProvider: app.termora.actions.DataProvider,
                    windowScope: WindowScope,
                    host: Host,
                ): TerminalTab = TestHostTab(windowScope, host.name, host.protocol)
            }
            val rdpFallbackProvider = object : GenericProtocolProvider {
                override fun getProtocol(): String = rdpProtocol
                override fun createTerminalTab(
                    dataProvider: app.termora.actions.DataProvider,
                    windowScope: WindowScope,
                    host: Host,
                ): TerminalTab = RDPTerminalTab(windowScope, host)
            }

            val regSplit = DynamicExtensionHandler.getInstance().register(
                ProtocolProviderExtension::class.java,
                object : ProtocolProviderExtension {
                    override fun getProtocolProvider(): ProtocolProvider = splittableProvider
                },
            )
            val regRdp = DynamicExtensionHandler.getInstance().register(
                ProtocolProviderExtension::class.java,
                object : ProtocolProviderExtension {
                    override fun getProtocolProvider(): ProtocolProvider = rdpFallbackProvider
                },
            )

            try {
                val openAction = assertNotNull(ActionManager.getInstance().getAction(OpenHostAction.OPEN_HOST))
                fun fireOpen(name: String, target: OpenHostTarget, protocol: String = splittableProtocol) {
                    openAction.actionPerformed(
                        OpenHostActionEvent(
                            source = window.tabs,
                            host = Host(name = name, protocol = protocol),
                            event = EventObject(window.tabs),
                            target = target,
                        )
                    )
                }

                // 1. OpenHostTarget.NewTab reuses an empty selected workspace
                val emptyWs = window.tabbed.createWorkspaceTab(selected = true)
                val tabCountWithEmptyWs = window.tabs.getTerminalTabs().size
                fireOpen("reused-empty", OpenHostTarget.NewTab)
                assertEquals(tabCountWithEmptyWs, window.tabs.getTerminalTabs().size)
                assertEquals(1, emptyWs.paneCount())
                assertEquals("reused-empty", emptyWs.getActiveTab()?.getTitle())

                // 2. OpenHostTarget.NewTab opens a new top-level tab when selected workspace is non-empty
                fireOpen("standalone", OpenHostTarget.NewTab)
                assertEquals(tabCountWithEmptyWs + 1, window.tabs.getTerminalTabs().size)
                assertEquals(1, emptyWs.paneCount())
                val standalone = assertIs<HostTerminalTab>(window.tabs.getSelectedTerminalTab())
                assertEquals("standalone", standalone.getTitle())

                // 3. OpenHostTarget.SplitRight wraps standalone tab and splits horizontally
                fireOpen("split-right", OpenHostTarget.SplitRight)
                val splitWs = assertIs<SplitContainerTab>(window.tabs.getSelectedTerminalTab())
                assertEquals(2, splitWs.paneCount())
                assertEquals("split-right", splitWs.getActiveTab()?.getTitle())
                val rootAfterRight = assertIs<BranchNode>(splitWs.treeModel.root)
                assertEquals(SplitDirection.Horizontal, rootAfterRight.direction)

                // 4. OpenHostTarget.SplitDown splits active pane vertically inside the workspace
                fireOpen("split-down", OpenHostTarget.SplitDown)
                assertEquals(3, splitWs.paneCount())
                assertEquals("split-down", splitWs.getActiveTab()?.getTitle())
                val rightBranch = assertIs<BranchNode>(assertIs<BranchNode>(splitWs.treeModel.root).second)
                assertEquals(SplitDirection.Vertical, rightBranch.direction)

                // 5. OpenHostTarget.Workspace creates a workspace from a standalone tab, then reuses it
                fireOpen("second-standalone", OpenHostTarget.NewTab)
                val countBeforeWorkspace = window.tabs.getTerminalTabs().size
                fireOpen("ws-first", OpenHostTarget.Workspace)
                assertEquals(countBeforeWorkspace + 1, window.tabs.getTerminalTabs().size)
                val createdWs = assertIs<SplitContainerTab>(window.tabs.getSelectedTerminalTab())
                assertEquals(1, createdWs.paneCount())
                assertEquals("ws-first", createdWs.getActiveTab()?.getTitle())

                fireOpen("ws-second", OpenHostTarget.Workspace)
                assertEquals(countBeforeWorkspace + 1, window.tabs.getTerminalTabs().size)
                assertEquals(2, createdWs.paneCount())
                assertEquals("ws-second", createdWs.getActiveTab()?.getTitle())

                // 6. Non-splittable RDPTerminalTab ignores SplitRight/SplitDown and falls back to normal tab
                val countBeforeRdp = window.tabs.getTerminalTabs().size
                fireOpen("rdp-fallback", OpenHostTarget.SplitRight, protocol = rdpProtocol)
                assertEquals(countBeforeRdp + 1, window.tabs.getTerminalTabs().size)
                assertEquals(2, createdWs.paneCount())
                val rdpTab = assertIs<RDPTerminalTab>(window.tabs.getSelectedTerminalTab())
                assertFalse(SplitSupport.canSplit(rdpTab))
            } finally {
                Disposer.dispose(regSplit)
                Disposer.dispose(regRdp)
            }
        }

    @Test
    fun `dragging selected tab to edge auto-splits with next session only when another splittable session exists`() {
        val dragManager = TabDragManager.getInstance()

        fun edgePoint(rect: java.awt.Rectangle, zone: DockZone): Point = when (zone) {
            DockZone.Left -> Point(rect.x + (rect.width * 0.1).toInt().coerceAtLeast(2), rect.y + rect.height / 2)
            DockZone.Right -> Point(rect.x + (rect.width * 0.9).toInt().coerceAtMost(rect.width - 2), rect.y + rect.height / 2)
            DockZone.Top -> Point(rect.x + rect.width / 2, rect.y + (rect.height * 0.1).toInt().coerceAtLeast(2))
            DockZone.Bottom -> Point(rect.x + rect.width / 2, rect.y + (rect.height * 0.9).toInt().coerceAtMost(rect.height - 2))
            DockZone.Center -> Point(rect.x + rect.width / 2, rect.y + rect.height / 2)
        }

        fun assertNoSelfEdgeSplitWhenAlone(extraTabFactory: ((TestWindow) -> TerminalTab)? = null) = withWindow { window ->
            val tabA = TestHostTab(window.scope, "solo")
            window.tabs.addTerminalTab(tabA, selected = true)
            val extra = extraTabFactory?.invoke(window)
            if (extra != null) {
                window.tabs.addTerminalTab(extra, selected = false)
            }
            window.tabs.setSelectedTerminalTab(tabA)

            try {
                window.frame.setSize(1000, 700)
                window.frame.isVisible = true
                window.frame.validate()

                val tabbedPane = assertNotNull(window.frame.getData(DataProviders.TabbedPane))
                val idxA = window.tabs.indexOfTerminalTab(tabA)
                val comp = tabA.getJComponent()
                val origin = comp.locationOnScreen
                val rect = java.awt.Rectangle(origin.x, origin.y, comp.width, comp.height)

                assertNull(dragManager.findNextSplittableTab(window.tabbed, tabA))
                for (zone in DockZone.entries) {
                    assertNull(
                        dragManager.hitTestTopTabInContentArea(window.frame, window.tabbed, tabbedPane, idxA, edgePoint(rect, zone)),
                        "Expected no split target for $zone when no splittable companion exists",
                    )
                }
                assertFalse(window.tabs.getTerminalTabs().any { it is SplitContainerTab && it.containsTab(tabA) })
            } finally {
                window.frame.isVisible = false
            }
        }

        // 1. Single session and non-splittable-only neighbors (RDPTerminalTab / existing SplitContainerTab)
        assertNoSelfEdgeSplitWhenAlone()
        assertNoSelfEdgeSplitWhenAlone { window ->
            RDPTerminalTab(window.scope, Host(name = "rdp-only", protocol = "RDP"))
        }
        assertNoSelfEdgeSplitWhenAlone { window ->
            SplitContainerTab(window.scope).apply {
                addTab(TestHostTab(window.scope, "inside-ws"))
            }
        }

        // 2. Neutral center zone returns null; all 4 edges pair A with next session B leaving C intact
        val edgeExpectations = listOf(
            Triple(DockZone.Left, SplitDirection.Horizontal, true),
            Triple(DockZone.Right, SplitDirection.Horizontal, false),
            Triple(DockZone.Top, SplitDirection.Vertical, true),
            Triple(DockZone.Bottom, SplitDirection.Vertical, false),
        )
        for ((zone, expectedDirection, expectDraggedFirst) in edgeExpectations) {
            withWindow { window ->
                val tabA = TestHostTab(window.scope, "tab-a")
                val tabB = TestHostTab(window.scope, "tab-b")
                val tabC = TestHostTab(window.scope, "tab-c")
                window.tabs.addTerminalTab(tabA, selected = true)
                window.tabs.addTerminalTab(tabB, selected = false)
                window.tabs.addTerminalTab(tabC, selected = false)
                window.tabs.setSelectedTerminalTab(tabA)

                try {
                    window.frame.setSize(1000, 700)
                    window.frame.isVisible = true
                    window.frame.validate()

                    val tabbedPane = assertNotNull(window.frame.getData(DataProviders.TabbedPane))
                    val idxA = window.tabs.indexOfTerminalTab(tabA)
                    val comp = tabA.getJComponent()
                    val origin = comp.locationOnScreen
                    val rect = java.awt.Rectangle(origin.x, origin.y, comp.width, comp.height)

                    assertNull(
                        dragManager.hitTestTopTabInContentArea(
                            window.frame,
                            window.tabbed,
                            tabbedPane,
                            idxA,
                            edgePoint(rect, DockZone.Center),
                        )
                    )

                    val target = assertIs<DropTarget.ConvertTabToSplitTarget>(
                        dragManager.hitTestTopTabInContentArea(
                            window.frame,
                            window.tabbed,
                            tabbedPane,
                            idxA,
                            edgePoint(rect, zone),
                        )
                    )
                    assertSame(tabB, target.existingTab)
                    assertEquals(zone, target.zone)

                    dragManager.commitTopTabDrop(window.frame, window.tabbed, tabbedPane, idxA, target)

                    val container = assertIs<SplitContainerTab>(window.tabs.getSelectedTerminalTab())
                    assertEquals(2, container.paneCount())
                    assertSame(tabA, container.getActiveTab())
                    assertFalse(Disposer.isDisposed(tabA))
                    assertFalse(Disposer.isDisposed(tabB))
                    assertTrue(window.tabs.getTerminalTabs().contains(tabC))

                    val branch = assertIs<BranchNode>(container.treeModel.root)
                    assertEquals(expectedDirection, branch.direction)
                    val firstTab = (branch.first as PaneNode).tab
                    val secondTab = (branch.second as PaneNode).tab
                    if (expectDraggedFirst) {
                        assertSame(tabA, firstTab)
                        assertSame(tabB, secondTab)
                    } else {
                        assertSame(tabB, firstTab)
                        assertSame(tabA, secondTab)
                    }
                } finally {
                    window.frame.isVisible = false
                }
            }
        }

        // 3. Last-tab fallback pairs C with preceding neighbor B and leaves A untouched
        withWindow { window ->
            val tabA = TestHostTab(window.scope, "tab-a")
            val tabB = TestHostTab(window.scope, "tab-b")
            val tabC = TestHostTab(window.scope, "tab-c")
            window.tabs.addTerminalTab(tabA, selected = false)
            window.tabs.addTerminalTab(tabB, selected = false)
            window.tabs.addTerminalTab(tabC, selected = true)

            try {
                window.frame.setSize(1000, 700)
                window.frame.isVisible = true
                window.frame.validate()

                val tabbedPane = assertNotNull(window.frame.getData(DataProviders.TabbedPane))
                val idxC = window.tabs.indexOfTerminalTab(tabC)
                val comp = tabC.getJComponent()
                val origin = comp.locationOnScreen
                val rect = java.awt.Rectangle(origin.x, origin.y, comp.width, comp.height)

                val target = assertIs<DropTarget.ConvertTabToSplitTarget>(
                    dragManager.hitTestTopTabInContentArea(
                        window.frame,
                        window.tabbed,
                        tabbedPane,
                        idxC,
                        edgePoint(rect, DockZone.Right),
                    )
                )
                assertSame(tabB, target.existingTab)

                dragManager.commitTopTabDrop(window.frame, window.tabbed, tabbedPane, idxC, target)

                val container = assertIs<SplitContainerTab>(window.tabs.getSelectedTerminalTab())
                assertEquals(2, container.paneCount())
                assertTrue(container.containsTab(tabB))
                assertTrue(container.containsTab(tabC))
                assertTrue(window.tabs.getTerminalTabs().contains(tabA))
                val branch = assertIs<BranchNode>(container.treeModel.root)
                assertSame(tabB, (branch.first as PaneNode).tab)
                assertSame(tabC, (branch.second as PaneNode).tab)
            } finally {
                window.frame.isVisible = false
            }
        }

        // 4. Skips non-splittable middle SplitContainerTab to pair A with B
        withWindow { window ->
            val tabA = TestHostTab(window.scope, "tab-a")
            val middleWs = SplitContainerTab(window.scope).apply {
                addTab(TestHostTab(window.scope, "ws-inner"))
            }
            val tabB = TestHostTab(window.scope, "tab-b")
            window.tabs.addTerminalTab(tabA, selected = true)
            window.tabs.addTerminalTab(middleWs, selected = false)
            window.tabs.addTerminalTab(tabB, selected = false)
            window.tabs.setSelectedTerminalTab(tabA)

            try {
                window.frame.setSize(1000, 700)
                window.frame.isVisible = true
                window.frame.validate()

                val tabbedPane = assertNotNull(window.frame.getData(DataProviders.TabbedPane))
                val idxA = window.tabs.indexOfTerminalTab(tabA)
                val comp = tabA.getJComponent()
                val origin = comp.locationOnScreen
                val rect = java.awt.Rectangle(origin.x, origin.y, comp.width, comp.height)

                val target = assertIs<DropTarget.ConvertTabToSplitTarget>(
                    dragManager.hitTestTopTabInContentArea(
                        window.frame,
                        window.tabbed,
                        tabbedPane,
                        idxA,
                        edgePoint(rect, DockZone.Bottom),
                    )
                )
                assertSame(tabB, target.existingTab)

                dragManager.commitTopTabDrop(window.frame, window.tabbed, tabbedPane, idxA, target)

                val container = assertIs<SplitContainerTab>(window.tabs.getSelectedTerminalTab())
                assertEquals(2, container.paneCount())
                assertTrue(container.containsTab(tabA))
                assertTrue(container.containsTab(tabB))
                assertTrue(window.tabs.getTerminalTabs().contains(middleWs))
            } finally {
                window.frame.isVisible = false
            }
        }
    }

    @Test
    fun `closing multi-pane workspace via close button or middle-click always prompts once without double prompt`() {
        fun captureConfirmDialogs(answer: Int, action: () -> Unit): List<String> {
            val messages = mutableListOf<String>()
            val seenPanes = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<JOptionPane, Boolean>())
            fun findOptionPane(component: Component): JOptionPane? {
                if (component is JOptionPane) return component
                return (component as? Container)?.components?.firstNotNullOfOrNull(::findOptionPane)
            }
            val timer = Timer(20) {
                for (dialog in Window.getWindows().filterIsInstance<JDialog>().filter { it.isShowing }) {
                    findOptionPane(dialog)?.let { pane ->
                        if (seenPanes.add(pane)) {
                            val text = (pane.message as? JTextComponent)?.text ?: pane.message?.toString().orEmpty()
                            messages.add(text)
                            pane.value = answer
                        }
                    }
                }
            }
            timer.start()
            try {
                action()
            } finally {
                timer.stop()
            }
            return messages
        }

        // 1. confirmTabClose = false: 2-pane workspace prompts on close callback & middle-click; cancel keeps alive, OK disposes all
        withWindow { window ->
            val appearance = DatabaseManager.getInstance().appearance
            val oldConfirm = appearance.confirmTabClose
            appearance.confirmTabClose = false
            try {
                val tab1 = TestHostTab(window.scope, "ws-close-1")
                val tab2 = TestHostTab(window.scope, "ws-close-2")
                val ws = window.tabbed.createWorkspaceTab(listOf(tab1, tab2), selected = true)
                val tabbedPane = assertNotNull(window.frame.getData(DataProviders.TabbedPane))
                val wsIndex = window.tabs.indexOfTerminalTab(ws)
                assertTrue(wsIndex >= 0)

                // Close callback -> Cancel
                val cancelClosePrompts = captureConfirmDialogs(JOptionPane.CANCEL_OPTION) {
                    tabbedPane.tabCloseCallback?.accept(tabbedPane, wsIndex)
                }
                assertEquals(1, cancelClosePrompts.size)
                assertTrue(cancelClosePrompts.first().contains("2"))
                assertTrue(window.tabs.getTerminalTabs().contains(ws))
                assertFalse(Disposer.isDisposed(ws))
                assertFalse(Disposer.isDisposed(tab1))
                assertFalse(Disposer.isDisposed(tab2))

                // Middle-click -> Cancel
                window.frame.setSize(1000, 700)
                window.frame.isVisible = true
                window.frame.validate()
                val wsBounds = assertNotNull(tabbedPane.getBoundsAt(wsIndex))
                val middleClickEvent = MouseEvent(
                    tabbedPane,
                    MouseEvent.MOUSE_CLICKED,
                    System.currentTimeMillis(),
                    0,
                    wsBounds.x + wsBounds.width / 2,
                    wsBounds.y + wsBounds.height / 2,
                    1,
                    false,
                    MouseEvent.BUTTON2,
                )
                val cancelMiddlePrompts = captureConfirmDialogs(JOptionPane.CANCEL_OPTION) {
                    tabbedPane.mouseListeners.forEach { it.mouseClicked(middleClickEvent) }
                }
                assertEquals(1, cancelMiddlePrompts.size)
                assertTrue(cancelMiddlePrompts.first().contains("2"))
                assertTrue(window.tabs.getTerminalTabs().contains(ws))
                assertFalse(Disposer.isDisposed(ws))

                // Middle-click -> OK closes & disposes workspace + all child tabs
                val okMiddlePrompts = captureConfirmDialogs(JOptionPane.OK_OPTION) {
                    tabbedPane.mouseListeners.forEach { it.mouseClicked(middleClickEvent) }
                }
                assertEquals(1, okMiddlePrompts.size)
                assertFalse(window.tabs.getTerminalTabs().contains(ws))
                assertTrue(Disposer.isDisposed(ws))
                assertTrue(Disposer.isDisposed(tab1))
                assertTrue(Disposer.isDisposed(tab2))
            } finally {
                window.frame.isVisible = false
                appearance.confirmTabClose = oldConfirm
            }
        }

        // 2. confirmTabClose = true: 2-pane workspace prompts ONCE with multi-session prompt (no double prompt)
        withWindow { window ->
            val appearance = DatabaseManager.getInstance().appearance
            val oldConfirm = appearance.confirmTabClose
            appearance.confirmTabClose = true
            try {
                val tab1 = TestHostTab(window.scope, "ws-dbl-1")
                val tab2 = TestHostTab(window.scope, "ws-dbl-2")
                val ws = window.tabbed.createWorkspaceTab(listOf(tab1, tab2), selected = true)
                val tabbedPane = assertNotNull(window.frame.getData(DataProviders.TabbedPane))
                val wsIndex = window.tabs.indexOfTerminalTab(ws)

                val cancelPrompts = captureConfirmDialogs(JOptionPane.CANCEL_OPTION) {
                    tabbedPane.tabCloseCallback?.accept(tabbedPane, wsIndex)
                }
                assertEquals(1, cancelPrompts.size)
                assertTrue(cancelPrompts.first().contains("2"))
                assertTrue(window.tabs.getTerminalTabs().contains(ws))

                val okPrompts = captureConfirmDialogs(JOptionPane.OK_OPTION) {
                    tabbedPane.tabCloseCallback?.accept(tabbedPane, wsIndex)
                }
                assertEquals(1, okPrompts.size)
                assertFalse(window.tabs.getTerminalTabs().contains(ws))
                assertTrue(Disposer.isDisposed(ws))
                assertTrue(Disposer.isDisposed(tab1))
                assertTrue(Disposer.isDisposed(tab2))
            } finally {
                appearance.confirmTabClose = oldConfirm
            }
        }

        // 3. confirmTabClose = false: 1-pane or 0-pane workspace closes without multi-session confirm prompt
        withWindow { window ->
            val appearance = DatabaseManager.getInstance().appearance
            val oldConfirm = appearance.confirmTabClose
            appearance.confirmTabClose = false
            try {
                val singleTab = TestHostTab(window.scope, "ws-single")
                val singleWs = window.tabbed.createWorkspaceTab(listOf(singleTab), selected = true)
                val emptyWs = window.tabbed.createWorkspaceTab(selected = false)
                val tabbedPane = assertNotNull(window.frame.getData(DataProviders.TabbedPane))

                val singlePrompts = captureConfirmDialogs(JOptionPane.CANCEL_OPTION) {
                    tabbedPane.tabCloseCallback?.accept(tabbedPane, window.tabs.indexOfTerminalTab(singleWs))
                }
                assertTrue(singlePrompts.isEmpty())
                assertTrue(Disposer.isDisposed(singleWs))
                assertTrue(Disposer.isDisposed(singleTab))

                val emptyPrompts = captureConfirmDialogs(JOptionPane.CANCEL_OPTION) {
                    tabbedPane.tabCloseCallback?.accept(tabbedPane, window.tabs.indexOfTerminalTab(emptyWs))
                }
                assertTrue(emptyPrompts.isEmpty())
                assertTrue(Disposer.isDisposed(emptyWs))
            } finally {
                appearance.confirmTabClose = oldConfirm
            }
        }
    }
}

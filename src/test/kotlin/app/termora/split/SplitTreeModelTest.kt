package app.termora.split

import app.termora.PropertyTerminalTab
import app.termora.TerminalTab
import app.termora.terminal.DataKey
import java.awt.Component
import java.awt.Graphics
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JPanel
import kotlin.test.*

class SplitTreeModelTest {

    private class StubTab(private val label: String) : PropertyTerminalTab() {
        private val component = JPanel()
        override fun getTitle(): String = label
        override fun getIcon(): Icon = EmptyIcon
        override fun getJComponent(): JComponent = component
        override fun <T : Any> getData(dataKey: DataKey<T>): T? = null
        override fun dispose() = Unit
    }

    private object EmptyIcon : Icon {
        override fun paintIcon(c: Component?, g: Graphics?, x: Int, y: Int) = Unit
        override fun getIconWidth(): Int = 16
        override fun getIconHeight(): Int = 16
    }

    private fun newTabs(count: Int): List<StubTab> = (1..count).map { StubTab("tab-$it") }

    private fun buildSequentialModel(tabs: List<TerminalTab>): Pair<SplitTreeModel, List<PaneNode>> {
        val model = SplitTreeModel()
        val nodes = tabs.map { tab ->
            model.addOrSplit(tab, targetPaneId = model.panes().lastOrNull()?.id)
        }
        return model to nodes
    }

    @Test
    fun `empty model and first pane insertion`() {
        val model = SplitTreeModel()
        assertTrue(model.isEmpty())
        assertEquals(0, model.paneCount())
        assertTrue(model.panes().isEmpty())
        assertNull(model.findPaneById("missing"))

        val tab = StubTab("first")
        val pane = model.addOrSplit(tab)

        assertFalse(model.isEmpty())
        assertEquals(1, model.paneCount())
        assertSame(pane, model.root)
        assertSame(pane, model.findPane(tab))
        assertSame(pane, model.findPaneById(pane.id))
        assertEquals(listOf(pane), model.panes())
    }

    @Test
    fun `split horizontal and vertical respects target placement and clamps ratio`() {
        val (t1, t2, t3, t4) = newTabs(4)
        val model = SplitTreeModel()
        val p1 = model.addOrSplit(t1)

        val p2 = model.addOrSplit(
            tab = t2,
            targetPaneId = p1.id,
            direction = SplitDirection.Horizontal,
            placeNewFirst = false,
            ratio = 0.7,
        )
        val rootAfterTwo = assertIs<BranchNode>(model.root)
        assertEquals(SplitDirection.Horizontal, rootAfterTwo.direction)
        assertSame(p1, rootAfterTwo.first)
        assertSame(p2, rootAfterTwo.second)
        assertEquals(0.7, rootAfterTwo.ratio, 1e-9)

        val p3 = model.addOrSplit(
            tab = t3,
            targetPaneId = p2.id,
            direction = SplitDirection.Vertical,
            placeNewFirst = true,
            ratio = 0.01,
        )
        val rightBranch = assertIs<BranchNode>(rootAfterTwo.second)
        assertEquals(SplitDirection.Vertical, rightBranch.direction)
        assertSame(p3, rightBranch.first)
        assertSame(p2, rightBranch.second)
        assertEquals(0.08, rightBranch.ratio, 1e-9)

        val p4 = model.addOrSplit(
            tab = t4,
            targetPaneId = null,
            direction = SplitDirection.Vertical,
            placeNewFirst = false,
            ratio = 0.99,
        )
        val rootAfterFour = assertIs<BranchNode>(model.root)
        assertEquals(SplitDirection.Vertical, rootAfterFour.direction)
        assertSame(rootAfterTwo, rootAfterFour.first)
        assertSame(p4, rootAfterFour.second)
        assertEquals(0.92, rootAfterFour.ratio, 1e-9)

        assertEquals(listOf(p1, p3, p2, p4), model.panes())
    }

    @Test
    fun `removePane collapses redundant branch and clears root on last pane`() {
        val (t1, t2, t3) = newTabs(3)
        val model = SplitTreeModel()
        val p1 = model.addOrSplit(t1)
        val p2 = model.addOrSplit(t2, p1.id, SplitDirection.Horizontal)
        val p3 = model.addOrSplit(t3, p2.id, SplitDirection.Vertical)

        assertNull(model.removePane("non-existent"))
        assertEquals(3, model.paneCount())

        assertSame(t2, model.removePane(p2.id))
        val rootAfterFirstRemove = assertIs<BranchNode>(model.root)
        assertSame(p1, rootAfterFirstRemove.first)
        assertSame(p3, rootAfterFirstRemove.second)
        assertEquals(2, model.paneCount())

        assertSame(t1, model.removePane(p1.id))
        assertSame(p3, model.root)
        assertEquals(1, model.paneCount())

        assertSame(t3, model.removePane(p3.id))
        assertNull(model.root)
        assertTrue(model.isEmpty())
        assertEquals(0, model.paneCount())
    }

    @Test
    fun `replaceTab swaps tab instance while preserving pane id and structure`() {
        val (t1, t2, tNew) = newTabs(3)
        val model = SplitTreeModel()
        val p1 = model.addOrSplit(t1)
        val p2 = model.addOrSplit(t2, p1.id, SplitDirection.Horizontal, ratio = 0.4)

        assertNull(model.replaceTab("missing", tNew))
        val replaced = model.replaceTab(p2.id, tNew)

        assertSame(t2, replaced)
        assertSame(tNew, model.findPaneById(p2.id)?.tab)
        assertNull(model.findPane(t2))
        assertEquals(p2.id, model.findPane(tNew)?.id)
        val root = assertIs<BranchNode>(model.root)
        assertEquals(0.4, root.ratio, 1e-9)
    }

    @Test
    fun `swapPanes exchanges tabs without altering pane ids or branch ratios`() {
        val (t1, t2, t3) = newTabs(3)
        val model = SplitTreeModel()
        val p1 = model.addOrSplit(t1)
        val p2 = model.addOrSplit(t2, p1.id, SplitDirection.Horizontal, ratio = 0.35)
        val p3 = model.addOrSplit(t3, p2.id, SplitDirection.Vertical, ratio = 0.65)

        assertFalse(model.swapPanes(p1.id, p1.id))
        assertFalse(model.swapPanes(p1.id, "missing"))
        assertTrue(model.swapPanes(p1.id, p3.id))

        assertSame(t3, p1.tab)
        assertSame(t2, p2.tab)
        assertSame(t1, p3.tab)
        assertSame(p1, model.findPaneById(p1.id))
        assertSame(p3, model.findPaneById(p3.id))

        val root = assertIs<BranchNode>(model.root)
        assertEquals(0.35, root.ratio, 1e-9)
        val right = assertIs<BranchNode>(root.second)
        assertEquals(0.65, right.ratio, 1e-9)
    }

    @Test
    fun `movePane guards single pane and self drop`() {
        val (t1, t2) = newTabs(2)
        val singleModel = SplitTreeModel()
        val single = singleModel.addOrSplit(t1)
        assertFalse(singleModel.movePane(single.id, single.id, DockZone.Left))
        assertFalse(singleModel.movePane(single.id, "other", DockZone.Right))

        val twoModel = SplitTreeModel()
        val p1 = twoModel.addOrSplit(t1)
        val p2 = twoModel.addOrSplit(t2, p1.id, SplitDirection.Horizontal)

        for (zone in DockZone.entries) {
            assertFalse(twoModel.movePane(p1.id, p1.id, zone), "Expected self-drop rejected for $zone")
        }
        assertFalse(twoModel.movePane(p1.id, "missing", DockZone.Left))
        assertFalse(twoModel.movePane("missing", p2.id, DockZone.Left))
        assertEquals(listOf(p1, p2), twoModel.panes())
    }

    @Test
    fun `movePane handles all four edges and center swap`() {
        val edgeCases = listOf(
            Triple(DockZone.Left, SplitDirection.Horizontal, true),
            Triple(DockZone.Right, SplitDirection.Horizontal, false),
            Triple(DockZone.Top, SplitDirection.Vertical, true),
            Triple(DockZone.Bottom, SplitDirection.Vertical, false),
        )

        for ((zone, expectedDirection, expectSourceFirst) in edgeCases) {
            val tabs = newTabs(3)
            val (model, nodes) = buildSequentialModel(tabs)
            val source = nodes[0]
            val target = nodes[2]

            assertTrue(model.movePane(source.id, target.id, zone), "Failed moving for $zone")
            assertEquals(3, model.paneCount(), "Pane count changed for $zone")
            assertEquals(tabs.toSet(), model.panes().map { it.tab }.toSet())

            val movedNode = model.findPaneById(source.id)
            assertNotNull(movedNode, "Source paneId should be preserved for $zone")
            assertSame(source.tab, movedNode.tab)

            val root = assertIs<BranchNode>(model.root)
            val splitContainingTarget = assertIs<BranchNode>(root.second)
            assertEquals(expectedDirection, splitContainingTarget.direction)
            if (expectSourceFirst) {
                assertSame(movedNode, splitContainingTarget.first)
                assertSame(target, splitContainingTarget.second)
            } else {
                assertSame(target, splitContainingTarget.first)
                assertSame(movedNode, splitContainingTarget.second)
            }
        }

        val tabs = newTabs(3)
        val (centerModel, nodes) = buildSequentialModel(tabs)
        assertTrue(centerModel.movePane(nodes[0].id, nodes[2].id, DockZone.Center))
        assertSame(tabs[2], nodes[0].tab)
        assertSame(tabs[1], nodes[1].tab)
        assertSame(tabs[0], nodes[2].tab)
    }

    @Test
    fun `all six presets preserve all tabs in order across 1, 2, 3, 4, and 6 panes`() {
        for (count in listOf(1, 2, 3, 4, 6)) {
            for (preset in SplitPreset.entries) {
                val tabs = newTabs(count)
                val (model, nodes) = buildSequentialModel(tabs)
                val originalRoot = model.root

                model.applyPreset(preset)

                assertEquals(count, model.paneCount(), "Count mismatch for $preset on $count panes")
                assertEquals(
                    tabs,
                    model.panes().map { it.tab },
                    "Pre-order tabs changed for $preset on $count panes",
                )

                if (count == 1) {
                    assertSame(originalRoot, model.root, "Single pane should be no-op for $preset")
                    continue
                }

                val root = assertIs<BranchNode>(model.root)
                when (preset) {
                    SplitPreset.TwoColumns -> {
                        assertEquals(SplitDirection.Horizontal, root.direction)
                        assertSame(nodes[0], root.first)
                        if (count >= 3) {
                            assertEquals(SplitDirection.Vertical, assertIs<BranchNode>(root.second).direction)
                        }
                    }

                    SplitPreset.ThreeColumns -> {
                        assertEquals(SplitDirection.Horizontal, root.direction)
                        assertSame(nodes[0], root.first)
                        if (count == 2) {
                            assertEquals(0.5, root.ratio, 1e-9)
                            assertSame(nodes[1], root.second)
                        } else {
                            assertEquals(1.0 / 3.0, root.ratio, 1e-9)
                            val right = assertIs<BranchNode>(root.second)
                            assertEquals(SplitDirection.Horizontal, right.direction)
                            assertEquals(0.5, right.ratio, 1e-9)
                            assertSame(nodes[1], right.first)
                            if (count >= 4) {
                                assertEquals(SplitDirection.Vertical, assertIs<BranchNode>(right.second).direction)
                            }
                        }
                    }

                    SplitPreset.TwoRows -> {
                        assertEquals(SplitDirection.Vertical, root.direction)
                        assertSame(nodes[0], root.first)
                        if (count >= 3) {
                            assertEquals(SplitDirection.Horizontal, assertIs<BranchNode>(root.second).direction)
                        }
                    }

                    SplitPreset.Grid2x2 -> {
                        if (count == 2) {
                            assertEquals(SplitDirection.Horizontal, root.direction)
                            assertSame(nodes[0], root.first)
                            assertSame(nodes[1], root.second)
                        } else {
                            assertEquals(SplitDirection.Vertical, root.direction)
                            val top = assertIs<BranchNode>(root.first)
                            assertEquals(SplitDirection.Horizontal, top.direction)
                            assertSame(nodes[0], top.first)
                            assertSame(nodes[1], top.second)
                            if (count == 3) {
                                assertSame(nodes[2], root.second)
                            } else {
                                assertEquals(SplitDirection.Horizontal, assertIs<BranchNode>(root.second).direction)
                            }
                        }
                    }

                    SplitPreset.OneLeftTwoRight -> {
                        assertEquals(SplitDirection.Horizontal, root.direction)
                        assertEquals(0.5, root.ratio, 1e-9)
                        assertSame(nodes[0], root.first)
                        if (count >= 3) {
                            assertEquals(SplitDirection.Vertical, assertIs<BranchNode>(root.second).direction)
                        }
                    }

                    SplitPreset.OneTopTwoBottom -> {
                        assertEquals(SplitDirection.Vertical, root.direction)
                        assertEquals(0.5, root.ratio, 1e-9)
                        assertSame(nodes[0], root.first)
                        if (count >= 3) {
                            assertEquals(SplitDirection.Horizontal, assertIs<BranchNode>(root.second).direction)
                        }
                    }
                }
            }
        }
    }
}

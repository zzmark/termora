package app.termora.split

import app.termora.TerminalTab
import app.termora.WelcomePanel
import app.termora.plugin.internal.rdp.RDPTerminalTab
import app.termora.randomUUID

enum class SplitDirection {
    Horizontal,
    Vertical,
}

enum class DockZone {
    Left,
    Right,
    Top,
    Bottom,
    Center,
}

enum class SplitPreset {
    TwoColumns,
    ThreeColumns,
    TwoRows,
    Grid2x2,
    OneLeftTwoRight,
    OneTopTwoBottom,
}

sealed class SplitNode {
    abstract val id: String
}

class PaneNode(
    override val id: String = randomUUID(),
    var tab: TerminalTab,
) : SplitNode()

class BranchNode(
    override val id: String = randomUUID(),
    var direction: SplitDirection,
    var first: SplitNode,
    var second: SplitNode,
    var ratio: Double = 0.5,
) : SplitNode()

class SplitTreeModel(var root: SplitNode? = null) {

    companion object {
        private const val MIN_RATIO = 0.08
        private const val MAX_RATIO = 0.92
    }

    fun isEmpty(): Boolean = root == null

    fun paneCount(): Int = countPanes(root)

    fun panes(): List<PaneNode> {
        val result = mutableListOf<PaneNode>()
        collectPanes(root, result)
        return result
    }

    fun findPane(tab: TerminalTab): PaneNode? {
        return findPane(root) { it.tab == tab }
    }

    fun findPaneById(paneId: String): PaneNode? {
        return findPane(root) { it.id == paneId }
    }

    fun addOrSplit(
        tab: TerminalTab,
        targetPaneId: String? = null,
        direction: SplitDirection = SplitDirection.Horizontal,
        placeNewFirst: Boolean = false,
        ratio: Double = 0.5,
    ): PaneNode {
        val newPane = PaneNode(tab = tab)
        insertPane(newPane, targetPaneId, direction, placeNewFirst, ratio)
        return newPane
    }

    fun removePane(paneId: String): TerminalTab? {
        val currentRoot = root ?: return null
        val (newRoot, removedTab) = removeFromNode(currentRoot, paneId)
        root = newRoot
        return removedTab
    }

    fun replaceTab(paneId: String, newTab: TerminalTab): TerminalTab? {
        val pane = findPaneById(paneId) ?: return null
        val oldTab = pane.tab
        pane.tab = newTab
        return oldTab
    }

    fun swapPanes(paneIdA: String, paneIdB: String): Boolean {
        if (paneIdA == paneIdB) return false
        val paneA = findPaneById(paneIdA) ?: return false
        val paneB = findPaneById(paneIdB) ?: return false
        val temp = paneA.tab
        paneA.tab = paneB.tab
        paneB.tab = temp
        return true
    }

    fun movePane(sourcePaneId: String, targetPaneId: String, zone: DockZone): Boolean {
        if (paneCount() < 2) return false
        if (sourcePaneId == targetPaneId) return false
        if (findPaneById(sourcePaneId) == null || findPaneById(targetPaneId) == null) {
            return false
        }

        if (zone == DockZone.Center) {
            return swapPanes(sourcePaneId, targetPaneId)
        }

        val removedTab = removePane(sourcePaneId) ?: return false
        val (direction, placeNewFirst) = when (zone) {
            DockZone.Left -> SplitDirection.Horizontal to true
            DockZone.Right -> SplitDirection.Horizontal to false
            DockZone.Top -> SplitDirection.Vertical to true
            DockZone.Bottom -> SplitDirection.Vertical to false
            DockZone.Center -> return false
        }

        // Preserve sourcePaneId across moves so wrappers and titles remain associated with the pane.
        val movedPane = PaneNode(id = sourcePaneId, tab = removedTab)
        insertPane(movedPane, targetPaneId, direction, placeNewFirst, 0.5)
        return true
    }

    fun applyPreset(preset: SplitPreset) {
        val existingPanes = panes()
        if (existingPanes.size <= 1) return

        root = when (preset) {
            SplitPreset.TwoColumns -> BranchNode(
                direction = SplitDirection.Horizontal,
                first = existingPanes[0],
                second = stackNodes(existingPanes.subList(1, existingPanes.size), SplitDirection.Vertical),
                ratio = 0.5,
            )

            SplitPreset.ThreeColumns -> {
                if (existingPanes.size == 2) {
                    BranchNode(
                        direction = SplitDirection.Horizontal,
                        first = existingPanes[0],
                        second = existingPanes[1],
                        ratio = 0.5,
                    )
                } else {
                    val thirdColumn = stackNodes(
                        existingPanes.subList(2, existingPanes.size),
                        SplitDirection.Vertical,
                    )
                    val rightTwo = BranchNode(
                        direction = SplitDirection.Horizontal,
                        first = existingPanes[1],
                        second = thirdColumn,
                        ratio = 0.5,
                    )
                    BranchNode(
                        direction = SplitDirection.Horizontal,
                        first = existingPanes[0],
                        second = rightTwo,
                        ratio = 1.0 / 3.0,
                    )
                }
            }

            SplitPreset.TwoRows -> BranchNode(
                direction = SplitDirection.Vertical,
                first = existingPanes[0],
                second = stackNodes(existingPanes.subList(1, existingPanes.size), SplitDirection.Horizontal),
                ratio = 0.5,
            )

            SplitPreset.Grid2x2 -> when (existingPanes.size) {
                2 -> BranchNode(
                    direction = SplitDirection.Horizontal,
                    first = existingPanes[0],
                    second = existingPanes[1],
                    ratio = 0.5,
                )

                3 -> BranchNode(
                    direction = SplitDirection.Vertical,
                    first = BranchNode(
                        direction = SplitDirection.Horizontal,
                        first = existingPanes[0],
                        second = existingPanes[1],
                        ratio = 0.5,
                    ),
                    second = existingPanes[2],
                    ratio = 0.5,
                )

                else -> BranchNode(
                    direction = SplitDirection.Vertical,
                    first = BranchNode(
                        direction = SplitDirection.Horizontal,
                        first = existingPanes[0],
                        second = existingPanes[1],
                        ratio = 0.5,
                    ),
                    second = stackNodes(existingPanes.subList(2, existingPanes.size), SplitDirection.Horizontal),
                    ratio = 0.5,
                )
            }

            SplitPreset.OneLeftTwoRight -> BranchNode(
                direction = SplitDirection.Horizontal,
                first = existingPanes[0],
                second = stackNodes(existingPanes.subList(1, existingPanes.size), SplitDirection.Vertical),
                ratio = 0.5,
            )

            SplitPreset.OneTopTwoBottom -> BranchNode(
                direction = SplitDirection.Vertical,
                first = existingPanes[0],
                second = stackNodes(existingPanes.subList(1, existingPanes.size), SplitDirection.Horizontal),
                ratio = 0.5,
            )
        }
    }

    private fun insertPane(
        newPane: PaneNode,
        targetPaneId: String?,
        direction: SplitDirection,
        placeNewFirst: Boolean,
        ratio: Double,
    ) {
        val currentRoot = root
        if (currentRoot == null) {
            root = newPane
            return
        }

        val clampedRatio = ratio.coerceIn(MIN_RATIO, MAX_RATIO)
        if (targetPaneId != null) {
            val (updatedRoot, inserted) = splitTargetNode(
                node = currentRoot,
                targetId = targetPaneId,
                newPane = newPane,
                direction = direction,
                placeNewFirst = placeNewFirst,
                ratio = clampedRatio,
            )
            if (inserted) {
                root = updatedRoot
                return
            }
        }

        root = createBranch(direction, currentRoot, newPane, placeNewFirst, clampedRatio)
    }

    private fun splitTargetNode(
        node: SplitNode,
        targetId: String,
        newPane: PaneNode,
        direction: SplitDirection,
        placeNewFirst: Boolean,
        ratio: Double,
    ): Pair<SplitNode, Boolean> {
        if (node.id == targetId) {
            return createBranch(direction, node, newPane, placeNewFirst, ratio) to true
        }
        if (node is BranchNode) {
            val (newFirst, insertedFirst) = splitTargetNode(
                node.first,
                targetId,
                newPane,
                direction,
                placeNewFirst,
                ratio,
            )
            if (insertedFirst) {
                node.first = newFirst
                return node to true
            }
            val (newSecond, insertedSecond) = splitTargetNode(
                node.second,
                targetId,
                newPane,
                direction,
                placeNewFirst,
                ratio,
            )
            if (insertedSecond) {
                node.second = newSecond
                return node to true
            }
        }
        return node to false
    }

    private fun createBranch(
        direction: SplitDirection,
        existingNode: SplitNode,
        newNode: SplitNode,
        placeNewFirst: Boolean,
        ratio: Double,
    ): BranchNode {
        return BranchNode(
            direction = direction,
            first = if (placeNewFirst) newNode else existingNode,
            second = if (placeNewFirst) existingNode else newNode,
            ratio = ratio,
        )
    }

    private fun removeFromNode(node: SplitNode, paneId: String): Pair<SplitNode?, TerminalTab?> {
        return when (node) {
            is PaneNode -> {
                if (node.id == paneId) null to node.tab else node to null
            }

            is BranchNode -> {
                val (newFirst, removedFirst) = removeFromNode(node.first, paneId)
                if (removedFirst != null) {
                    if (newFirst == null) {
                        return node.second to removedFirst
                    }
                    node.first = newFirst
                    return node to removedFirst
                }

                val (newSecond, removedSecond) = removeFromNode(node.second, paneId)
                if (removedSecond != null) {
                    if (newSecond == null) {
                        return node.first to removedSecond
                    }
                    node.second = newSecond
                    return node to removedSecond
                }

                node to null
            }
        }
    }

    private fun stackNodes(nodes: List<SplitNode>, direction: SplitDirection): SplitNode {
        require(nodes.isNotEmpty())
        var current = nodes.last()
        for (i in nodes.size - 2 downTo 0) {
            val remaining = nodes.size - i
            val ratio = (1.0 / remaining).coerceIn(MIN_RATIO, MAX_RATIO)
            current = BranchNode(
                direction = direction,
                first = nodes[i],
                second = current,
                ratio = ratio,
            )
        }
        return current
    }

    private fun countPanes(node: SplitNode?): Int {
        return when (node) {
            null -> 0
            is PaneNode -> 1
            is BranchNode -> countPanes(node.first) + countPanes(node.second)
        }
    }

    private fun collectPanes(node: SplitNode?, out: MutableList<PaneNode>) {
        when (node) {
            null -> Unit
            is PaneNode -> out.add(node)
            is BranchNode -> {
                collectPanes(node.first, out)
                collectPanes(node.second, out)
            }
        }
    }

    private fun findPane(node: SplitNode?, predicate: (PaneNode) -> Boolean): PaneNode? {
        return when (node) {
            null -> null
            is PaneNode -> if (predicate(node)) node else null
            is BranchNode -> findPane(node.first, predicate) ?: findPane(node.second, predicate)
        }
    }
}

object SplitSupport {
    fun canSplit(tab: TerminalTab): Boolean {
        return tab !is SplitContainerTab && tab !is WelcomePanel && tab !is RDPTerminalTab && tab.canClose()
    }
}

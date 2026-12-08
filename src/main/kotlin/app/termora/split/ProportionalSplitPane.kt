package app.termora.split

import java.awt.Component
import javax.swing.JSplitPane
import kotlin.math.roundToInt

/**
 * Proportional [JSplitPane] backed by a [BranchNode] that guards against Swing's
 * initial 0x0 layout resetting [dividerLocation] to zero.
 */
class ProportionalSplitPane(
    val branch: BranchNode,
    firstComponent: Component? = null,
    secondComponent: Component? = null,
) : JSplitPane(
    if (branch.direction == SplitDirection.Horizontal) HORIZONTAL_SPLIT else VERTICAL_SPLIT,
    true,
    firstComponent,
    secondComponent,
) {
    companion object {
        private const val MIN_RATIO = 0.08
        private const val MAX_RATIO = 0.92
        private const val DEFAULT_DIVIDER_SIZE = 4
    }

    private var isApplyingLayout = false
    private var hasAppliedInitialRatio = false

    init {
        configureAppearance()
        resizeWeight = branch.ratio.coerceIn(MIN_RATIO, MAX_RATIO)

        addPropertyChangeListener(DIVIDER_LOCATION_PROPERTY) { evt ->
            if (isApplyingLayout || !hasAppliedInitialRatio) return@addPropertyChangeListener
            if (evt.oldValue == evt.newValue) return@addPropertyChangeListener

            val available = availableSize()
            if (available <= 0) return@addPropertyChangeListener

            val newLocation = (evt.newValue as? Int) ?: dividerLocation
            if (newLocation < 0) return@addPropertyChangeListener

            val updatedRatio = (newLocation.toDouble() / available.toDouble()).coerceIn(MIN_RATIO, MAX_RATIO)
            branch.ratio = updatedRatio
            resizeWeight = updatedRatio
        }
    }

    override fun doLayout() {
        val available = availableSize()
        if (!hasAppliedInitialRatio && available > 0) {
            applyBranchRatio(available)
        }

        isApplyingLayout = true
        try {
            super.doLayout()
        } finally {
            isApplyingLayout = false
        }
    }

    override fun updateUI() {
        super.updateUI()
        configureAppearance()
    }

    private fun configureAppearance() {
        dividerSize = DEFAULT_DIVIDER_SIZE
        border = null
        isContinuousLayout = true
    }

    private fun availableSize(): Int {
        val total = if (orientation == HORIZONTAL_SPLIT) width else height
        return (total - dividerSize).coerceAtLeast(0)
    }

    private fun applyBranchRatio(available: Int) {
        val clampedRatio = branch.ratio.coerceIn(MIN_RATIO, MAX_RATIO)
        val targetLocation = (available * clampedRatio).roundToInt().coerceIn(0, available)
        isApplyingLayout = true
        try {
            resizeWeight = clampedRatio
            setDividerLocation(targetLocation)
            hasAppliedInitialRatio = true
        } finally {
            isApplyingLayout = false
        }
    }
}

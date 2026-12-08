package app.termora.split

import app.termora.GlassPaneExtension
import app.termora.I18n
import app.termora.WindowScope
import app.termora.setupAntialiasing
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.geom.RoundRectangle2D
import javax.swing.JComponent
import javax.swing.UIManager
import kotlin.math.max

/**
 * Paints live drag-and-drop insertion indicators, workspace highlights, and split dock previews
 * onto the target [app.termora.TermoraFrame] glass pane during tab/pane dragging.
 */
internal class SplitDropOverlay(
    private val dragManager: TabDragManager,
) : GlassPaneExtension {

    override fun paint(scope: WindowScope, c: JComponent, g2d: Graphics2D) {
        if (!dragManager.isDragging() || !c.isShowing) return
        val target = dragManager.getActiveTarget() ?: return
        if (target.frame !== scope.window) return

        setupAntialiasing(g2d)
        val accent = accentColor()

        when (target) {
            is DropTarget.TopTabBarTarget -> paintTopTabIndicator(c, g2d, target.indicatorScreenRect, accent)
            is DropTarget.WorkspaceTabTarget -> paintWorkspaceTabHighlight(c, g2d, target.tabScreenRect, accent)
            is DropTarget.SplitPaneTarget -> paintDockRegion(
                c = c,
                g2d = g2d,
                screenRect = target.regionScreenRect,
                accent = accent,
                showSwapPill = target.zone == DockZone.Center && target.isSwap,
            )

            is DropTarget.ConvertTabToSplitTarget -> paintDockRegion(
                c = c,
                g2d = g2d,
                screenRect = target.regionScreenRect,
                accent = accent,
                showSwapPill = false,
            )

            is DropTarget.NewWindowTarget -> Unit
        }
    }

    private fun paintTopTabIndicator(c: JComponent, g2d: Graphics2D, screenRect: Rectangle, accent: Color) {
        val local = toLocalRect(c, screenRect) ?: return
        if (local.height <= 0) return
        g2d.color = accent
        g2d.fillRect(local.x, local.y, max(2, local.width), local.height)
    }

    private fun paintWorkspaceTabHighlight(c: JComponent, g2d: Graphics2D, screenRect: Rectangle, accent: Color) {
        val local = toLocalRect(c, screenRect) ?: return
        if (local.width <= 0 || local.height <= 0) return

        val x = (local.x + 1).toFloat()
        val y = (local.y + 1).toFloat()
        val w = (local.width - 2).coerceAtLeast(4).toFloat()
        val h = (local.height - 2).coerceAtLeast(4).toFloat()
        val shape = RoundRectangle2D.Float(x, y, w, h, 8f, 8f)

        g2d.color = Color(accent.red, accent.green, accent.blue, 45)
        g2d.fill(shape)

        g2d.color = accent
        g2d.stroke = BasicStroke(2f)
        g2d.draw(shape)
    }

    private fun paintDockRegion(
        c: JComponent,
        g2d: Graphics2D,
        screenRect: Rectangle,
        accent: Color,
        showSwapPill: Boolean,
    ) {
        val local = toLocalRect(c, screenRect) ?: return
        if (local.width <= 0 || local.height <= 0) return

        val x = (local.x + 2).toFloat()
        val y = (local.y + 2).toFloat()
        val w = (local.width - 4).coerceAtLeast(4).toFloat()
        val h = (local.height - 4).coerceAtLeast(4).toFloat()
        val shape = RoundRectangle2D.Float(x, y, w, h, 8f, 8f)

        g2d.color = Color(accent.red, accent.green, accent.blue, 55)
        g2d.fill(shape)

        g2d.color = accent
        g2d.stroke = BasicStroke(2f)
        g2d.draw(shape)

        if (showSwapPill && local.width >= 40 && local.height >= 28) {
            paintSwapPill(g2d, local, accent)
        }
    }

    private fun paintSwapPill(g2d: Graphics2D, region: Rectangle, accent: Color) {
        val text = I18n.getString("termora.split.swap-hint")
        val baseFont = UIManager.getFont("Label.font") ?: g2d.font
        g2d.font = baseFont.deriveFont(Font.BOLD)
        val fm = g2d.fontMetrics

        val padX = 12
        val padY = 6
        val pillW = fm.stringWidth(text) + padX * 2
        val pillH = fm.height + padY * 2
        if (pillW > region.width - 8) return

        val pillX = region.x + (region.width - pillW) / 2
        val pillY = region.y + (region.height - pillH) / 2
        val arc = pillH.toFloat()
        val pillShape = RoundRectangle2D.Float(
            pillX.toFloat(),
            pillY.toFloat(),
            pillW.toFloat(),
            pillH.toFloat(),
            arc,
            arc,
        )

        val bg = UIManager.getColor("Panel.background") ?: Color(40, 40, 40)
        g2d.color = Color(bg.red, bg.green, bg.blue, 235)
        g2d.fill(pillShape)

        g2d.color = accent
        g2d.stroke = BasicStroke(1.5f)
        g2d.draw(pillShape)

        g2d.color = UIManager.getColor("Label.foreground") ?: Color.WHITE
        g2d.drawString(text, pillX + padX, pillY + padY + fm.ascent)
    }

    private fun toLocalRect(c: JComponent, screenRect: Rectangle): Rectangle? {
        val origin = runCatching { c.locationOnScreen }.getOrNull() ?: return null
        return Rectangle(screenRect.x - origin.x, screenRect.y - origin.y, screenRect.width, screenRect.height)
    }

    private fun accentColor(): Color {
        return UIManager.getColor("TabbedPane.underlineColor")
            ?: UIManager.getColor("Component.focusColor")
            ?: Color(0x4C, 0x8B, 0xF5)
    }

    override fun ordered(): Long {
        return Long.MAX_VALUE
    }
}

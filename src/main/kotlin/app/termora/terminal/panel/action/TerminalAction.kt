package app.termora.terminal.panel.action

import java.awt.event.KeyEvent
import javax.swing.KeyStroke
import app.termora.terminal.panel.action.TerminalAction

abstract class TerminalAction(private val keyStroke: KeyStroke) : TerminalPredicateAction {

    override fun test(keyStroke: KeyStroke, e: KeyEvent): Boolean {
        return keyStroke == this.keyStroke
    }
}
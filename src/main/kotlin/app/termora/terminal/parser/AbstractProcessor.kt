package app.termora.terminal.parser

import app.termora.terminal.Terminal

abstract class AbstractProcessor(protected val terminal: Terminal, protected val reader: TerminalReader) : Processor

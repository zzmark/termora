package app.termora.terminal.parser

interface Processor {
    fun process(ch: Char): ProcessorState
}
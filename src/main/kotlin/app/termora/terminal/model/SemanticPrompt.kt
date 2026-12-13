package app.termora.terminal.model

enum class SemanticPromptStage {
    PROMPT_START,
    COMMAND_INPUT,
    COMMAND_START,
    COMMAND_FINISHED,
}

data class SemanticPromptMark(
    val stage: SemanticPromptStage,
    val line: Int,
    val col: Int,
    val exitCode: Int? = null,
) {
    companion object {
        val None = SemanticPromptMark(SemanticPromptStage.PROMPT_START, -1, -1, null)
    }
}

class SemanticPromptTracker {
    companion object {
        private const val MAX_MARKS = 4096
    }

    private val marks = ArrayDeque<SemanticPromptMark>()

    var lastMark: SemanticPromptMark = SemanticPromptMark.None
        private set

    @Synchronized
    fun record(mark: SemanticPromptMark) {
        if (marks.size >= MAX_MARKS) {
            marks.removeFirst()
        }
        marks.addLast(mark)
        lastMark = mark
    }

    @Synchronized
    fun shiftLines(removedLines: Int) {
        if (removedLines <= 0) return
        val iter = marks.iterator()
        val shifted = ArrayList<SemanticPromptMark>(marks.size)
        while (iter.hasNext()) {
            val m = iter.next()
            val nextLine = m.line - removedLines
            if (nextLine >= 0) {
                shifted.add(m.copy(line = nextLine))
            }
        }
        marks.clear()
        for (m in shifted) {
            marks.addLast(m)
        }
        if (lastMark != SemanticPromptMark.None) {
            val nextLine = lastMark.line - removedLines
            lastMark = if (nextLine >= 0) lastMark.copy(line = nextLine) else SemanticPromptMark.None
        }
    }

    @Synchronized
    fun clear() {
        marks.clear()
        lastMark = SemanticPromptMark.None
    }

    @Synchronized
    fun getMarks(): List<SemanticPromptMark> {
        return marks.toList()
    }
}

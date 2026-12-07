package com.publabs.bigspender.ui.chat

enum class MdKind { PARAGRAPH, HEADING, BULLET, NUMBERED }

data class MdSpan(val text: String, val bold: Boolean = false, val code: Boolean = false)

/** One line of an answer. [marker] is the bullet or number to draw in front ("•", "2."). */
data class MdBlock(val kind: MdKind, val spans: List<MdSpan>, val marker: String = "") {
    val plainText: String get() = spans.joinToString("") { it.text }
}

/**
 * The small part of Markdown that chat answers use: headings, bullet and numbered lists, line
 * breaks, **bold** and `code`. Anything else is shown as written. Pure, no Compose types.
 */
object MarkdownLite {
    private val HEADING = Regex("""^\s{0,3}#{1,6}\s+(.*?)\s*#*\s*$""")
    private val BULLET = Regex("""^\s*[-*•]\s+(.*)$""")
    private val NUMBERED = Regex("""^\s*(\d{1,3})[.)]\s+(.*)$""")
    private val INLINE = Regex("""\*\*(.+?)\*\*|__(.+?)__|`([^`]+)`""")

    fun parse(text: String): List<MdBlock> =
        text.replace("\r\n", "\n").split('\n').mapNotNull { line ->
            if (line.isBlank()) return@mapNotNull null
            HEADING.matchEntire(line)?.let { return@mapNotNull MdBlock(MdKind.HEADING, listOf(MdSpan(plain(it.groupValues[1]), bold = true))) }
            BULLET.matchEntire(line)?.let { return@mapNotNull MdBlock(MdKind.BULLET, spans(it.groupValues[1]), "•") }
            NUMBERED.matchEntire(line)?.let {
                return@mapNotNull MdBlock(MdKind.NUMBERED, spans(it.groupValues[2]), it.groupValues[1] + ".")
            }
            MdBlock(MdKind.PARAGRAPH, spans(line.trim()))
        }

    fun spans(line: String): List<MdSpan> {
        val out = ArrayList<MdSpan>()
        var position = 0
        for (match in INLINE.findAll(line)) {
            if (match.range.first > position) out += MdSpan(line.substring(position, match.range.first))
            val (bold, underscored, code) = match.destructured
            out += when {
                code.isNotEmpty() -> MdSpan(code, code = true)
                else -> MdSpan(bold.ifEmpty { underscored }, bold = true)
            }
            position = match.range.last + 1
        }
        if (position < line.length) out += MdSpan(line.substring(position))
        return out
    }

    private fun plain(line: String): String = spans(line).joinToString("") { it.text }
}

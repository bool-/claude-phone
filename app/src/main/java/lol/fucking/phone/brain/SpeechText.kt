package lol.fucking.phone.brain

/**
 * Turns streamed reply text into clean, speakable sentences.
 *
 * Feed deltas with [push]; each complete sentence comes back as soon as the character after its
 * terminal punctuation arrives. Call [flush] at the end of a text block. Decimals ("3.5"), times
 * ("10:30"), common abbreviations ("Dr.", "p.m.") and initials do not split.
 */
internal class SentenceSplitter(private val maxRun: Int = 220) {
    private val buf = StringBuilder()

    fun push(delta: String): List<String> {
        buf.append(delta)
        return drain(final = false)
    }

    fun flush(): List<String> = drain(final = true)

    fun reset() = buf.setLength(0)

    private fun drain(final: Boolean): List<String> {
        val out = ArrayList<String>()
        var start = 0
        var i = 0
        while (i < buf.length) {
            val c = buf[i]
            if (c == '\n') {
                emit(buf.substring(start, i), out)
                start = i + 1
            } else if (c == '.' || c == '!' || c == '?' || c == '…') {
                // Swallow runs of terminators and closing quotes/brackets: "Really?!" / "done.)"
                var end = i + 1
                while (end < buf.length && (buf[end] in TERMINATORS || buf[end] in CLOSERS)) end++
                if (end >= buf.length) {
                    if (final) {
                        emit(buf.substring(start, end), out)
                        start = end
                    }
                    break // need the next character to decide
                }
                val next = buf[end]
                if (next.isWhitespace() && isRealBoundary(start, i, c, end)) {
                    emit(buf.substring(start, end), out)
                    start = end
                }
                i = end
                continue
            }
            i++
        }
        if (final) {
            if (start < buf.length) emit(buf.substring(start), out)
            buf.setLength(0)
            return out
        }
        buf.delete(0, start)
        // Very long run without punctuation: break at a clause so speech can start.
        if (buf.length > maxRun) {
            val cut = lastClauseBreak(buf)
            if (cut > 0) {
                emit(buf.substring(0, cut), out)
                buf.delete(0, cut)
            }
        }
        return out
    }

    /** [dot] is the index of the first terminator, [after] the index past the terminator run. */
    private fun isRealBoundary(start: Int, dot: Int, c: Char, after: Int): Boolean {
        if (c != '.') return true
        val word = wordBefore(start, dot)
        if (word.isEmpty()) return true
        // Standalone capital initial: "J. K. Rowling" (but not "72°F." or "Plan B.")
        if (word.length == 1 && word[0].isUpperCase() && word[0] != 'I') {
            val standalone = dot - 2 < start || buf[dot - 2].isWhitespace()
            if (standalone) return false
        }
        val lower = word.lowercase()
        if (lower in TITLES) return false
        if (lower in SOFT_ABBREVIATIONS) {
            // "at 5 p.m. tomorrow" stays together; "at 5 p.m. See you" splits.
            val nextWordStart = (after until buf.length).firstOrNull { !buf[it].isWhitespace() } ?: return false
            return buf[nextWordStart].isUpperCase()
        }
        return true
    }

    private fun wordBefore(start: Int, dot: Int): String {
        var j = dot - 1
        while (j >= start && (buf[j].isLetterOrDigit() || buf[j] == '.')) j--
        return buf.substring(j + 1, dot).trim('.')
    }

    private fun lastClauseBreak(text: CharSequence): Int {
        for (j in text.length - 2 downTo 80) {
            val ch = text[j]
            if ((ch == ',' || ch == ';' || ch == ':') && text[j + 1].isWhitespace()) return j + 1
        }
        return -1
    }

    private fun emit(raw: String, out: MutableList<String>) {
        val clean = SpeechText.clean(raw)
        if (clean.any { it.isLetterOrDigit() }) out += clean
    }

    private companion object {
        val TERMINATORS = setOf('.', '!', '?', '…')
        val CLOSERS = setOf('"', '\'', ')', ']', '”', '’')
        val TITLES = setOf("mr", "mrs", "ms", "dr", "st", "jr", "sr", "prof", "mt", "ft", "gen", "capt", "lt", "sgt", "rev", "hon")
        val SOFT_ABBREVIATIONS = setOf(
            "a.m", "p.m", "am", "pm", "e.g", "i.e", "etc", "vs", "approx", "no", "est", "inc", "ltd", "co",
            "ave", "blvd", "rd", "dept", "jan", "feb", "mar", "apr", "jun", "jul", "aug", "sep", "sept",
            "oct", "nov", "dec", "u.s", "u.k",
        )
    }
}

/** Markdown/emoji/URL stripping so text is safe for TextToSpeech. */
internal object SpeechText {
    private val CODE_FENCE = Regex("```[a-zA-Z0-9]*")
    private val MD_IMAGE = Regex("!\\[([^\\]]*)]\\([^)]*\\)")
    private val MD_LINK = Regex("\\[([^\\]]+)]\\([^)]*\\)")
    /** Bare URLs, without swallowing the sentence's own closing punctuation. */
    private val URL = Regex("(?i)\\b(?:https?://|www\\.)\\S+?(?=[.,!?;:)\\]]*(?:\\s|$))")
    private val CITATION = Regex("\\[\\d+(?:[,\\s]+\\d+)*]")
    private val HEADING = Regex("(?m)^\\s{0,3}#{1,6}\\s*")
    private val BULLET = Regex("(?m)^\\s*(?:[-*+•]|\\d+[.)])\\s+")
    private val QUOTE = Regex("(?m)^\\s*>\\s?")
    private val UNDERSCORE_EMPHASIS = Regex("(?<![A-Za-z0-9])_+|_+(?![A-Za-z0-9])")
    private val HTML_TAG = Regex("</?[a-zA-Z][^>]*>")
    private val SPACE_BEFORE_PUNCT = Regex("\\s+([,.!?;:])")
    private val SPACES = Regex("\\s+")
    private val EMPTY_PARENS = Regex("\\(\\s*\\)")

    fun clean(raw: String): String {
        var s = raw
        s = CODE_FENCE.replace(s, " ")
        s = MD_IMAGE.replace(s, "$1")
        s = MD_LINK.replace(s, "$1")
        s = URL.replace(s, "")
        s = CITATION.replace(s, "")
        s = HTML_TAG.replace(s, " ")
        s = HEADING.replace(s, "")
        s = BULLET.replace(s, "")
        s = QUOTE.replace(s, "")
        s = s.replace("*", "").replace("`", "").replace("~~", "")
        s = UNDERSCORE_EMPHASIS.replace(s, "")
        s = s.replace('|', ',').replace('—', ',').replace('–', '-')
        s = stripEmoji(s)
        s = EMPTY_PARENS.replace(s, "")
        s = SPACES.replace(s, " ")
        s = SPACE_BEFORE_PUNCT.replace(s, "$1")
        return s.trim().trimStart(',', ';', ':').trim()
    }

    /** Light per-delta cleanup for on-screen text: emphasis markers never render well. */
    fun cleanDelta(delta: String): String = delta.replace("*", "").replace("`", "")

    private fun stripEmoji(s: String): String {
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            val n = Character.charCount(cp)
            if (!isEmojiLike(cp)) sb.appendCodePoint(cp)
            i += n
        }
        return sb.toString()
    }

    private fun isEmojiLike(cp: Int): Boolean {
        if (cp == 0x00B0) return false // degree sign: "72°" reads fine
        if (cp == 0x200D || cp == 0xFE0F || cp == 0xFE0E || cp == 0x20E3) return true
        if (cp in 0x1F3FB..0x1F3FF) return true // skin tone modifiers
        if (cp in 0x1F000..0x1FAFF) return true
        if (cp in 0x2600..0x27BF) return true
        if (cp in 0xE0020..0xE007F) return true // tag sequences (flags)
        return Character.getType(cp) == Character.OTHER_SYMBOL.toInt()
    }
}

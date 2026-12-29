package dev.ryvn.kait.correctness

/** A KDoc comment of a source file: where it stands and its text without the comment signs. */
internal class KDoc(val start: Int, val end: Int, val text: String)

/** A string of a source file: where it stands and its [words], with `{}` in place of each value and escapes taken out. */
internal class KotlinString(val start: Int, val end: Int, val words: String)

/**
 * A Kotlin file with its comments blanked out ([text]) and with its string and character contents blanked out as well
 * ([code]), both as long as the file, so an offset means the same place in each.
 */
internal class KotlinSource(source: String) {
    val text: String
    val code: String
    val kdocs: List<KDoc>

    /** The strings that stand in the code itself; the words of one inside a template are part of the string around it. */
    val strings: List<KotlinString>

    init {
        val uncommented = StringBuilder(source)
        val bare = StringBuilder(source)
        val found = mutableListOf<KDoc>()
        val read = mutableListOf<KotlinString>()

        fun blank(target: StringBuilder, from: Int, to: Int) {
            for (at in from until to) if (source[at] != '\n') target[at] = ' '
        }

        fun comment(from: Int): Int {
            var at = from + 2
            if (source[from + 1] == '/') {
                at = source.indexOf('\n', from).let { if (it < 0) source.length else it }
            } else {
                var depth = 1
                while (depth > 0 && at < source.length) {
                    when {
                        source.startsWith("/*", at) -> { depth++; at += 2 }
                        source.startsWith("*/", at) -> { depth--; at += 2 }
                        else -> at++
                    }
                }
                if (source.startsWith("/**", from) && at - from > 4) found += KDoc(from, at, kdocText(source.substring(from + 3, at - 2)))
            }
            blank(uncommented, from, at)
            blank(bare, from, at)
            return at
        }

        fun string(from: Int, words: StringBuilder): Int {
            val quote = if (source.startsWith("\"\"\"", from)) "\"\"\"" else source[from].toString()
            var at = from + quote.length
            while (at < source.length) {
                when {
                    source[at] == '\\' && quote.length == 1 -> {
                        words.append(if (source[at + 1] in "ntr") ' ' else source[at + 1])
                        at += 2
                    }
                    source.startsWith("\${", at) && quote != "'" -> {
                        var depth = 1
                        at += 2
                        words.append('{')
                        while (depth > 0 && at < source.length) {
                            when (source[at]) {
                                '{' -> { depth++; at++ }
                                '}' -> { depth--; at++ }
                                '"', '\'' -> at = string(at, words)
                                else -> at++
                            }
                        }
                        words.append('}')
                    }
                    source.startsWith(quote, at) -> {
                        at += quote.length
                        while (quote.length == 3 && at < source.length && source[at] == '"') at++
                        blank(bare, from + 1, at - 1)
                        return at
                    }
                    source[at] == '$' && quote != "'" && source.getOrElse(at + 1) { ' ' }.let { it.isLetter() || it == '_' } -> {
                        at++
                        while (at < source.length && (source[at].isLetterOrDigit() || source[at] == '_')) at++
                        words.append("{}")
                    }
                    else -> words.append(source[at++])
                }
            }
            throw IllegalArgumentException("unterminated string at offset $from")
        }

        var at = 0
        while (at < source.length) {
            at = when {
                source.startsWith("//", at) || source.startsWith("/*", at) -> comment(at)
                source[at] == '"' -> StringBuilder().let { words -> string(at, words).also { read += KotlinString(at, it, words.toString()) } }
                source[at] == '\'' -> string(at, StringBuilder())
                source[at] == '`' -> source.indexOf('`', at + 1) + 1
                else -> at + 1
            }
        }
        text = uncommented.toString()
        code = bare.toString()
        kdocs = found
        strings = read
    }

    /** The offset after the bracket that closes the one at [open]. */
    fun close(open: Int): Int {
        var depth = 0
        for (at in open until code.length) {
            when (code[at]) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> if (--depth == 0) return at + 1
            }
        }
        throw IllegalArgumentException("unclosed '${code[open]}' at offset $open")
    }

    /** The offset after the `>` that closes the `<` at [open]. */
    fun closeAngle(open: Int): Int {
        var depth = 0
        var at = open
        while (at < code.length) {
            when {
                code.startsWith("->", at) -> at++
                code[at] == '<' -> depth++
                code[at] == '>' -> if (--depth == 0) return at + 1
            }
            at++
        }
        throw IllegalArgumentException("unclosed '<' at offset $open")
    }

    /** The parts of [from] until [to] between its top-level commas, blank ones left out. */
    fun split(from: Int, to: Int): List<IntRange> {
        val parts = mutableListOf<IntRange>()
        var start = from
        var at = from
        var angles = 0
        while (at < to) {
            when {
                code[at] in "([{" -> { at = close(at); continue }
                code.startsWith("->", at) -> at++
                code[at] == '<' -> angles++
                code[at] == '>' -> angles--
                code[at] == ',' && angles == 0 -> { parts += start until at; start = at + 1 }
            }
            at++
        }
        parts += start until to
        return parts.filter { part -> code.substring(part.first, part.last + 1).isNotBlank() }
    }

    fun skipBlank(from: Int, to: Int): Int {
        var at = from
        while (at < to && code[at].isWhitespace()) at++
        return at
    }

    private fun kdocText(body: String): String = body.lines().joinToString("\n") { it.trim().removePrefix("*").trim() }.trim()
}

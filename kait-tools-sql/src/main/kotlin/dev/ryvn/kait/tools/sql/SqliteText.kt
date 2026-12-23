package dev.ryvn.kait.tools.sql

private val PRAGMA_TABLE = Regex("pragma_\\w+", RegexOption.IGNORE_CASE)

/**
 * The model's [text] inside `SELECT * FROM ( ... )`, so whatever it holds, the statement SQLite compiles is a SELECT.
 * That the database cannot be written does not rest on this: the connection sees to it.
 *
 * Three things a SELECT can still do wrong are settled here, token by token as SQLite reads them:
 * - A name in double quotes is written in backticks. SQLite reads a double-quoted name it does not know as a text, so
 *   a misspelt column matches nothing instead of failing; a name in backticks is only ever a name. The driver does
 *   not expose the setting that turns this off.
 * - A second statement is refused: the driver runs the first one and drops the rest without a word.
 * - `pragma_` tables are refused, because `pragma_database_list` shows the path of the file.
 */
internal fun sqliteSelect(text: String): String {
    val select = StringBuilder("SELECT * FROM (\n")
    var empty = true
    var ended = false
    var at = 0
    while (at < text.length) {
        val end = tokenEnd(text, at)
        val token = text.substring(at, end)
        at = end
        when {
            token.isBlank() || token.startsWith("--") || token.startsWith("/*") -> select.append(token)
            token == ";" -> ended = !empty
            ended -> throw RefusedQuery("the text holds more than one statement. Send one SELECT per call.")
            else -> {
                empty = false
                val name = nameIn(token)
                if (PRAGMA_TABLE.matches(name)) {
                    throw RefusedQuery("$name is not a table of this database, and settings are not readable here.")
                }
                select.append(if (token.startsWith('"')) "`${name.replace("`", "``")}`" else token)
            }
        }
    }
    if (empty) throw RefusedQuery("the text holds no statement. Send one SELECT.")
    return select.append("\n)").toString()
}

/** Where the token that starts at [start] ends, by the rules of SQLite's tokenizer. */
private fun tokenEnd(text: String, start: Int): Int {
    val first = text[start]
    return when {
        first == '\'' || first == '"' || first == '`' -> quotedEnd(text, start)
        first == '[' -> after(text, "]", start + 1)
        text.startsWith("--", start) -> after(text, "\n", start + 2)
        text.startsWith("/*", start) -> after(text, "*/", start + 2)
        isNameChar(first) -> (start + 1 until text.length).firstOrNull { !isNameChar(text[it]) } ?: text.length
        else -> start + 1
    }
}

private fun after(text: String, mark: String, from: Int): Int {
    val found = text.indexOf(mark, from)
    return if (found < 0) text.length else found + mark.length
}

/** A quote inside a quoted token is written twice. */
private fun quotedEnd(text: String, start: Int): Int {
    val quote = text[start]
    var at = start + 1
    while (at < text.length) {
        when {
            text[at] != quote -> at++
            at + 1 < text.length && text[at + 1] == quote -> at += 2
            else -> return at + 1
        }
    }
    return text.length
}

private fun isNameChar(char: Char): Boolean = char.isLetterOrDigit() || char == '_' || char == '$' || char.code >= 0x80

/** [token] without its quotes; SQLite takes a name in any of them, single quotes included. */
private fun nameIn(token: String): String = when (val quote = token.first()) {
    '\'', '"', '`' -> token.drop(1).removeSuffix("$quote").replace("$quote$quote", "$quote")
    '[' -> token.drop(1).removeSuffix("]")
    else -> token
}

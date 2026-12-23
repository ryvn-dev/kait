package dev.ryvn.kait.correctness

/** A public or protected declaration as the API text shows it. */
internal class ApiDeclaration(
    val name: String,
    val signature: String,
    val experimental: Boolean,
    val note: String?,
    val summary: String,
    val members: List<ApiDeclaration> = emptyList(),
    /** Names the class file may show although no line does: overrides, `@PublishedApi` and `@JvmName` names. */
    val unlisted: Set<String> = emptySet(),
    val isClass: Boolean = false,
)

internal class ApiFile(val packageName: String, val declarations: List<ApiDeclaration>, val unlisted: Set<String>)

/**
 * Reads the public API out of one Kotlin file. It relies on explicit API mode, which the library modules compile with:
 * a public declaration says `public`, and says its type.
 */
internal fun publicApi(source: String): ApiFile {
    val file = KotlinSource(source.replace("\r\n", "\n"))
    val packageName = Regex("""(?m)^package\s+([\w.]+)""").find(file.code)?.groupValues?.get(1).orEmpty()
    val body = ApiReader(file).read(0, file.code.length, experimental = false)
    return ApiFile(packageName, body.declarations, body.unlisted)
}

private class ApiBody(val declarations: List<ApiDeclaration>, val unlisted: Set<String>)

private class ApiReader(private val file: KotlinSource) {
    private val code = file.code

    private class Annotations(val end: Int, val names: Set<String>, val jvmName: String?)

    /** The declarations between [from] and [to], which hold a file or the body of a class. */
    fun read(from: Int, to: Int, experimental: Boolean): ApiBody {
        val found = mutableListOf<ApiDeclaration>()
        val unlisted = mutableSetOf<String>()
        var at = from
        var previousEnd = from
        var lineStart = true
        while (at < to) {
            val char = code[at]
            when {
                char == '\n' || char == ';' -> { lineStart = true; at++ }
                char.isWhitespace() -> at++
                lineStart -> {
                    val annotations = annotations(at, to)
                    val head = declarationHead.matchAt(code, annotations.end)?.takeIf { it.range.last < to }
                    if (head == null) {
                        lineStart = false
                        at = if (annotations.end > at) annotations.end else step(at)
                        previousEnd = at
                    } else {
                        val modifiers = head.groupValues[1].split(Regex("""\s+""")).filter { it.isNotEmpty() }.toSet()
                        val shown = "public" in modifiers || "protected" in modifiers
                        val start = head.range.last + 1
                        val end = if (shown) {
                            val doc = file.kdocs.lastOrNull { it.start >= previousEnd && it.end <= start }?.text.orEmpty()
                            declaration(head.groupValues[2], modifiers, annotations, doc, start, to, experimental, found)
                        } else {
                            start
                        }
                        if (!shown || annotations.jvmName != null) {
                            if ("override" in modifiers || "PublishedApi" in annotations.names) unlisted += nameAt(start)
                            annotations.jvmName?.let { unlisted += it }
                        }
                        lineStart = false
                        at = end
                        previousEnd = end
                    }
                }
                else -> { at = step(at); previousEnd = at }
            }
        }
        return ApiBody(found, unlisted)
    }

    private fun step(at: Int): Int = if (code[at] in "([{") file.close(at) else at + 1

    private fun annotations(from: Int, to: Int): Annotations {
        val names = mutableSetOf<String>()
        var jvmName: String? = null
        var at = from
        while (at < to && code[at] == '@') {
            val name = Regex("""@(?:\w+:)?([\w.]+)""").matchAt(code, at) ?: break
            names += name.groupValues[1].substringAfterLast('.')
            at = name.range.last + 1
            if (at < to && code[at] == '(') {
                val end = file.close(at)
                if (name.groupValues[1] == "JvmName") jvmName = file.text.substring(at + 1, end - 1).trim().trim('"')
                at = end
            }
            at = file.skipBlank(at, to)
        }
        return Annotations(at, names, jvmName)
    }

    /** Adds the declaration of [kind] whose name starts after [start] to [into] and returns where its header ends. */
    private fun declaration(
        kind: String,
        modifiers: Set<String>,
        annotations: Annotations,
        doc: String,
        start: Int,
        to: Int,
        inherited: Boolean,
        into: MutableList<ApiDeclaration>,
    ): Int {
        val experimental = inherited || "ExperimentalKaitApi" in annotations.names
        val note = when {
            "Deprecated" in annotations.names -> "deprecated"
            "SubclassOptInRequired" in annotations.names -> "subclassing it is experimental"
            else -> null
        }
        val prefix = shownModifiers.filter { it in modifiers }.joinToString("") { "$it " }
        return when (kind) {
            "fun", "constructor" -> {
                val open = parametersStart(start, to)
                val close = file.close(open)
                val end = if (kind == "fun") returnTypeEnd(close, to) else close
                val parameters = file.split(open + 1, close - 1).joinToString(", ", "(", ")") { signatureOf(it.first, it.last + 1) }
                val signature = squeeze(start, open) + parameters + squeeze(close, end)
                val line = if (kind == "fun") "${prefix}fun $signature" else "${prefix}constructor$signature"
                into += ApiDeclaration(if (kind == "fun") nameAt(start) else "<init>", line, experimental, note, summary(doc))
                end
            }
            "val", "var" -> {
                val (signature, end, writable) = property(start, to)
                val shownKind = if (kind == "var" && writable) "var" else "val"
                into += ApiDeclaration(nameAt(start), "$prefix$shownKind $signature", experimental, note, summary(doc))
                end
            }
            "typealias" -> {
                val end = lineEnd(start, to)
                into += ApiDeclaration(nameAt(start), "typealias ${squeeze(start, end)}", experimental, note, summary(doc))
                end
            }
            else -> classLike(kind, prefix, modifiers, doc, experimental, note, start, to, into)
        }
    }

    private fun classLike(
        kind: String,
        prefix: String,
        modifiers: Set<String>,
        doc: String,
        experimental: Boolean,
        note: String?,
        start: Int,
        to: Int,
        into: MutableList<ApiDeclaration>,
    ): Int {
        var at = file.skipBlank(start, to)
        val named = Regex("""\w+""").matchAt(code, at)?.takeIf { it.value != "constructor" }
        val name = named?.value ?: "Companion"
        at = named?.let { it.range.last + 1 } ?: start
        var header = name
        if (at < to && code[at] == '<') {
            val end = file.closeAngle(at)
            header += squeeze(at, end)
            at = end
        }
        val members = mutableListOf<ApiDeclaration>()
        val unlisted = mutableSetOf<String>()
        var restricted: String? = null
        val primary = Regex("""\s*(?:(?:@\w+\s+)*(?:(public|internal|private|protected)\s+)?constructor\s*)?\(""").matchAt(code, at)
        if (kind == "class" && primary != null) {
            val open = primary.range.last
            val end = file.close(open)
            val parameters = file.split(open + 1, end - 1).map { parameter(it.first, it.last + 1) }
            restricted = primary.groupValues[1].takeIf { it == "internal" || it == "private" }
            if (restricted == null && "enum" !in modifiers) header += parameters.joinToString(", ", "(", ")") { it.signature }
            members += parameters.mapNotNull { it.property }
                .map { ApiDeclaration(it.name, it.signature, experimental || it.experimental, it.note, it.summary) }
            unlisted += parameters.mapNotNull { it.unlisted }
            at = end
        }
        val colon = file.skipBlank(at, to)
        if (colon < to && code[colon] == ':') {
            val end = supertypesEnd(colon + 1, to)
            val supertypes = file.split(colon + 1, end).map { part ->
                val text = squeeze(part.first, part.last + 1)
                val open = code.indexOf('(', part.first).takeIf { it in part }
                if (open == null) text else squeeze(part.first, open)
            }
            header += " : " + supertypes.joinToString(", ") { it.substringBefore(" by ") }
            at = end
        }
        val brace = file.skipBlank(at, to)
        if (brace < to && code[brace] == '{') {
            val end = file.close(brace)
            var bodyStart = brace + 1
            if ("enum" in modifiers) bodyStart = enumEntries(bodyStart, end - 1, experimental, members)
            val body = read(bodyStart, end - 1, experimental)
            members += body.declarations
            unlisted += body.unlisted
            at = end
        }
        val plainClass = kind == "class" && modifiers.none { it == "enum" || it == "annotation" }
        if (plainClass && primary == null && members.none { it.name == "<init>" }) header += "()"
        val hidden = "no public constructor".takeIf { plainClass && restricted != null && members.none { it.name == "<init>" } }
        val notes = listOfNotNull(note, hidden).joinToString("; ").ifEmpty { null }
        into += ApiDeclaration(name, "$prefix$kind $header".removeSuffix(" Companion"), experimental, notes, summary(doc), members, unlisted, isClass = true)
        return at
    }

    private fun enumEntries(from: Int, to: Int, experimental: Boolean, into: MutableList<ApiDeclaration>): Int {
        var end = from
        while (end < to && code[end] != ';') end = step(end)
        for (part in file.split(from, end)) {
            val annotations = annotations(file.skipBlank(part.first, part.last + 1), part.last + 1)
            val name = nameAt(annotations.end)
            into += ApiDeclaration(name, name, experimental || "ExperimentalKaitApi" in annotations.names, null, summary(docIn(part.first, annotations.end)))
        }
        return end
    }

    private class Parameter(val signature: String, val property: ApiDeclaration?, val unlisted: String? = null)

    private fun parameter(from: Int, to: Int): Parameter {
        val annotations = annotations(file.skipBlank(from, to), to)
        val head = Regex("""((?:\w+\s+)*?)(val|var)\s+""").matchAt(code, annotations.end)
        if (head == null) return Parameter(signatureOf(annotations.end, to), null)
        val signature = signatureOf(head.range.last + 1, to)
        val modifiers = head.groupValues[1].split(Regex("""\s+""")).toSet()
        if ("public" !in modifiers) return Parameter(signature, null, nameAt(head.range.last + 1).takeIf { "private" !in modifiers && "internal" !in modifiers })
        val shown = "${shownModifiers.filter { it in modifiers }.joinToString("") { "$it " }}${head.groupValues[2]} ${signature.substringBefore(" = ")}"
        val property = ApiDeclaration(nameAt(head.range.last + 1), shown, "ExperimentalKaitApi" in annotations.names, null, summary(docIn(from, annotations.end)))
        return Parameter(signature, property)
    }

    private fun docIn(from: Int, to: Int): String = file.kdocs.lastOrNull { it.start >= from && it.end <= to }?.text.orEmpty()

    /** Where the parameter list opens of the function whose type parameters, receiver or name start at [start]. */
    private fun parametersStart(start: Int, to: Int): Int {
        val at = file.skipBlank(start, to)
        return code.indexOf('(', if (code[at] == '<') file.closeAngle(at) else at)
    }

    private fun returnTypeEnd(from: Int, to: Int): Int {
        val colon = file.skipBlank(from, to)
        return if (colon < to && code[colon] == ':') typeEnd(colon + 1, to) else from
    }

    /** A parameter as declared, a default too long for one line shown as `...`. */
    private fun signatureOf(from: Int, to: Int): String {
        val declared = squeeze(from, to)
        val default = declared.substringAfter(" = ", "")
        return if (default.length > 60) declared.substringBefore(" = ") + " = ..." else declared
    }

    private fun property(start: Int, to: Int): Triple<String, Int, Boolean> {
        var colon = start
        while (code[colon] != ':') {
            require(code[colon] != '=' && code[colon] != '\n') { "public property '${nameAt(start)}' declares no type" }
            colon = if (code[colon] == '<') file.closeAngle(colon) else colon + 1
        }
        val end = typeEnd(colon + 1, to)
        val rest = code.substring(end, lineEnd(end, to))
        val value = Regex("""^\s*=\s*(\S.*)$""").find(file.text.substring(end, end + rest.length))?.groupValues?.get(1)?.trim()
        val simple = value?.takeIf { it.length <= 60 && it.count { char -> char in "([{" } == it.count { char -> char in ")]}" } && !it.startsWith("object") }
        val after = file.skipBlank(end + rest.length, to)
        val writable = Regex("""(?:private|internal|protected)\s+set\b""").matchAt(code, after) == null
        return Triple(squeeze(start, end) + (simple?.let { " = $it" } ?: ""), end, writable)
    }

    /** Where the type that starts at [from] ends: at `=`, a body, a getter, a `by` or the end of the line. */
    private fun typeEnd(from: Int, to: Int): Int {
        var at = file.skipBlank(from, to)
        while (at < to) {
            when {
                code[at] == '(' || code[at] == '[' -> { at = file.close(at); continue }
                code[at] == '<' -> { at = file.closeAngle(at); continue }
                code.startsWith("->", at) -> { at = file.skipBlank(at + 2, to); continue }
                code[at] in "={\n;" -> return at
                Regex("""\s+(?:get\(|by\s)""").matchAt(code, at) != null -> return at
            }
            at++
        }
        return to
    }

    private fun supertypesEnd(from: Int, to: Int): Int {
        var at = from
        while (at < to) {
            when {
                code[at] == '(' -> { at = file.close(at); continue }
                code[at] == '<' -> { at = file.closeAngle(at); continue }
                code[at] == '{' -> return at
                code[at] == '\n' -> {
                    val next = file.skipBlank(at, to)
                    val goesOn = code.substring(from, at).trimEnd().let { it.isEmpty() || it.endsWith(",") } || next < to && code[next] in ",{"
                    if (!goesOn) return at
                }
            }
            at++
        }
        return to
    }

    private fun lineEnd(from: Int, to: Int): Int = code.indexOf('\n', from).let { if (it < 0 || it > to) to else it }

    /** The name a function, property or class header declares: what stands before its `(`, `:`, `=`, `<` or body. */
    private fun nameAt(start: Int): String {
        var at = file.skipBlank(start, code.length)
        if (at < code.length && code[at] == '<') at = file.skipBlank(file.closeAngle(at), code.length)
        var name = ""
        while (at < code.length) {
            val word = Regex("""`[^`]+`|\w+""").matchAt(code, at) ?: break
            name = word.value.trim('`')
            at = word.range.last + 1
            if (at < code.length && code[at] == '<') at = file.closeAngle(at)
            while (at < code.length && code[at] in "?.") at++
        }
        return name
    }

    /** The source between [from] and [to] on one line, without comments, annotations and what only the inliner reads. */
    private fun squeeze(from: Int, to: Int): String = file.text.substring(from, to)
        .replace(Regex("""\b(?:noinline|crossinline)\s+"""), "")
        .replace(Regex("""\s+"""), " ")
        .replace("( ", "(").replace(Regex(""",? \)"""), ")")
        .trim()

    private companion object {
        val shownModifiers = listOf("protected", "abstract", "open", "sealed", "data", "enum", "annotation", "value", "companion", "const", "suspend", "operator", "infix", "fun")
        val declarationHead = Regex(
            """((?:(?:public|protected|internal|private|override|final|open|abstract|sealed|data|enum|annotation|value|inner|companion|""" +
                """inline|suspend|operator|infix|tailrec|const|lateinit|fun(?=\s+interface))\s+)*)""" +
                """(class|interface|object|fun|val|var|typealias|constructor)\b""",
        )
    }
}

/** The first sentence of a KDoc text, as plain text on one line; a name it starts with keeps its case. */
internal fun summary(kdoc: String): String {
    val paragraph = kdoc.substringBefore("\n\n").substringBefore("\n@").replace(Regex("""\s+"""), " ").trim()
    val end = Regex("""(?<!\be\.g)(?<!\bi\.e)(?<!\bvs)[.!?](?=\s+[A-Z`\[(]|$)""").find(paragraph)?.range?.last ?: (paragraph.length - 1)
    val sentence = paragraph.take(end + 1).removePrefix("Experimental: ")
    val plain = sentence
        .replace(Regex("""\[([^\]]+)]\([^)]*\)"""), "$1")
        .replace(Regex("""\[([\w.]+)]"""), "$1")
    return if (sentence.startsWith("[")) plain else plain.replaceFirstChar(Char::uppercase)
}

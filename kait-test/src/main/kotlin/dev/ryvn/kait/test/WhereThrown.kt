package dev.ryvn.kait.test

/**
 * [error] for a reader who has no stack trace: its class and whole message, where the application or its test threw it, and the
 * same of the exception at the end of its causes.
 */
internal fun thrownInFull(error: Throwable): String {
    val first = generateSequence(error) { it.cause }.take(20).last()
    return described(error) + if (first === error) "" else ". Its cause is ${described(first)}"
}

private fun described(error: Throwable): String {
    val message = error.message.orEmpty().trim().trimEnd('.')
    val said = if (message.isEmpty()) " without a message" else ": ${brief(message, 500)}"
    return (error::class.simpleName ?: error.javaClass.name) + said + applicationFrame(error.stackTrace)?.let { ", at $it" }.orEmpty()
}

/**
 * The first line of [stack] in the code of the application or of its test, as far as it can be told: libraries come in jars, and
 * what is being worked on comes from a folder of classes. Null when no line is.
 */
internal fun applicationFrame(stack: Array<StackTraceElement>): String? {
    val loader = Thread.currentThread().contextClassLoader ?: WritePlan::class.java.classLoader
    val here = WritePlan::class.java.packageName
    fun isOwn(name: String) = name.substringBeforeLast('.') != here && loader.getResource(name.replace('.', '/') + ".class")?.protocol !in setOf(null, "jar", "jrt")
    val frame = stack.firstOrNull { it.lineNumber > 0 && isOwn(it.className) } ?: return null
    val place = "${frame.fileName}:${frame.lineNumber}"
    val type = frame.className.substringAfterLast('.')
    return if ('$' in type || '$' in frame.methodName) place else "$type.${frame.methodName}($place)"
}

/** [text] in one line, and cut after [most] characters. */
internal fun brief(text: String, most: Int = 120): String {
    val line = text.trim().replace(Regex("\\s+"), " ")
    return if (line.length <= most) line else line.take(most - 4).trimEnd() + "..." + if (line.startsWith('"')) "\"" else ""
}

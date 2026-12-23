package dev.ryvn.kait.correctness

import java.io.File
import java.util.jar.JarFile
import kotlin.system.exitProcess

internal const val API_TEXT_ENTRY: String = "META-INF/kait/api.txt"

internal const val OPT_IN_FLAG: String = "-opt-in=dev.ryvn.kait.ExperimentalKaitApi"

/** A library module as its `api.txt` names it, with the module artifacts it brings in. */
internal class ApiModule(val name: String, val version: String, val published: Boolean, val purpose: String, val brings: List<String>)

/**
 * `write <root> <output> <name> <version> <published> <purpose> <brings>` writes one module's `api.txt`;
 * `check <root> <jars>` compares the ones inside the built jars with the sources and the API dumps, where a line of the
 * file [jars][checkApiText] is `<name>|<version>|<published>|<purpose>|<brings>|<jar>[;<sources jar>]`.
 */
fun main(args: Array<String>) {
    val root = File(args[1])
    when (args[0]) {
        "write" -> {
            val module = ApiModule(args[3], args[4], args[5].toBoolean(), args[6], args[7].split(',').filter(String::isNotEmpty))
            File(args[2]).apply { parentFile.mkdirs() }.writeText(apiText(root, module))
        }
        "check" -> {
            val outcome = checkApiText(root, File(args[2]).readLines().filter(String::isNotBlank))
            if (outcome.problems.isEmpty()) return println(outcome.summary)
            System.err.println("api.txt: ${outcome.problems.size} problem(s):")
            outcome.problems.forEach { System.err.println("- $it") }
            exitProcess(1)
        }
        else -> throw IllegalArgumentException("unknown command '${args[0]}'; expected write or check")
    }
}

internal fun apiFiles(root: File, module: String): List<ApiFile> =
    kotlinFiles(root.resolve("$module/src/main/kotlin")).map { publicApi(it.readText()) }

/** The text of `api.txt` for [module]: the same sources and version give the same bytes. */
internal fun apiText(root: File, module: ApiModule): String {
    val files = apiFiles(root, module.name)
    val docs = "https://github.com/ryvn-dev/kait/blob/v${module.version}"
    return buildString {
        appendLine("${module.name} ${module.version}")
        appendLine(module.purpose)
        appendLine(
            if (module.published) "Dependency: io.github.ryvn-dev:${module.name}:${module.version}"
            else "Unpublished: this module is not on Maven Central.",
        )
        appendLine()
        appendLine("[experimental] marks API that may change before 1.0 and does not compile until you opt in to")
        appendLine("dev.ryvn.kait.ExperimentalKaitApi. For the whole module, in build.gradle.kts:")
        appendLine("  kotlin { compilerOptions { optIn.add(\"dev.ryvn.kait.ExperimentalKaitApi\") } }")
        appendLine("which passes the compiler option $OPT_IN_FLAG;")
        appendLine("for one file: @file:OptIn(ExperimentalKaitApi::class).")
        appendLine()
        appendLine("Docs of this version, under $docs/:")
        appendLine("  llms.txt (start here), docs/guarantees.md, docs/limitations.md, docs/errors.md (every KAIT-E code).")
        if (module.brings.isNotEmpty()) appendLine("Brings in ${module.brings.joinToString()}; each has its own $API_TEXT_ENTRY.")
        appendLine()
        if (files.all { it.declarations.isEmpty() }) {
            appendLine("This artifact has no declarations of its own.")
        } else {
            appendLine("One declaration per line, its first KDoc sentence after //; the full KDoc is in the sources jar.")
            appendLine("Overrides are left out.")
        }
        files.filter { it.declarations.isNotEmpty() }.groupBy { it.packageName }.toSortedMap().forEach { (name, inPackage) ->
            appendLine()
            appendLine("package $name")
            var afterClass = true
            for (declaration in inPackage.flatMap { it.declarations }) {
                if (afterClass || declaration.isClass) appendLine()
                line(declaration, "")
                afterClass = declaration.isClass
            }
        }
    }
}

private fun StringBuilder.line(declaration: ApiDeclaration, indent: String) {
    append(indent)
    if (declaration.experimental) append("[experimental] ")
    append(declaration.signature)
    val remarks = listOfNotNull(declaration.note?.let { "($it)" }, declaration.summary.ifEmpty { null })
    if (remarks.isNotEmpty()) append("  // ").append(remarks.joinToString(" "))
    append('\n')
    declaration.members.forEach { line(it, "$indent  ") }
}

/**
 * Checks each line of [modules]: every jar it names holds an `api.txt` equal to what the sources give now, and the
 * declarations in it are those of the module's committed API dump, which `checkKotlinAbi` compares with the code.
 */
internal fun checkApiText(root: File, modules: List<String>): CheckOutcome {
    val problems = mutableListOf<String>()
    var jars = 0
    for (line in modules) {
        val fields = line.split('|')
        require(fields.size == 6) { "cannot read module line: $line" }
        val module = ApiModule(fields[0], fields[1], fields[2].toBoolean(), fields[3], fields[4].split(',').filter(String::isNotEmpty))
        val expected = apiText(root, module)
        for (path in fields[5].split(';')) {
            jars++
            val jar = File(path)
            val held = if (jar.isFile) JarFile(jar).use { file -> file.getJarEntry(API_TEXT_ENTRY)?.let { file.getInputStream(it).readBytes().decodeToString() } } else null
            when {
                !jar.isFile -> problems += "${module.name}: ${jar.name} is not built."
                held == null -> problems += "${module.name}: ${jar.name} has no $API_TEXT_ENTRY."
                held.isBlank() -> problems += "${module.name}: $API_TEXT_ENTRY in ${jar.name} is empty."
                held != expected -> problems += "${module.name}: $API_TEXT_ENTRY in ${jar.name} is not what the sources give now; build the jar again."
            }
        }
        val dump = root.resolve("${module.name}/api/${module.name}.api").readText()
        problems += dumpProblems(dump, apiFiles(root, module.name), inherited = if (module.name == "kait-api") emptyList() else apiFiles(root, "kait-api"))
            .map { "${module.name}: $it" }
    }
    return CheckOutcome(problems, "API text: $jars jars of ${modules.size} modules hold a current $API_TEXT_ENTRY that matches the API dumps.")
}

private val dumpClass = Regex("""^(?:public|protected)\b.*?\bclass (\S+)""")
private val dumpMember = Regex("""^\t(?:public|protected) (.*?)\b(?:fun (.+?) \(|field (\S+))""")
private val mangling = Regex("""-[\w-]{7}$""")

/** The members of each class of an API dump, by its name with dots, without what the compiler adds. */
internal fun dumpedMembers(dump: String): Map<String, Set<String>> {
    val found = linkedMapOf<String, MutableSet<String>>()
    var current: MutableSet<String>? = null
    for (line in dump.lines()) {
        val header = dumpClass.find(line)?.takeIf { !line.startsWith("\t") }
        if (header != null) {
            val name = header.groupValues[1]
            val generated = name.endsWith("\$DefaultImpls") || name.endsWith("\$\$serializer") || "synthetic" in line.substringBefore(name)
            current = if (generated) null else found.getOrPut(name.replace('/', '.').replace('$', '.')) { linkedSetOf() }
            continue
        }
        val member = dumpMember.find(line) ?: continue
        if ("synthetic" !in member.groupValues[1]) current?.add((member.groupValues[2] + member.groupValues[3]).replace(mangling, ""))
    }
    return found
}

/**
 * What an API dump and the declarations read from the sources do not agree on, by name. A class may have members of
 * the interfaces in [files] and [inherited] that its source does not repeat.
 */
internal fun dumpProblems(dump: String, files: List<ApiFile>, inherited: List<ApiFile> = emptyList()): List<String> {
    val dumped = dumpedMembers(dump)
    val problems = mutableListOf<String>()
    val interfaceMembers = (files + inherited).flatMap { it.declarations }.filter { " interface " in " ${it.signature}" }.flatMap { it.members }.map { it.name }.toSet()
    val classes = mutableMapOf<String, ApiDeclaration>()
    val topLevel = mutableMapOf<String, MutableSet<String>>()
    fun collect(prefix: String, declaration: ApiDeclaration) {
        val name = "$prefix.${declaration.name}"
        classes[name] = declaration
        declaration.members.filter { it.isClass }.forEach { collect(name, it) }
    }
    for (file in files) {
        file.declarations.filter { it.isClass }.forEach { collect(file.packageName, it) }
        topLevel.getOrPut(file.packageName) { mutableSetOf() } += file.declarations.filter { !it.isClass }.map { it.name } + file.unlisted
    }
    (classes.keys - dumped.keys).sorted().forEach { problems += "api.txt shows $it, which the API dump does not have." }
    val facadeMembers = mutableMapOf<String, MutableSet<String>>()
    for ((name, members) in dumped) {
        val declaration = classes[name]
        val packageName = name.substringBeforeLast('.')
        if (declaration == null) {
            val simpleName = name.substringAfterLast('.')
            when {
                packageName in topLevel && simpleName.endsWith("Kt") -> facadeMembers.getOrPut(packageName) { mutableSetOf() } += members
                simpleName == "Companion" && members.all { it == "serializer" } -> Unit
                simpleName in topLevel[packageName].orEmpty() || simpleName in classes[packageName]?.unlisted.orEmpty() -> Unit
                else -> problems += "the API dump has $name, which api.txt does not show."
            }
            continue
        }
        val shown = declaration.members.filter { !it.isClass }.map { it.name }.toSet()
        val companion = declaration.members.filter { it.name == "Companion" }.flatMap { it.members }.map { it.name }
        val supertypes = if (" : " in declaration.signature) interfaceMembers else emptySet()
        val known = shown + supertypes + declaration.unlisted + companion + compilerMembers + declaration.members.filter { it.isClass }.map { it.name }
        members.filter { member -> readings(member).none { it in known } && !componentFunction.matches(member) }
            .forEach { problems += "the API dump has $name.$it, which api.txt does not show." }
        // The dump keeps a companion's constants on the class around it, and leaves out functions with a reified type.
        val onTheClass = members + if (name.endsWith(".Companion")) dumped[packageName].orEmpty() else emptySet()
        val reified = declaration.members.filter { "<reified " in it.signature }.map { it.name }.toSet()
        (shown - reified).filter { member -> member != "<init>" && onTheClass.none { member in readings(it) } }
            .forEach { problems += "api.txt shows $name.$it, which the API dump does not have." }
    }
    for ((packageName, known) in topLevel) {
        val members = facadeMembers[packageName].orEmpty()
        members.filter { member -> readings(member).none { it in known } }
            .forEach { problems += "the API dump has $packageName.$it, which api.txt does not show." }
    }
    return problems
}

private val componentFunction = Regex("""component\d+""")
private val compilerMembers = setOf("<init>", "values", "valueOf", "getEntries", "copy", "equals", "hashCode", "toString", "serializer", "Companion", "INSTANCE")

/** The Kotlin names a JVM member can stand for: itself, or the property of a getter or setter. */
private fun readings(member: String): List<String> {
    val plain = member.substringBefore('$')
    val property = Regex("""^(?:get|set)([A-Z_].*)$""").find(plain)?.groupValues?.get(1)
    val setter = plain.takeIf { it.startsWith("set") }?.let { "is" + it.removePrefix("set") }
    return listOfNotNull(plain, property, property?.replaceFirstChar(Char::lowercase), setter)
}

package dev.ryvn.kait.correctness

import java.io.File
import java.util.jar.JarFile
import kotlin.system.exitProcess

internal const val KAIT_ENTRIES: String = "META-INF/kait/"

/** Where the jars of [module] hold its API text. */
internal fun apiTextEntry(module: String): String = "$KAIT_ENTRIES$module.api.txt"

internal const val OPT_IN_FLAG: String = "-opt-in=dev.ryvn.kait.ExperimentalKaitApi"

/** A library module as its API text names it, with the module artifacts it brings in. */
internal class ApiModule(val name: String, val version: String, val published: Boolean, val purpose: String, val brings: List<String>)

/**
 * `write <root> <output> <name> <version> <published> <purpose> <brings>` writes one module's API text;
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
            System.err.println("API text: ${outcome.problems.size} problem(s):")
            outcome.problems.forEach { System.err.println("- $it") }
            exitProcess(1)
        }
        else -> throw IllegalArgumentException("unknown command '${args[0]}'; expected write or check")
    }
}

internal fun apiFiles(root: File, module: String): List<ApiFile> =
    kotlinFiles(root.resolve("$module/src/main/kotlin")).map { publicApi(it.readText()) }

/** The API text of [module]: the same sources and version give the same bytes. */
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
        if (module.brings.isNotEmpty()) appendLine("Brings in ${module.brings.joinToString()}; each has its own ${apiTextEntry("<artifactId>")}.")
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
 * Checks each line of [modules]: every jar it names holds an API text equal to what the sources give now, and the
 * declarations in it are those of the module's committed API dump, which `checkKotlinAbi` compares with the code. No two
 * modules' jars may hold the same path under [KAIT_ENTRIES].
 */
internal fun checkApiText(root: File, modules: List<String>): CheckOutcome {
    val problems = mutableListOf<String>()
    var jars = 0
    val jarsOf = linkedMapOf<String, List<File>>()
    for (line in modules) {
        val fields = line.split('|')
        require(fields.size == 6) { "cannot read module line: $line" }
        val module = ApiModule(fields[0], fields[1], fields[2].toBoolean(), fields[3], fields[4].split(',').filter(String::isNotEmpty))
        val expected = apiText(root, module)
        val entry = apiTextEntry(module.name)
        jarsOf[module.name] = fields[5].split(';').map(::File)
        for (jar in jarsOf.getValue(module.name)) {
            jars++
            val held = if (jar.isFile) JarFile(jar).use { file -> file.getJarEntry(entry)?.let { file.getInputStream(it).readBytes().decodeToString() } } else null
            when {
                !jar.isFile -> problems += "${module.name}: ${jar.name} is not built."
                held == null -> problems += "${module.name}: ${jar.name} has no $entry."
                held.isBlank() -> problems += "${module.name}: $entry in ${jar.name} is empty."
                held != expected -> problems += "${module.name}: $entry in ${jar.name} is not what the sources give now; build the jar again."
            }
        }
        val dump = root.resolve("${module.name}/api/${module.name}.api").readText()
        val inherited = (module.brings + "kait-api").distinct().filter { it != module.name }.flatMap { apiFiles(root, it) }
        problems += dumpProblems(dump, apiFiles(root, module.name), inherited).map { "${module.name}: $it" }
    }
    problems += sharedPaths(jarsOf)
    return CheckOutcome(problems, "API text: $jars jars of ${modules.size} modules hold a current ${apiTextEntry("<artifactId>")} that matches the API dumps, and no two modules share a path under $KAIT_ENTRIES.")
}

/** The paths under [KAIT_ENTRIES] that the jars of more than one module hold, of which a fat jar would keep one copy. */
internal fun sharedPaths(jarsOf: Map<String, List<File>>): List<String> {
    val holders = sortedMapOf<String, MutableSet<String>>()
    for ((module, jars) in jarsOf) {
        for (jar in jars.filter(File::isFile)) {
            JarFile(jar).use { file ->
                file.entries().asSequence().filter { !it.isDirectory && it.name.startsWith(KAIT_ENTRIES) }
                    .forEach { holders.getOrPut(it.name) { sortedSetOf() } += module }
            }
        }
    }
    return holders.filterValues { it.size > 1 }.map { (path, modules) ->
        "$path is in the jars of ${modules.joinToString(" and ")}: one jar made of them keeps a single copy. Put the module's name in the path."
    }
}

private val dumpClass = Regex("""^(?:public|protected)\b.*?\bclass (\S+)""")
private val dumpMember = Regex("""^\t(?:public|protected) (.*?)\b(?:fun (.+?) \(|field (\S+))""")
private val mangling = Regex("""-[\w-]{7}$""")

/** The names of the members of one class of an API dump, and how many functions have each name. */
internal class DumpedClass {
    val members: MutableSet<String> = linkedSetOf()
    val functions: MutableMap<String, Int> = linkedMapOf()
}

/** The members of each class of an API dump, by its name with dots, without what the compiler adds. */
internal fun dumpedMembers(dump: String): Map<String, DumpedClass> {
    val found = linkedMapOf<String, DumpedClass>()
    var current: DumpedClass? = null
    for (line in dump.lines()) {
        val header = dumpClass.find(line)?.takeIf { !line.startsWith("\t") }
        if (header != null) {
            val name = header.groupValues[1]
            val generated = name.endsWith("\$DefaultImpls") || name.endsWith("\$\$serializer") || "synthetic" in line.substringBefore(name)
            current = if (generated) null else found.getOrPut(name.replace('/', '.').replace('$', '.')) { DumpedClass() }
            continue
        }
        val member = dumpMember.find(line) ?: continue
        if (current == null || "synthetic" in member.groupValues[1]) continue
        val memberName = (member.groupValues[2] + member.groupValues[3]).replace(mangling, "")
        current.members += memberName
        if (member.groupValues[2].isNotEmpty()) current.functions.merge(memberName, 1, Int::plus)
    }
    return found
}

/**
 * The simple names of the supertypes a declaration's [signature] names after its header: `class A(n: Int) : B<T>(n), c.D`
 * gives B and D. A colon inside the brackets of the constructor or of the type parameters is not the one.
 */
internal fun supertypeNames(signature: String): List<String> {
    var depth = 0
    var from = -1
    for ((index, c) in signature.withIndex()) {
        when (c) {
            '(', '<', '[' -> depth++
            ')', '>', ']' -> depth--
            ':' -> if (depth == 0 && signature.startsWith(" : ", index - 1)) from = index + 1
        }
        if (from >= 0) break
    }
    if (from < 0) return emptyList()
    val names = mutableListOf<String>()
    val name = StringBuilder()
    depth = 0
    var named = false
    for (c in signature.substring(from).substringBefore(" where ") + ",") {
        when {
            c == '(' || c == '<' || c == '[' -> { depth++; named = true }
            c == ')' || c == '>' || c == ']' -> depth--
            depth > 0 -> Unit
            c == ',' -> { names += name.toString().trim().substringBefore(' ').substringAfterLast('.'); name.clear(); named = false }
            !named -> name.append(c)
        }
    }
    return names.filter { it.isNotEmpty() }
}

/**
 * What an API dump and the declarations read from the sources do not agree on, by name. A class may have members that
 * its source does not repeat of the interfaces it implements, itself or through a supertype, among those in [files]
 * and [inherited]; a member of an interface it does not implement is reported like any other. Functions of one name are
 * counted as well, so that an overload the text does not show is reported; constructors are not, nor is a name that
 * the text leaves out on purpose or that an interface brings.
 */
internal fun dumpProblems(dump: String, files: List<ApiFile>, inherited: List<ApiFile> = emptyList()): List<String> {
    val dumped = dumpedMembers(dump)
    val problems = mutableListOf<String>()
    val types = mutableMapOf<String, MutableList<ApiDeclaration>>()
    fun index(declaration: ApiDeclaration) {
        if (!declaration.isClass) return
        types.getOrPut(declaration.name) { mutableListOf() } += declaration
        declaration.members.forEach(::index)
    }
    (files + inherited).flatMap { it.declarations }.forEach(::index)

    /** The members of the interfaces that [declaration] implements, by the names of its supertypes and of theirs. */
    fun inheritedMembers(declaration: ApiDeclaration, seen: MutableSet<ApiDeclaration> = mutableSetOf()): Set<String> =
        supertypeNames(declaration.signature).flatMap { types[it].orEmpty() }.filter(seen::add).flatMap { supertype ->
            (if (" interface " in " ${supertype.signature}") supertype.members.filter { !it.isClass }.map { it.name } else emptyList()) + inheritedMembers(supertype, seen)
        }.toSet()

    /** The names that stand for more functions in the dump than [shown] has declarations for. */
    fun missingOverloads(owner: String, functions: Map<String, Int>, shown: List<ApiDeclaration>, uncounted: Set<String>) {
        val counted = shown.filter { !it.isClass && !it.reified }.groupingBy { it.name }.eachCount()
        for ((name, inDump) in functions) {
            val readings = readings(name)
            val inText = readings.sumOf { counted[it] ?: 0 }
            if (inText in 1..<inDump && readings.none { it in uncounted }) {
                problems += "the API dump has $inDump functions $owner.$name, of which the API text shows $inText."
            }
        }
    }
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
    (classes.keys - dumped.keys).sorted().forEach { problems += "the API text shows $it, which the API dump does not have." }
    val facadeMembers = mutableMapOf<String, DumpedClass>()
    for ((name, dumpedClass) in dumped) {
        val members = dumpedClass.members
        val declaration = classes[name]
        val packageName = name.substringBeforeLast('.')
        if (declaration == null) {
            val simpleName = name.substringAfterLast('.')
            when {
                packageName in topLevel && simpleName.endsWith("Kt") -> facadeMembers.getOrPut(packageName) { DumpedClass() }.let { facade ->
                    facade.members += members
                    dumpedClass.functions.forEach { (function, count) -> facade.functions.merge(function, count, Int::plus) }
                }
                simpleName == "Companion" && members.all { it == "serializer" } -> Unit
                simpleName in topLevel[packageName].orEmpty() || simpleName in classes[packageName]?.unlisted.orEmpty() -> Unit
                else -> problems += "the API dump has $name, which the API text does not show."
            }
            continue
        }
        val shown = declaration.members.filter { !it.isClass }.map { it.name }.toSet()
        val inCompanion = declaration.members.filter { it.name == "Companion" }.flatMap { it.members }
        val companion = inCompanion.map { it.name }
        val supertypes = inheritedMembers(declaration)
        val known = shown + supertypes + declaration.unlisted + companion + compilerMembers + declaration.members.filter { it.isClass }.map { it.name }
        members.filter { member -> readings(member).none { it in known } && !componentFunction.matches(member) }
            .forEach { problems += "the API dump has $name.$it, which the API text does not show." }
        missingOverloads(name, dumpedClass.functions, declaration.members + inCompanion, supertypes + declaration.unlisted + compilerMembers)
        // The dump keeps a companion's constants on the class around it, and leaves out functions with a reified type.
        val onTheClass = members + if (name.endsWith(".Companion")) dumped[packageName]?.members.orEmpty() else emptySet()
        val reified = declaration.members.filter { it.reified }.map { it.name }.toSet()
        (shown - reified).filter { member -> member != "<init>" && onTheClass.none { member in readings(it) } }
            .forEach { problems += "the API text shows $name.$it, which the API dump does not have." }
    }
    for ((packageName, known) in topLevel) {
        val facade = facadeMembers[packageName] ?: continue
        facade.members.filter { member -> readings(member).none { it in known } }
            .forEach { problems += "the API dump has $packageName.$it, which the API text does not show." }
        val inPackage = files.filter { it.packageName == packageName }
        missingOverloads(packageName, facade.functions, inPackage.flatMap { it.declarations }, inPackage.flatMap { it.unlisted }.toSet())
    }
    return problems
}

/** A function with a reified type is in the source alone: the dump leaves it out. */
private val ApiDeclaration.reified: Boolean get() = "<reified " in signature

private val componentFunction = Regex("""component\d+""")
private val compilerMembers = setOf("<init>", "values", "valueOf", "getEntries", "copy", "equals", "hashCode", "toString", "serializer", "Companion", "INSTANCE")

/** The Kotlin names a JVM member can stand for: itself, or the property of a getter or setter. */
private fun readings(member: String): List<String> {
    val plain = member.substringBefore('$')
    val property = Regex("""^(?:get|set)([A-Z_].*)$""").find(plain)?.groupValues?.get(1)
    val setter = plain.takeIf { it.startsWith("set") }?.let { "is" + it.removePrefix("set") }
    return listOfNotNull(plain, property, property?.replaceFirstChar(Char::lowercase), setter)
}

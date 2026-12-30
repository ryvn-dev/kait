package dev.ryvn.kait.release

import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

class RepositoryState(
    val version: String,
    val uncommitted: List<String>,
    val head: String,
    val originMain: String?,
    val tags: List<String>,
)

class GuardReport(val lines: List<String>, val passed: Boolean)

fun latestReleaseTag(tags: List<String>): Pair<String, ReleaseVersion>? =
    tags.filter { it.startsWith("v") }
        .mapNotNull { tag -> ReleaseVersion.parse(tag.removePrefix("v"))?.let { tag to it } }
        .maxByOrNull { it.second }

fun guard(state: RepositoryState): GuardReport {
    val lines = mutableListOf<String>()
    var passed = true
    fun check(ok: Boolean, text: String) {
        lines += (if (ok) "[ok]   " else "[stop] ") + text
        if (!ok) passed = false
    }

    check(
        state.uncommitted.isEmpty(),
        if (state.uncommitted.isEmpty()) "working tree is clean"
        else "working tree is dirty; commit or remove: " + state.uncommitted.joinToString(", "),
    )
    check(
        state.originMain != null && state.head == state.originMain,
        when (state.originMain) {
            null -> "origin/main is unknown; run `git fetch origin` and check the remote is named origin"
            state.head -> "HEAD ${state.head.take(12)} is origin/main"
            else -> "HEAD ${state.head.take(12)} is not origin/main ${state.originMain.take(12)}; release only the commit on origin/main"
        },
    )
    val version = ReleaseVersion.parse(state.version)
    val latest = latestReleaseTag(state.tags)
    check(
        version != null && (latest == null || version > latest.second),
        when {
            version == null -> "version ${state.version} is not MAJOR.MINOR.PATCH[-PRERELEASE] (no -SNAPSHOT, no build metadata)"
            latest == null -> "version $version is the first release (no v* tag yet)"
            version > latest.second -> "version $version is newer than ${latest.first}"
            else -> "version $version is not newer than ${latest.first}; set a higher version in build.gradle.kts"
        },
    )
    if (version != null && version.text.endsWith("SNAPSHOT", ignoreCase = true)) {
        check(false, "version $version is a snapshot; Kait publishes no snapshots (RELEASING.md)")
    }
    if (passed) {
        lines += "[next] after Publish in the Portal (RELEASING.md step 11), tag this commit:"
        lines += "git tag v${state.version} ${state.head}"
    } else {
        lines += "Refusing to continue: fix every [stop] line, then run releaseGuard again."
    }
    return GuardReport(lines, passed)
}

internal fun git(directory: File, vararg arguments: String): String {
    val process = try {
        ProcessBuilder(listOf("git") + arguments).directory(directory).redirectErrorStream(true).start()
    } catch (exception: java.io.IOException) {
        throw IllegalStateException("the release checks need git on the PATH: ${exception.message}")
    }
    val output = process.inputStream.bufferedReader().readText()
    if (!process.waitFor(2, TimeUnit.MINUTES)) {
        process.destroyForcibly()
        throw IllegalStateException("git ${arguments.joinToString(" ")} did not finish within 2 minutes")
    }
    if (process.exitValue() != 0) {
        throw IllegalStateException("git ${arguments.joinToString(" ")} failed (exit ${process.exitValue()}):\n$output")
    }
    return output
}

internal fun uncommitted(directory: File): List<String> =
    git(directory, "status", "--porcelain").lines().filter { it.isNotBlank() }.map { it.trim() }

fun runReleaseGuard(directory: File, version: String): GuardReport =
    try {
        git(directory, "fetch", "--quiet", "--tags", "origin", "main")
        val originMain = runCatching { git(directory, "rev-parse", "--verify", "refs/remotes/origin/main").trim() }.getOrNull()
        guard(
            RepositoryState(
                version = version,
                uncommitted = uncommitted(directory),
                head = git(directory, "rev-parse", "HEAD").trim(),
                originMain = originMain,
                tags = git(directory, "tag", "--list", "v*").lines().map { it.trim() }.filter { it.isNotEmpty() },
            ),
        )
    } catch (exception: IllegalStateException) {
        GuardReport(listOf("[stop] ${exception.message}", "Refusing to continue."), passed = false)
    }

fun main(arguments: Array<String>) {
    val version = arguments.singleOrNull() ?: error("Usage: ReleaseGuard <project version>; run it as ./gradlew releaseGuard.")
    val report = runReleaseGuard(File(".").absoluteFile, version)
    report.lines.forEach(::println)
    if (!report.passed) exitProcess(1)
}

@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.code

import dev.ryvn.kait.ExperimentalKaitApi
import java.nio.file.Path
import java.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** What `CodeSandbox.docker` was called with. */
internal class DockerSettings(
    val image: String,
    val timeout: Duration,
    val memory: Long,
    val cpus: Double,
    val processes: Int,
    val workSpace: Long,
    val maxConcurrent: Int,
    val results: Path,
    val keepResults: Duration,
    val runtime: String?,
    val requireUserNamespace: Boolean,
)

/**
 * The docker command, how long it may take to answer a question, and how much longer than its time limit a run may take
 * before its container is killed from outside.
 */
internal class DockerCli(
    val command: List<String> = listOf("docker"),
    val answerWithin: Duration = 10.seconds,
    val grace: Duration = 5.seconds,
)

/** `CodeSandbox.docker` over another docker command and [clock], which dates deadlines and results. */
internal fun dockerWith(
    settings: DockerSettings,
    docker: DockerCli = DockerCli(),
    clock: Clock = Clock.systemUTC(),
): CodeSandbox = TODO("step 2")

package dev.ryvn.kait.tools.code

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.io.path.deleteIfExists
import kotlin.io.path.readText
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** How a docker command ended; [exit] is null when it was killed because it did not end in time. */
internal class DockerAnswer(val command: String, val exit: Int?, val stdout: String, val stderr: String) {
    override fun toString(): String =
        "'$command' ended with ${if (exit == null) "no answer in time" else "exit code $exit"}, stdout '${stdout.trim()}', stderr '${stderr.trim()}'"
}

/** The Docker daemon of this machine; tests that need it are skipped when it cannot start a container. */
internal object DockerTestDaemon {
    /** With the value `required`, a test that would be skipped for want of a daemon fails instead. */
    const val REQUIRED_VARIABLE: String = "KAIT_TEST_DOCKER"
    const val IMAGE_VARIABLE: String = "KAIT_TEST_DOCKER_IMAGE"

    val image: String = System.getenv(IMAGE_VARIABLE)?.takeIf { it.isNotBlank() } ?: "python:3.13-alpine"

    private val required = System.getenv(REQUIRED_VARIABLE) == "required"

    /** What keeps the tests from running, or null; asked once for this JVM. */
    private val problem: String? by lazy(::findProblem)

    val isAvailable: Boolean get() = problem == null

    fun assumeAvailable(what: String) {
        val found = problem ?: return
        val message = "$found, so $what was not run."
        if (required) fail("$REQUIRED_VARIABLE is 'required', but $message")
        assumeTrue(false, message)
    }

    /** Runs docker with [arguments] and nothing on its standard input. */
    fun docker(vararg arguments: String, within: Duration = 30.seconds): DockerAnswer {
        val command = listOf("docker") + arguments
        val out = Files.createTempFile("kait-docker", ".out")
        val err = Files.createTempFile("kait-docker", ".err")
        try {
            val process = ProcessBuilder(command).redirectOutput(out.toFile()).redirectError(err.toFile()).start()
            process.outputStream.close()
            val ended = process.waitFor(within.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            if (!ended) process.destroyForcibly().waitFor()
            return DockerAnswer(command.joinToString(" "), if (ended) process.exitValue() else null, out.readText(), err.readText())
        } finally {
            out.deleteIfExists()
            err.deleteIfExists()
        }
    }

    private fun findProblem(): String? = try {
        val info = docker("info", "--format", "{{.ServerVersion}}", within = 10.seconds)
        when {
            info.exit != 0 || info.stdout.isBlank() -> "No Docker daemon answers ($info)"
            docker("image", "inspect", "--format", "{{.Id}}", image).exit != 0 ->
                "The image $image is not on this machine (run: docker pull $image)"
            else -> startProblem()
        }
    } catch (failure: java.io.IOException) {
        "The docker command cannot be started (${failure.message})"
    }

    private fun startProblem(): String? {
        val name = "kait-test-daemon-" + UUID.randomUUID().toString().take(12)
        val run = docker("run", "--rm", "--pull", "never", "--name", name, "--network", "none", image, "true", within = 60.seconds)
        if (run.exit == 0) return null
        docker("rm", "--force", "--volumes", name)
        return "The Docker daemon cannot start a container ($run)"
    }
}

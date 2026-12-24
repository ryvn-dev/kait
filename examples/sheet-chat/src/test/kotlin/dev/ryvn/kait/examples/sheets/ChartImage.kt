package dev.ryvn.kait.examples.sheets

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.test.fail

/** The example's image on this machine; the test that needs it is skipped when a container of it cannot start. */
internal object ChartImage {
    /** With the value `required`, the test fails instead. */
    const val REQUIRED_VARIABLE: String = "KAIT_TEST_DOCKER"

    fun assumeAvailable(what: String) {
        val message = (problem() ?: return) + ", so $what was not run."
        if (System.getenv(REQUIRED_VARIABLE) == "required") fail("$REQUIRED_VARIABLE is 'required', but $message")
        assumeTrue(false, message)
    }

    private fun problem(): String? =
        refusal(10, "info", "--format", "{{.ServerVersion}}")?.let { "No Docker daemon answers ($it)" }
            ?: refusal(10, "image", "inspect", "--format", "{{.Id}}", CHART_IMAGE)
                ?.let { "The image $CHART_IMAGE is not on this machine (run: docker build -t $CHART_IMAGE examples/code-chart; $it)" }
            ?: refusal(60, "run", "--rm", "--pull", "never", "--network", "none", CHART_IMAGE, "true")
                ?.let { "The Docker daemon cannot start a container ($it)" }

    /** What docker said when it did not end with exit code 0 in time. */
    private fun refusal(seconds: Long, vararg arguments: String): String? {
        val process = try {
            ProcessBuilder(listOf("docker") + arguments).redirectErrorStream(true).start()
        } catch (failure: IOException) {
            return "the docker command cannot be started: ${failure.message}"
        }
        // Each of these commands prints a few lines at most, so the pipe does not fill while this waits.
        if (!process.waitFor(seconds, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return "'docker ${arguments.joinToString(" ")}' did not end in $seconds s"
        }
        val said = process.inputStream.bufferedReader().readText().trim()
        return if (process.exitValue() == 0) null else "'docker ${arguments.joinToString(" ")}' ended with exit code ${process.exitValue()}: $said"
    }
}

@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.code

import dev.ryvn.kait.ExperimentalKaitApi
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.time.Duration.Companion.seconds

/** An application of its own for [DockerBench.child]: opens a sandbox, runs one program and prints how that ended. */
internal object DockerChildJvm {
    const val OUTCOME: String = "OUTCOME "
    const val FILE: String = "FILE "
    const val HEAP: String = "HEAP "
    const val STAY: String = "stay"

    @JvmStatic
    fun main(arguments: Array<String>) {
        val (memory, workSpace, timeout, results, program) = arguments
        val sandbox = CodeSandbox.docker(
            image = DockerTestDaemon.image, timeout = timeout.toInt().seconds, memory = memory.toLong(),
            processes = DockerBench.PROCESSES, workSpace = workSpace.toLong(), results = Path.of(results),
        )
        val outcome = runBlocking {
            sandbox.outcome(Path.of(program).readText(), onFile = { _, file -> println("$FILE${file.id} ${file.sha256}") })
        }
        val peak = ManagementFactory.getMemoryPoolMXBeans().filter { it.type == MemoryType.HEAP }.sumOf { it.peakUsage.used }
        println("$HEAP$peak")
        println(OUTCOME + outcome.toString().lines().joinToString(" | "))
        if (arguments.last() == STAY) Thread.sleep(Long.MAX_VALUE)
        sandbox.close()
    }
}

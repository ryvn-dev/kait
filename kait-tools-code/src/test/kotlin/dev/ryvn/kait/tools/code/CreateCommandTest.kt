@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.code

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CreateCommandTest {
    @TempDir
    lateinit var directory: Path

    private val fixture by lazy { CodeFixture(directory) }

    private val wrapper = """
        cd /work && mkdir in out .kait && printf 000 >.kait/exit && printf 0 >.kait/full && tar -xf - || exit 1
        timeout -s KILL "${'$'}1" python3 main.py >.kait/stdout 2>.kait/stderr </dev/null
        printf %03d "${'$'}?" 1<>.kait/exit
        printf %04096d 0 2>/dev/null >.kait/probe; [ -s .kait/probe ] || printf 1 1<>.kait/full
        rm -f .kait/probe
        tar -cf - .kait/exit .kait/full .kait/stdout .kait/stderr out
    """.trimIndent()

    private val blanked = listOf("HTTP_PROXY", "HTTPS_PROXY", "FTP_PROXY", "NO_PROXY", "ALL_PROXY")
        .let { names -> names + names.map { it.lowercase() } }
        .map { "$it=" }

    private fun documented(name: String, key: String, runtime: List<String> = emptyList()) = listOf(
        "create",
        "--name", name,
        "--label", "dev.ryvn.kait.code=1",
        "--label", "dev.ryvn.kait.code.deadline=${fixture.clock.instant().epochSecond + 30 + 5 + 60}",
        "--label", "dev.ryvn.kait.code.key=$key",
        "--pull", "never",
        "--network", "none",
        "--read-only",
        "--tmpfs", "/work:rw,noexec,nosuid,nodev,size=67108864,uid=65534,gid=65534,mode=0700",
        "--tmpfs", "/tmp:rw,noexec,nosuid,nodev,size=16m",
        "--workdir", "/work",
        "--env", "HOME=/work",
        *blanked.flatMap { listOf("--env", it) }.toTypedArray(),
        "--user", "65534:65534",
        "--cap-drop", "ALL",
        "--security-opt", "no-new-privileges",
        "--security-opt", "seccomp=builtin",
        "--memory", "536870912",
        "--memory-swap", "536870912",
        "--pids-limit", "64",
        "--cpus", "1",
        "--ulimit", "nofile=256:256",
        "--ulimit", "core=0",
        "--ulimit", "msgqueue=0:0",
        "--ipc", "none",
        "--init",
        "--log-driver", "none",
        "--interactive",
    ) + runtime + listOf("--entrypoint", "/bin/sh", IMAGE_ID, "-c", wrapper, "kait-code", "30")

    private fun createdName(): String {
        val create = fixture.docker.calls("create").single().arguments
        val name = create[create.indexOf("--name") + 1]
        assertTrue(Regex("kait-code-[0-9a-f]{24}").matches(name), name)
        return name
    }

    @Test
    fun createCommandIsExactlyTheDocumentedFlags() = runBlocking {
        fixture.started().kit().run("print(1)")

        assertEquals(documented(createdName(), fixture.storedKeys().single()), fixture.docker.calls("create").single().arguments)

        val runsc = settings(directory.resolve("runsc-results"), runtime = "runsc")
        fixture.ready(runsc)
        val sandbox = fixture.open(runsc)
        fixture.docker.forget()
        sandbox.kit().run("print(1)")

        val create = fixture.docker.calls("create").single().arguments
        val key = create.single { it.startsWith("dev.ryvn.kait.code.key=") }.substringAfter('=')
        assertEquals(documented(createdName(), key, listOf("--runtime", "runsc")), create)
    }

    @Test
    fun programTextNeverAppearsOnACommandLine() = runBlocking {
        val sheet = directory.resolve("marker-in-a-name.csv").apply { writeText("marker-in-a-file") }

        fixture.started().kit(files = listOf(sheet)).run("print('marker-in-the-program')")

        val arguments = fixture.docker.calls.flatMap { it.arguments }
        assertTrue(arguments.isNotEmpty())
        assertEquals(emptyList(), arguments.filter { "marker" in it || directory.toString() in it })
        val sent = fixture.docker.calls("start").single().stdin.decodeToString()
        assertContains(sent, "marker-in-the-program")
        assertContains(sent, "marker-in-a-file")
    }

    @Test
    fun noEnvironmentVariableOfTheJvmIsPassed() = runBlocking {
        fixture.started().kit().run("print(1)")

        val create = fixture.docker.calls("create").single().arguments
        val passed = create.indices.filter { create[it] in setOf("--env", "-e", "--env-file") }.map { create[it] to create[it + 1] }
        assertEquals((listOf("HOME=/work") + blanked).map { "--env" to it }, passed)
        val names = System.getenv().keys
        assertTrue(names.isNotEmpty())
        assertEquals(emptyList(), create.filter { it != "HOME=/work" && it !in blanked && ('=' in it) && it.substringBefore('=') in names })
    }

    @Test
    fun noFlagCanBeAddedByConfiguration() {
        val names = listOf("", " ", "--privileged", "-v=/:/host", "python --privileged", "python\n--privileged", "python;id", "python,id")
        fixture.ready()

        names.forEach { name ->
            val image = assertFailsWith<KaitConfigurationException>(name) { fixture.open(settings(fixture.results, image = name)) }
            assertEquals("KAIT-E216", image.code)
            val runtime = assertFailsWith<KaitConfigurationException>(name) { fixture.open(settings(fixture.results, runtime = name)) }
            assertEquals("KAIT-E216", runtime.code)
        }
        assertEquals(emptyList(), fixture.docker.calls.map { it.name })

        val digest = "registry.example:5000/team/python_3.13:slim-1@sha256:${"a".repeat(64)}"
        fixture.open(settings(fixture.results, image = digest)).close()
        val asked = fixture.docker.calls("image-inspect").single().arguments
        assertEquals(digest, asked.last())
        assertFalse(fixture.docker.calls("create").any { digest in it.arguments })
    }
}

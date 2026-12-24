@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.code

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

class StartCheckTest {
    @TempDir
    lateinit var directory: Path

    private val fixture by lazy { CodeFixture(directory).apply { ready() } }

    private fun refused(
        code: String,
        settings: DockerSettings = settings(fixture.results),
        cli: DockerCli = fixture.cli(),
    ): String {
        val refusal = assertFailsWith<KaitConfigurationException> { fixture.open(settings, cli) }
        assertEquals(code, refusal.code)
        return refusal.message.orEmpty()
    }

    private fun info(path: String, value: JsonElement?) = fixture.docker.answer("info", recorded("info").with(path, value).toString())

    private fun securityOptions(vararg options: String) =
        info("SecurityOptions", buildJsonArray { options.forEach { add(JsonPrimitive(it)) } })

    private fun nothingWasCreated() = assertEquals(emptyList(), fixture.docker.calls("create") + fixture.docker.calls("start"))

    @Test
    fun startRefusesWithoutDockerCommand() {
        val missing = directory.resolve("no-such-docker").toString()

        assertContains(refused("KAIT-E240", cli = DockerCli(listOf(missing))), missing)
    }

    @Test
    fun startRefusesWhenDaemonDoesNotAnswer() {
        fixture.docker.answer("version", stderr = "Cannot connect to the Docker daemon at unix:///var/run/docker.sock.", exit = 1)
        assertContains(refused("KAIT-E240"), "docker version")

        fixture.docker.answer("version", hang = true)
        val waited = measureTime { assertContains(refused("KAIT-E240", cli = fixture.cli(answerWithin = 300.milliseconds)), "docker version") }
        assertTrue(waited < 5.seconds, "waited $waited")

        fixture.docker.answer("version", "not JSON")
        assertContains(refused("KAIT-E240"), "docker version")

        fixture.docker.answer("version", recorded("version").toString())
        fixture.docker.answer("info", "{}")
        assertContains(refused("KAIT-E240"), "docker info")

        fixture.docker.answer("info", stderr = "error during connect", exit = 1)
        assertContains(refused("KAIT-E240"), "docker info")
        nothingWasCreated()
    }

    @Test
    fun startRefusesWithoutSeccomp() {
        securityOptions("name=apparmor,profile=default", "name=cgroupns")
        assertContains(refused("KAIT-E241"), "seccomp")
        nothingWasCreated()

        listOf("unconfined", "/etc/docker/own.json").forEach { profile ->
            fixture.docker.answerOnce("start", "ready\n")
            securityOptions("name=seccomp,profile=$profile", "name=cgroupns")
            fixture.open().close()
        }
    }

    @Test
    fun startRefusesWhenALimitIsUnavailable() {
        listOf("MemoryLimit", "SwapLimit", "PidsLimit", "CpuCfsQuota").forEach { limit ->
            info(limit, JsonPrimitive(false))
            assertContains(refused("KAIT-E241"), limit)
            info(limit, null)
            assertContains(refused("KAIT-E241"), limit)
        }
        nothingWasCreated()
    }

    @Test
    fun startRefusesCgroupDriverNone() {
        info("CgroupDriver", JsonPrimitive("none"))

        assertContains(refused("KAIT-E241"), "cgroup")
        nothingWasCreated()
    }

    @Test
    fun startRefusesServerThatIsNotLinux() {
        info("OSType", JsonPrimitive("windows"))

        assertContains(refused("KAIT-E241"), "Linux")
        nothingWasCreated()
    }

    @Test
    fun startRefusesUnknownRuntime() {
        assertContains(refused("KAIT-E241", settings(fixture.results, runtime = "runsc")), "runsc")
        nothingWasCreated()
    }

    @Test
    fun startRefusesRootfulWhenUserNamespaceRequired() {
        val strict = settings(fixture.results, requireUserNamespace = true)

        assertContains(refused("KAIT-E241", strict), "user namespace")
        nothingWasCreated()

        listOf("name=rootless", "name=userns").forEach { mapped ->
            fixture.docker.answerOnce("start", "ready\n")
            securityOptions("name=seccomp,profile=builtin", mapped)
            fixture.open(strict).close()
        }
    }

    @Test
    fun startAcceptsRootfulByDefault() {
        val options = recorded("info").getValue("SecurityOptions").jsonArray.map { it.jsonPrimitive.content }
        assertFalse(options.any { it == "name=rootless" || it == "name=userns" })

        fixture.open().close()

        assertEquals(1, fixture.docker.calls("start").size)
    }

    @Test
    fun startRefusesAbsentImageAndNeverPulls() {
        fixture.docker.answer("image-inspect", stderr = "Error response from daemon: No such image: python:3.13-slim", exit = 1)

        assertContains(refused("KAIT-E242"), "docker pull python:3.13-slim")

        assertEquals(listOf("version", "info", "image-inspect"), fixture.docker.calls.map { it.name }.filter { it != "ps" })
    }

    @Test
    fun startRefusesImageThatLacksACommand() {
        fixture.docker.answerOnce("start", "timeout\npython3\n")

        val refusal = refused("KAIT-E242")

        assertContains(refusal, "timeout")
        assertContains(refusal, "python3")
        assertEquals(1, fixture.docker.calls("rm").size)

        fixture.docker.answerOnce("start", stderr = "[FATAL tini (7)] exec /bin/sh failed: No such file or directory\n", exit = 127)
        assertContains(refused("KAIT-E242"), "has no /bin/sh")
    }

    @Test
    fun startRefusesUnusableResultsDirectory() {
        val file = directory.resolve("a-file").apply { writeText("not a directory") }

        refused("KAIT-E244", settings(file))
        refused("KAIT-E244", settings(file.resolve("below")))
        assertTrue(file.exists())
        nothingWasCreated()
    }

    @Test
    fun resultsDirectoryIsForItsOwnerOnly() {
        assumeTrue("posix" in directory.fileSystem.supportedFileAttributeViews(), "The file system has no POSIX permissions.")
        fixture.open().close()
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(fixture.results)))

        listOf("rwxrwx---", "rwx---rwx", "rwxrwxrwx").forEach { permissions ->
            Files.setPosixFilePermissions(fixture.results, PosixFilePermissions.fromString(permissions))
            fixture.docker.forget()
            assertFalse(directory.toString() in refused("KAIT-E244"))
            nothingWasCreated()
        }
    }

    @Test
    fun startRefusesResultsDirectoryOfAnotherUser() {
        val results = directory.resolve("foreign").createDirectories()
        val given = runCatching { Files.setAttribute(results, "unix:uid", 12_345) }
        assumeTrue(given.isSuccess, "This user cannot give a directory to another one, so the check of its owner was not run.")

        refused("KAIT-E244", settings(results))
        nothingWasCreated()
    }
}

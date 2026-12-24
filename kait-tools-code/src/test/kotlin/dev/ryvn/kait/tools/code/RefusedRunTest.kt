@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.code

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RefusedRunTest {
    @TempDir
    lateinit var directory: Path

    private fun CodeSandbox.refusal(): String = runBlocking {
        val refusal = assertFailsWith<KaitConfigurationException> { kit().run("print(1)") }
        assertEquals("KAIT-E243", refusal.code)
        refusal.message.orEmpty()
    }

    private fun CodeFixture.assertRemovedUnstarted() {
        val create = docker.calls("create").single().arguments
        val name = create[create.indexOf("--name") + 1]
        assertEquals(emptyList(), docker.calls("start"))
        assertEquals(listOf(listOf("rm", "--force", "--volumes", name)), docker.calls("rm").map { it.arguments })
        assertEquals(emptyList(), storedKeys())
    }

    private val warned = "9a8b7c6d5e4f3a2b1c0d9e8f7a6b5c4d3e2f1a0b9c8d7e6f5a4b3c2d1e0f9a8b\n"

    @Test
    fun runRefusedWhenCreateWarns() {
        val fixture = CodeFixture(directory)
        val sandbox = fixture.started()
        fixture.docker.answer(
            "create", warned,
            stderr = "WARNING: Your kernel does not support pids limit capabilities or the cgroup is not mounted. PIDs limit discarded.\n",
        )

        assertContains(sandbox.refusal(), "PIDs limit discarded")
    }

    /** One case per field: what docker inspect says in place of what was asked, and the word the refusal names it by. */
    private val differences: List<Triple<String, String, String>> = listOf(
        Triple("HostConfig.NetworkMode", "\"bridge\"", "NetworkMode"),
        Triple("HostConfig.ReadonlyRootfs", "false", "ReadonlyRootfs"),
        Triple("Mounts", """[{"Type":"volume","Name":"v","Destination":"/data","RW":true}]""", "Mounts"),
        Triple("HostConfig.CapDrop", "[]", "CapDrop"),
        Triple("HostConfig.SecurityOpt", "[\"no-new-privileges\"]", "SecurityOpt"),
        Triple("HostConfig.Memory", "0", "Memory"),
        Triple("HostConfig.MemorySwap", "1073741824", "MemorySwap"),
        Triple("HostConfig.PidsLimit", "null", "PidsLimit"),
        Triple("Config.User", "\"\"", "User"),
        Triple("HostConfig.Privileged", "true", "Privileged"),
    )

    @TestFactory
    fun runRefusedWhenInspectDiffers(): List<DynamicTest> = differences.map { (field, value, word) ->
        dynamicTest(field) {
            val fixture = CodeFixture(directory.resolve(field))
            val sandbox = fixture.started()
            val changed: JsonElement = Json.parseToJsonElement(value)
            fixture.docker.answer("inspect", fixture.container().with(field, changed).toString())

            assertContains(sandbox.refusal(), word)
            fixture.assertRemovedUnstarted()
        }
    }

    @Test
    fun refusedContainerIsRemovedUnstarted() {
        val warns = CodeFixture(directory.resolve("warns"))
        val warning = warns.started()
        warns.docker.answer("create", warned, stderr = "WARNING: Specified kernel memory limit discarded.\n")
        warning.refusal()
        warns.assertRemovedUnstarted()

        val unreadable = CodeFixture(directory.resolve("unreadable"))
        val sandbox = unreadable.started()
        unreadable.docker.answer("inspect", "{}")
        sandbox.refusal()
        unreadable.assertRemovedUnstarted()
    }
}

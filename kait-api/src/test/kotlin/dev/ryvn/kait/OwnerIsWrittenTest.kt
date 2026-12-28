package dev.ryvn.kait

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A caller of a function that takes the owner of a turn says who it is, or writes null: leaving it out does not compile. */
class OwnerIsWrittenTest {

    @Test
    fun `no public function gives the owner a default`() {
        val declared = File("src/main/kotlin").walk().filter { it.extension == "kt" }
            .flatMap { file -> file.readLines().map { "${file.name}: ${it.trim()}" } }
            .filter { Regex("""\bowner: TurnOwner\?""") in it }
            .toList()

        assertTrue(declared.size > 8, "$declared")
        assertEquals(emptyList(), declared.filter { Regex("""\bowner: TurnOwner\? *=""") in it })
    }
}

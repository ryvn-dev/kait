package dev.ryvn.kait.test

import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The names the store contract looks for in a whole run record cannot be part of an id that a record holds. */
class ContractNamesTest {
    private val names = listOf(STOP_ASKER, STOP_OTHER)

    @Test
    fun `a name the contract looks for holds a character that no generated id has`() {
        val idAlphabet = (('a'..'z') + ('A'..'Z') + ('0'..'9') + listOf('-', '_')).toSet()

        for (name in names) assertTrue(name.any { it !in idAlphabet }, "$name is made of id characters only")
    }

    @Test
    fun `no generated id holds one of the names, and the three letters of the old name are found in some`() {
        val random = SecureRandom()
        val ids = List(4000) { UUID.randomUUID().toString() } +
            List(4000) { Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes)) }

        assertEquals(emptyList(), ids.filter { id -> names.any { it in id } })
        assertTrue(ids.any { "ada" in it }, "the old name was not found in ${ids.size} ids, which is what made the case fail by chance")
    }
}

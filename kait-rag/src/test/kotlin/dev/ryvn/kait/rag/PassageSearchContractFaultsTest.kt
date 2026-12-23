@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.rag

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.rag.test.PassageSearchContract
import dev.ryvn.kait.rag.test.StoredDocument
import kotlin.test.Test
import kotlin.test.assertFailsWith

/** Runs contract cases on indexes with one fault each: a contract that a broken index passes checks nothing. */
class PassageSearchContractFaultsTest {
    /** A correct index whose parts a fault replaces. */
    private open class ListIndex(protected val all: List<Passage>) : PassageSearch {
        open fun inScope(passage: Passage, scope: SearchScope) = scope.admits(passage.scope)

        open fun offset(cursor: String, query: String, scope: SearchScope) = PassageCursor.positionOf(cursor, query, scope).toInt()

        override suspend fun search(query: String, scope: SearchScope, limit: Int, cursor: String?): PassagePage {
            val offset = cursor?.let { offset(it, query, scope) } ?: 0
            val found = all.filter { inScope(it, scope) }.drop(offset)
            val next = if (found.size > limit) PassageCursor.of("${offset + limit}", query, scope) else null
            return PassagePage(found.take(limit), next)
        }

        override suspend fun fetch(id: String, scope: SearchScope): Passage? = all.find { it.id == id && inScope(it, scope) }
    }

    private class Contract(private val index: (List<Passage>) -> PassageSearch) : PassageSearchContract() {
        override suspend fun searchOver(documents: List<StoredDocument>): PassageSearch =
            index(documents.map { Passage("${it.documentId}#0", it.documentId, "page 1", it.text, it.scope) })
    }

    private fun assertCaught(index: (List<Passage>) -> PassageSearch, case: Contract.() -> Unit) {
        Contract { ListIndex(it) }.case()
        assertFailsWith<AssertionError> { Contract(index).case() }
    }

    @Test
    fun `pairs joined with OR are caught`() = assertCaught({
        object : ListIndex(it) {
            override fun inScope(passage: Passage, scope: SearchScope) =
                scope.pairs.any { (key, value) -> passage.scope.pairs[key] == value }
        }
    }) { `the pairs of a scope are joined with AND`() }

    @Test
    fun `fetch without the scope is caught`() = assertCaught({
        object : ListIndex(it) {
            override suspend fun fetch(id: String, scope: SearchScope) = all.find { passage -> passage.id == id }
        }
    }) { `a forged id of another tenant is refused like an id that never existed`() }

    @Test
    fun `a cache without the scope in its key is caught`() = assertCaught({
        object : ListIndex(it) {
            val cache = mutableMapOf<String, PassagePage>()

            override suspend fun search(query: String, scope: SearchScope, limit: Int, cursor: String?) =
                cache.getOrPut("$query $limit $cursor") { super.search(query, scope, limit, cursor) }
        }
    }) { `the same query in another scope never gets the first scope's passages`() }

    @Test
    fun `a cursor that any caller can use is caught`() = assertCaught({
        object : ListIndex(it) {
            override fun offset(cursor: String, query: String, scope: SearchScope) = cursor.substringAfter('.').toInt()
        }
    }) { `a cursor from another scope is refused`() }

    @Test
    fun `the request's scope copied onto a foreign passage is caught`() = assertCaught({
        object : ListIndex(it) {
            override suspend fun search(query: String, scope: SearchScope, limit: Int, cursor: String?) =
                PassagePage(all.take(limit).map { passage -> passage.withScope(scope) })
        }
    }) { `a search returns only what its scope admits`() }
}

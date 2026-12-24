@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.rag

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.rag.test.PassageSearchContract
import dev.ryvn.kait.rag.test.StoredDocument
import org.opentest4j.TestAbortedException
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

        open fun isAt(passage: Passage, locator: String) = passage.locator == locator

        override suspend fun fetchAt(locator: String, scope: SearchScope, limit: Int, documentIds: Set<String>?): List<Passage> =
            all.filter { isAt(it, locator) && inScope(it, scope) && (documentIds == null || it.documentId in documentIds) }.take(limit)
    }

    private class Contract(private val index: (List<Passage>) -> PassageSearch) : PassageSearchContract() {
        override suspend fun searchOver(documents: List<StoredDocument>): PassageSearch =
            index(documents.mapIndexed { i, it -> Passage("${it.documentId}#$i", it.documentId, it.locator, it.text, it.scope) })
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

    @Test
    fun `a read by locator without the scope is caught`() = assertCaught({
        object : ListIndex(it) {
            override suspend fun fetchAt(locator: String, scope: SearchScope, limit: Int, documentIds: Set<String>?) =
                all.filter { passage -> isAt(passage, locator) }.take(limit)
        }
    }) { `a read by locator returns what the scope has at that place`() }

    @Test
    fun `a read by locator that copies the request's scope is caught`() = assertCaught({
        object : ListIndex(it) {
            override suspend fun fetchAt(locator: String, scope: SearchScope, limit: Int, documentIds: Set<String>?) =
                super.fetchAt(locator, scope, limit, documentIds).map { passage -> passage.withScope(scope) }
        }
    }) { `a read by locator returns what the scope has at that place`() }

    @Test
    fun `a locator matched by its start, by its letters or in the text is caught`() {
        val loose = listOf<(Passage, String) -> Boolean>(
            { passage, locator -> passage.locator.startsWith(locator) },
            { passage, locator -> passage.locator.equals(locator, ignoreCase = true) },
            { passage, locator -> passage.locator == locator || locator in passage.text },
        )
        for (matches in loose) {
            assertCaught({
                object : ListIndex(it) {
                    override fun isAt(passage: Passage, locator: String) = matches(passage, locator)
                }
            }) { `a read by locator returns what the scope has at that place`() }
        }
    }

    @Test
    fun `an index that answers nothing where it cannot look is caught`() = assertCaught({
        object : ListIndex(it) {
            override suspend fun fetchAt(locator: String, scope: SearchScope, limit: Int, documentIds: Set<String>?) = emptyList<Passage>()
        }
    }) { `a read by locator returns what the scope has at that place`() }

    @Test
    fun `a limit applied before a condition of a read by locator is caught`() {
        val early = listOf<(List<Passage>, String, SearchScope, Int, Set<String>?) -> List<Passage>>(
            { all, locator, scope, limit, ids ->
                all.filter { it.locator == locator }.take(limit).filter { scope.admits(it.scope) && (ids == null || it.documentId in ids) }
            },
            { all, locator, scope, limit, ids ->
                all.filter { scope.admits(it.scope) }.take(limit).filter { it.locator == locator && (ids == null || it.documentId in ids) }
            },
            { all, locator, scope, limit, ids ->
                all.filter { it.locator == locator && scope.admits(it.scope) }.take(limit).filter { ids == null || it.documentId in ids }
            },
        )
        for (read in early) {
            assertCaught({
                object : ListIndex(it) {
                    override suspend fun fetchAt(locator: String, scope: SearchScope, limit: Int, documentIds: Set<String>?) =
                        read(all, locator, scope, limit, documentIds)
                }
            }) { `the limit of a read by locator counts matches only`() }
        }
    }

    @Test
    fun `a read by locator over its limit is caught`() = assertCaught({
        object : ListIndex(it) {
            override suspend fun fetchAt(locator: String, scope: SearchScope, limit: Int, documentIds: Set<String>?) =
                super.fetchAt(locator, scope, Int.MAX_VALUE, documentIds)
        }
    }) { `the limit of a read by locator counts matches only`() }

    @Test
    fun `a read by locator that ignores the document ids or trusts them is caught`() {
        val wrong = listOf<(List<Passage>, String, SearchScope, Int, Set<String>?) -> List<Passage>>(
            { all, locator, scope, limit, _ -> all.filter { it.locator == locator && scope.admits(it.scope) }.take(limit) },
            { all, locator, scope, limit, ids ->
                all.filter { it.locator == locator && if (ids == null) scope.admits(it.scope) else it.documentId in ids }.take(limit)
            },
        )
        for (read in wrong) {
            assertCaught({
                object : ListIndex(it) {
                    override suspend fun fetchAt(locator: String, scope: SearchScope, limit: Int, documentIds: Set<String>?) =
                        read(all, locator, scope, limit, documentIds)
                }
            }) { `a read by locator keeps to the documents it names and to the scope`() }
        }
    }

    @Test
    fun `an index without a read by locator skips its cases and passes the others`() {
        class SearchAndFetch(private val index: PassageSearch) : PassageSearch {
            override suspend fun search(query: String, scope: SearchScope, limit: Int, cursor: String?) = index.search(query, scope, limit, cursor)

            override suspend fun fetch(id: String, scope: SearchScope) = index.fetch(id, scope)
        }
        val contract = Contract { SearchAndFetch(ListIndex(it)) }

        contract.`a search returns only what its scope admits`()
        assertFailsWith<TestAbortedException> { contract.`a read by locator returns what the scope has at that place`() }
        assertFailsWith<TestAbortedException> { contract.`the limit of a read by locator counts matches only`() }
        assertFailsWith<TestAbortedException> { contract.`a read by locator keeps to the documents it names and to the scope`() }
    }
}

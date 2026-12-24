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

        override val abilities: Set<PassageAbility> = PassageAbility.entries.toSet()

        open fun contains(text: String, term: String) =
            Regex(term.split(Regex("\\s+")).joinToString("\\s+") { Regex.escape(it) }, RegexOption.IGNORE_CASE).containsMatchIn(text)

        open fun matching(terms: List<String>, scope: SearchScope, documentIds: Set<String>?) = all.filter { passage ->
            inScope(passage, scope) &&
                (documentIds == null || passage.documentId in documentIds) &&
                terms.any { contains(passage.text, it) }
        }

        open fun offset(cursor: String, terms: List<String>, scope: SearchScope, documentIds: Set<String>?) =
            PassageCursor.positionOf(cursor, terms, scope, documentIds).toInt()

        override suspend fun findText(
            terms: List<String>,
            scope: SearchScope,
            limit: Int,
            cursor: String?,
            documentIds: Set<String>?,
        ): PassageMatches {
            val offset = cursor?.let { offset(it, terms, scope, documentIds) } ?: 0
            val found = matching(terms, scope, documentIds)
            val next = if (found.size > offset + limit) PassageCursor.of("${offset + limit}", terms, scope, documentIds) else null
            return PassageMatches(found.drop(offset).take(limit), found.size, next)
        }

        open fun offset(cursor: String, scope: SearchScope) = PassageCursor.positionOf(cursor, scope).toInt()

        override suspend fun listDocuments(scope: SearchScope, limit: Int, cursor: String?): DocumentPage {
            val offset = cursor?.let { offset(it, scope) } ?: 0
            val found = all.filter { inScope(it, scope) }.map { IndexedDocument(it.documentId, 1, it.scope) }.drop(offset)
            return DocumentPage(found.take(limit), if (found.size > limit) PassageCursor.of("${offset + limit}", scope) else null)
        }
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
    fun `an index that ranks before it applies the scope is caught unless it marks its pages`() {
        class Approximate(all: List<Passage>, val marked: Boolean) : ListIndex(all) {
            override suspend fun search(query: String, scope: SearchScope, limit: Int, cursor: String?) =
                PassagePage(all.take(40).filter { inScope(it, scope) }.take(limit)).withMayBeIncomplete(marked)
        }
        val case: Contract.() -> Unit = {
            `a small scope beside a large one is found whole or the page is marked as possibly incomplete`()
        }

        assertCaught({ Approximate(it, marked = false) }, case)
        Contract { Approximate(it, marked = true) }.case()
        Contract { Approximate(it, marked = true) }.`nothing found is an empty page`()
    }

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
    fun `a text search that is a pattern, minds the case or wants every term is caught`() {
        val wrong = listOf<Pair<(String, String) -> Boolean, Contract.() -> Unit>>(
            { text: String, term: String -> text.contains(term, ignoreCase = false) } to
                { `a text search finds every passage of the scope with one of its terms`() },
            { text: String, term: String -> Regex(term.replace("(", "\\(").replace("*", "\\*"), RegexOption.IGNORE_CASE).containsMatchIn(text) } to
                { `a term is literal text`() },
            { text: String, term: String -> text.contains(term, ignoreCase = true) } to { `a term is found across a line break`() },
        )
        for ((matches, case) in wrong) {
            assertCaught({
                object : ListIndex(it) {
                    override fun contains(text: String, term: String) = matches(text, term)
                }
            }, case)
        }
        assertCaught({
            object : ListIndex(it) {
                override fun matching(terms: List<String>, scope: SearchScope, documentIds: Set<String>?) =
                    super.matching(terms, scope, documentIds).filter { passage -> terms.all { term -> contains(passage.text, term) } }
            }
        }) { `a text search finds every passage of the scope with one of its terms`() }
    }

    @Test
    fun `a text search without the scope, on a later page too, is caught`() {
        assertCaught({
            object : ListIndex(it) {
                override fun matching(terms: List<String>, scope: SearchScope, documentIds: Set<String>?) =
                    all.filter { passage -> terms.any { term -> contains(passage.text, term) } }
            }
        }) { `a text search finds every passage of the scope with one of its terms`() }
        assertCaught({
            object : ListIndex(it) {
                override suspend fun findText(terms: List<String>, scope: SearchScope, limit: Int, cursor: String?, documentIds: Set<String>?) =
                    if (cursor == null) {
                        super.findText(terms, scope, limit, null, documentIds)
                    } else {
                        PassageMatches(all.drop(offset(cursor, terms, scope, documentIds)).take(limit), 5)
                    }
            }
        }) { `pages of a text search give every match once and in one order`() }
        assertCaught({
            object : ListIndex(it) {
                override fun matching(terms: List<String>, scope: SearchScope, documentIds: Set<String>?) =
                    super.matching(terms, scope, null).filter { passage -> documentIds == null || passage.documentId.endsWith("1") }
            }
        }) { `a text search keeps to the documents it names and to the scope`() }
    }

    @Test
    fun `a total of the page and an order that changes are caught`() {
        assertCaught({
            object : ListIndex(it) {
                override suspend fun findText(terms: List<String>, scope: SearchScope, limit: Int, cursor: String?, documentIds: Set<String>?) =
                    super.findText(terms, scope, limit, cursor, documentIds).let { page -> page.withTotal(page.passages.size) }
            }
        }) { `pages of a text search give every match once and in one order`() }
        assertCaught({
            object : ListIndex(it) {
                override suspend fun findText(terms: List<String>, scope: SearchScope, limit: Int, cursor: String?, documentIds: Set<String>?) =
                    super.findText(terms, scope, limit, cursor, documentIds).let { page -> page.withPassages(page.passages.reversed()) }
            }
        }) { `pages of a text search give every match once and in one order`() }
    }

    @Test
    fun `cursors of a text search or a list that any call can use are caught`() {
        assertCaught({
            object : ListIndex(it) {
                override fun offset(cursor: String, terms: List<String>, scope: SearchScope, documentIds: Set<String>?) =
                    cursor.substringAfter('.').toInt()
            }
        }) { `a cursor of another text search is refused`() }
        assertCaught({
            object : ListIndex(it) {
                override fun offset(cursor: String, scope: SearchScope) = cursor.substringAfter('.').toInt()
            }
        }) { `a cursor of another list of documents is refused`() }
    }

    @Test
    fun `a list of every tenant's documents or with the request's scope is caught`() {
        assertCaught({
            object : ListIndex(it) {
                override suspend fun listDocuments(scope: SearchScope, limit: Int, cursor: String?) =
                    DocumentPage(all.map { passage -> IndexedDocument(passage.documentId, 1, passage.scope) })
            }
        }) { `the list has the documents of the scope`() }
        assertCaught({
            object : ListIndex(it) {
                override suspend fun listDocuments(scope: SearchScope, limit: Int, cursor: String?) =
                    super.listDocuments(scope, limit, cursor).let { page -> page.withDocuments(page.documents.map { it.withScope(scope) }) }
            }
        }) { `the list has the documents of the scope`() }
        assertCaught({
            object : ListIndex(it) {
                override suspend fun listDocuments(scope: SearchScope, limit: Int, cursor: String?) =
                    super.listDocuments(scope, limit, cursor).withNextCursor(null)
            }
        }) { `pages of the list give every document once and in one order`() }
    }

    @Test
    fun `an index without the optional functions skips their cases and passes the others`() {
        open class SearchAndFetch(private val index: PassageSearch) : PassageSearch {
            override suspend fun search(query: String, scope: SearchScope, limit: Int, cursor: String?) = index.search(query, scope, limit, cursor)

            override suspend fun fetch(id: String, scope: SearchScope) = index.fetch(id, scope)
        }
        val contract = Contract { SearchAndFetch(ListIndex(it)) }
        val optional = listOf<Contract.() -> Unit>(
            { `a read by locator returns what the scope has at that place`() },
            { `the limit of a read by locator counts matches only`() },
            { `a read by locator keeps to the documents it names and to the scope`() },
            { `a text search finds every passage of the scope with one of its terms`() },
            { `a term is literal text`() },
            { `a term is found across a line break`() },
            { `pages of a text search give every match once and in one order`() },
            { `a cursor of another text search is refused`() },
            { `a text search keeps to the documents it names and to the scope`() },
            { `the list has the documents of the scope`() },
            { `pages of the list give every document once and in one order`() },
            { `a cursor of another list of documents is refused`() },
        )

        contract.`a search returns only what its scope admits`()
        optional.forEach { case -> assertFailsWith<TestAbortedException> { contract.case() } }

        val claiming = Contract {
            object : SearchAndFetch(ListIndex(it)) {
                override val abilities = PassageAbility.entries.toSet()
            }
        }
        optional.forEach { case -> assertFailsWith<UnsupportedOperationException> { claiming.case() } }
    }
}

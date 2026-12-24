@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.rag

import dev.ryvn.kait.ExperimentalKaitApi
import java.security.MessageDigest

/**
 * Experimental: which passages a call may see, as exact key and value pairs, such as
 * `SearchScope("tenant" to user.tenant, "project" to user.project)`. Build it from what the application knows about
 * the caller, never from model output or a request body. It is never empty and there is no "everything" scope: an
 * empty map, a blank key or value, or one key with two values is refused with [IllegalArgumentException].
 */
@ExperimentalKaitApi
public class SearchScope(pairs: Map<String, String>) {
    /** The pairs; a passage is in scope only if it was stored with every one of them. */
    public val pairs: Map<String, String> = pairs.toMap()

    /** Scope of [first] and [more] pairs, joined with AND. */
    public constructor(first: Pair<String, String>, vararg more: Pair<String, String>) : this(distinctPairs(first, more))

    init {
        require(this.pairs.isNotEmpty()) {
            "A search scope has no pairs, so it would admit every document. Name whose documents these are, " +
                "for example SearchScope(\"tenant\" to tenantId)."
        }
        val blank = this.pairs.entries.firstOrNull { (key, value) -> key.isBlank() || value.isBlank() }
        require(blank == null) {
            "The search scope pair '${blank?.key}' has a blank key or value. Refuse the caller before the search " +
                "when the application does not know its tenant or user."
        }
    }

    /** True when a passage stored under [stored] is in this scope: it has every pair, compared whole and case-sensitively. */
    public fun admits(stored: SearchScope): Boolean = pairs.all { (key, value) -> stored.pairs[key] == value }

    override fun equals(other: Any?): Boolean = other is SearchScope && pairs == other.pairs

    override fun hashCode(): Int = pairs.hashCode()

    override fun toString(): String = "SearchScope($pairs)"
}

private fun distinctPairs(first: Pair<String, String>, more: Array<out Pair<String, String>>): Map<String, String> {
    val all = listOf(first) + more
    val pairs = all.toMap()
    val twice = all.firstOrNull { (key, value) -> pairs[key] != value }
    require(twice == null) {
        "The search scope names '${twice?.first}' with two values. Pairs are joined with AND: pass each key once."
    }
    return pairs
}

/**
 * Experimental: one piece of a document, as an index stores and returns it. A plain class: changed copies come from
 * the `with` functions. [id], [documentId] and [locator] are 1 to 256 characters without control characters, and
 * [text] is not blank; anything else is refused with [IllegalArgumentException].
 */
@ExperimentalKaitApi
public class Passage private constructor(
    /** Stable id: the same text at the same place of the same document keeps it across searches and re-indexing. */
    public val id: String,
    /** Id of the document the passage is from. */
    public val documentId: String,
    /** Where in the document, in words a reader can follow, such as `page 4`. */
    public val locator: String,
    /** The passage as the document has it. */
    public val text: String,
    /** The scope the passage was stored under. An index reads it from the stored record and never copies the request's. */
    public val scope: SearchScope,
    /**
     * False for a note about documents that is not text of one, such as which pages could not be read. The model gets it
     * marked `"citable":false`, and [sources] leaves it out, so a citation of it is one without a source.
     */
    public val citable: Boolean,
) {
    /** A passage of a document, which an answer may cite; [withCitable] makes a note of it. */
    public constructor(id: String, documentId: String, locator: String, text: String, scope: SearchScope) :
        this(id, documentId, locator, text, scope, citable = true)

    init {
        requireName("passage id", id)
        requireName("document id", documentId)
        requireName("locator", locator)
        require(text.isNotBlank()) { "Passage '$id' has no text. Leave blank passages out of the index." }
    }

    /** First 16 hex digits of the SHA-256 of [text] in UTF-8: changes whenever the text does. */
    public val contentHash: String get() = digest(text).take(16)

    /** Returns a copy with [id] replaced. */
    public fun withId(id: String): Passage = Passage(id, documentId, locator, text, scope, citable)

    /** Returns a copy with [documentId] replaced. */
    public fun withDocumentId(documentId: String): Passage = Passage(id, documentId, locator, text, scope, citable)

    /** Returns a copy with [locator] replaced. */
    public fun withLocator(locator: String): Passage = Passage(id, documentId, locator, text, scope, citable)

    /** Returns a copy with [text] replaced. */
    public fun withText(text: String): Passage = Passage(id, documentId, locator, text, scope, citable)

    /** Returns a copy with [scope] replaced. */
    public fun withScope(scope: SearchScope): Passage = Passage(id, documentId, locator, text, scope, citable)

    /** Returns a copy with [citable] replaced. */
    public fun withCitable(citable: Boolean): Passage = Passage(id, documentId, locator, text, scope, citable)

    override fun equals(other: Any?): Boolean =
        other is Passage &&
            id == other.id &&
            documentId == other.documentId &&
            locator == other.locator &&
            text == other.text &&
            scope == other.scope &&
            citable == other.citable

    override fun hashCode(): Int = listOf(id, documentId, locator, text, scope, citable).hashCode()

    override fun toString(): String =
        "Passage(id=$id, documentId=$documentId, locator=$locator, text=$text, scope=$scope, citable=$citable)"
}

/**
 * Experimental: one page of search results, best match first. No passages means the search finished and found
 * nothing, unless [mayBeIncomplete] is true; it never stands for a failure. A page without passages has no [nextCursor].
 */
@ExperimentalKaitApi
public class PassagePage private constructor(
    /** The passages found, best match first. */
    public val passages: List<Passage>,
    /** Cursor for the next page of the same query in the same scope, or null when this is the last. */
    public val nextCursor: String?,
    /**
     * True when the index may not have looked at every passage of the scope, as one that ranks approximately: a match can
     * be missing from this page. With no passage on it, [searchTools] then tells the model so, not that nothing matched.
     */
    public val mayBeIncomplete: Boolean,
) {
    /** A page of a search that looked at every passage of the scope; [withMayBeIncomplete] marks one that may not have. */
    public constructor(passages: List<Passage>, nextCursor: String? = null) :
        this(passages, nextCursor, mayBeIncomplete = false)

    init {
        require(passages.isNotEmpty() || nextCursor == null) {
            "A page without passages has a next cursor. An empty page means nothing was found: return it without a cursor."
        }
    }

    /** Returns a copy with [passages] replaced. */
    public fun withPassages(passages: List<Passage>): PassagePage = PassagePage(passages, nextCursor, mayBeIncomplete)

    /** Returns a copy with [nextCursor] replaced. */
    public fun withNextCursor(nextCursor: String?): PassagePage = PassagePage(passages, nextCursor, mayBeIncomplete)

    /** Returns a copy with [mayBeIncomplete] replaced. */
    public fun withMayBeIncomplete(mayBeIncomplete: Boolean): PassagePage = PassagePage(passages, nextCursor, mayBeIncomplete)

    override fun equals(other: Any?): Boolean =
        other is PassagePage &&
            passages == other.passages &&
            nextCursor == other.nextCursor &&
            mayBeIncomplete == other.mayBeIncomplete

    override fun hashCode(): Int = listOf(passages, nextCursor, mayBeIncomplete).hashCode()

    override fun toString(): String =
        "PassagePage(passages=$passages, nextCursor=$nextCursor, mayBeIncomplete=$mayBeIncomplete)"
}

/**
 * Experimental: one page of what [PassageSearch.findText] found, in document order, with the number of all matches. No
 * passages means that nothing matched; such a page has a [total] of 0 and no [nextCursor].
 */
@ExperimentalKaitApi
public class PassageMatches private constructor(
    /** The matches on this page, in document order. A note that is no match, not [Passage.citable], may stand at the end. */
    public val passages: List<Passage>,
    /** How many passages of the scope match, on all pages together. It counts passages, not pages or occurrences. */
    public val total: Int,
    /** Cursor for the next page of the same terms in the same scope, or null when this is the last. */
    public val nextCursor: String?,
    /** True when the index stopped counting at [total], 1 or more, so there are at least that many. */
    public val totalIsAtLeast: Boolean,
) {
    /** A page of an exact [total]; [withTotalIsAtLeast] marks one where the index stopped counting. */
    public constructor(passages: List<Passage>, total: Int, nextCursor: String? = null) :
        this(passages, total, nextCursor, totalIsAtLeast = false)

    init {
        require(passages.isNotEmpty() || (nextCursor == null && total == 0)) {
            "A page without passages has a next cursor or a total of $total. An empty page means that nothing matched: " +
                "return it without a cursor and with a total of 0."
        }
        require(total > 0 || !totalIsAtLeast) {
            "The index stopped counting before it found a match, which is not that nothing matched. Throw instead of returning a page."
        }
        val shown = passages.count { it.citable }
        require(total >= shown) { "The total is $total, but this page alone has $shown matches. Count the matches of all pages." }
    }

    /** Returns a copy with [passages] replaced. */
    public fun withPassages(passages: List<Passage>): PassageMatches = PassageMatches(passages, total, nextCursor, totalIsAtLeast)

    /** Returns a copy with [total] replaced. */
    public fun withTotal(total: Int): PassageMatches = PassageMatches(passages, total, nextCursor, totalIsAtLeast)

    /** Returns a copy with [nextCursor] replaced. */
    public fun withNextCursor(nextCursor: String?): PassageMatches = PassageMatches(passages, total, nextCursor, totalIsAtLeast)

    /** Returns a copy with [totalIsAtLeast] replaced. */
    public fun withTotalIsAtLeast(totalIsAtLeast: Boolean): PassageMatches =
        PassageMatches(passages, total, nextCursor, totalIsAtLeast)

    override fun equals(other: Any?): Boolean =
        other is PassageMatches &&
            passages == other.passages &&
            total == other.total &&
            nextCursor == other.nextCursor &&
            totalIsAtLeast == other.totalIsAtLeast

    override fun hashCode(): Int = listOf(passages, total, nextCursor, totalIsAtLeast).hashCode()

    override fun toString(): String =
        "PassageMatches(passages=$passages, total=$total, nextCursor=$nextCursor, totalIsAtLeast=$totalIsAtLeast)"
}

/**
 * Experimental: a document as [PassageSearch.listDocuments] lists it. A plain class: changed copies come from the `with`
 * functions. [id], [name] and [firstLocator] are 1 to 256 characters without control characters, and [passageCount] is 1
 * or more; anything else is refused with [IllegalArgumentException].
 */
@ExperimentalKaitApi
public class IndexedDocument private constructor(
    /** Id of the document, the [Passage.documentId] of its passages. */
    public val id: String,
    /** How many passages the index has of it. */
    public val passageCount: Int,
    /** The scope it was stored under. An index reads it from the stored record and never copies the request's. */
    public val scope: SearchScope,
    /** A name for people, when the index keeps one beside the [id]. */
    public val name: String?,
    /** The locator of its first passage, when the index knows it: it shows how the places of this document are written. */
    public val firstLocator: String?,
) {
    /** A document with an id alone; [withName] and [withFirstLocator] add what else the index knows. */
    public constructor(id: String, passageCount: Int, scope: SearchScope) :
        this(id, passageCount, scope, name = null, firstLocator = null)

    init {
        requireName("document id", id)
        name?.let { requireName("document name", it) }
        firstLocator?.let { requireName("locator", it) }
        require(passageCount > 0) { "Document '$id' has $passageCount passages. Leave out a document without any." }
    }

    /** Returns a copy with [id] replaced. */
    public fun withId(id: String): IndexedDocument = IndexedDocument(id, passageCount, scope, name, firstLocator)

    /** Returns a copy with [passageCount] replaced. */
    public fun withPassageCount(passageCount: Int): IndexedDocument = IndexedDocument(id, passageCount, scope, name, firstLocator)

    /** Returns a copy with [scope] replaced. */
    public fun withScope(scope: SearchScope): IndexedDocument = IndexedDocument(id, passageCount, scope, name, firstLocator)

    /** Returns a copy with [name] replaced. */
    public fun withName(name: String?): IndexedDocument = IndexedDocument(id, passageCount, scope, name, firstLocator)

    /** Returns a copy with [firstLocator] replaced. */
    public fun withFirstLocator(firstLocator: String?): IndexedDocument =
        IndexedDocument(id, passageCount, scope, name, firstLocator)

    override fun equals(other: Any?): Boolean =
        other is IndexedDocument &&
            id == other.id &&
            passageCount == other.passageCount &&
            scope == other.scope &&
            name == other.name &&
            firstLocator == other.firstLocator

    override fun hashCode(): Int = listOf(id, passageCount, scope, name, firstLocator).hashCode()

    override fun toString(): String =
        "IndexedDocument(id=$id, passageCount=$passageCount, scope=$scope, name=$name, firstLocator=$firstLocator)"
}

/**
 * Experimental: one page of [PassageSearch.listDocuments]. No documents means that the scope holds none; such a page has
 * no [nextCursor].
 */
@ExperimentalKaitApi
public class DocumentPage(
    /** The documents, in an order that the index keeps from page to page. */
    public val documents: List<IndexedDocument>,
    /** Cursor for the next page in the same scope, or null when this is the last. */
    public val nextCursor: String? = null,
) {
    init {
        require(documents.isNotEmpty() || nextCursor == null) {
            "A page without documents has a next cursor. An empty page means that there are none: return it without a cursor."
        }
    }

    /** Returns a copy with [documents] replaced. */
    public fun withDocuments(documents: List<IndexedDocument>): DocumentPage = DocumentPage(documents, nextCursor)

    /** Returns a copy with [nextCursor] replaced. */
    public fun withNextCursor(nextCursor: String?): DocumentPage = DocumentPage(documents, nextCursor)

    override fun equals(other: Any?): Boolean =
        other is DocumentPage && documents == other.documents && nextCursor == other.nextCursor

    override fun hashCode(): Int = listOf(documents, nextCursor).hashCode()

    override fun toString(): String = "DocumentPage(documents=$documents, nextCursor=$nextCursor)"
}

/** Experimental: what a [PassageSearch] can do beside `search` and `fetch`. [searchTools] offers a tool for each. */
@ExperimentalKaitApi
public enum class PassageAbility {
    /** [PassageSearch.findText]: every passage with a term, and how many there are. */
    FindText,

    /** [PassageSearch.listDocuments]: the documents of a scope. */
    ListDocuments,

    /** [PassageSearch.fetchAt]: the passages at one place. */
    FetchAt,
}

/**
 * Experimental: the one interface a document index implements for [searchTools]. The index can be anything: keywords,
 * vectors, a search service. [search] and [fetch] are all it must have; the others are optional, and [abilities] says
 * which it has. Extend `PassageSearchContract` (this module's test fixtures) to check the rules:
 *
 * - The scope is joined with AND to every other condition, inside the index: filtering the best hits afterwards loses
 *   passages. It applies to each call again, [fetch], [fetchAt] and later pages included; a cache has the scope in its
 *   key.
 * - An empty page means nothing was found. Any failure throws, a partial one too; it is never an empty page. An index
 *   that may pass over passages without an error, such as an approximate one, marks its pages with
 *   [PassagePage.withMayBeIncomplete].
 * - Calls run concurrently, for different callers.
 */
@ExperimentalKaitApi
public interface PassageSearch {
    /**
     * Which of the optional functions this index has, none by default. [searchTools] reads it once, when the tools are
     * registered, and offers the model no tool for one that is not here. An index that wraps another one returns the
     * other's and passes the calls on; one that returns fewer takes those tools from the model.
     */
    public val abilities: Set<PassageAbility> get() = emptySet()

    /**
     * Returns at most [limit] (1 or more) passages in [scope] that match [query], best first. [cursor] is null for
     * the first page, then [PassagePage.nextCursor] of the page before, with the same [query] and [scope]: a cursor
     * of another query or scope, or one this index did not make, throws [CursorRefusedException] ([PassageCursor]
     * does that check). A page that may lack a match because the index did not look at every passage of [scope] says so
     * with [PassagePage.mayBeIncomplete].
     */
    public suspend fun search(query: String, scope: SearchScope, limit: Int, cursor: String? = null): PassagePage

    /**
     * Returns the passage with this [id] if it is in [scope], else null. An id of someone else's passage and an id
     * that never existed get the same null, so the answer does not say which ids exist. A failure throws.
     */
    public suspend fun fetch(id: String, scope: SearchScope): Passage?

    /**
     * Returns the passages in [scope] whose [Passage.locator] is [locator], compared whole and case-sensitively, and with
     * [documentIds] only those of these documents. No query and no ranking, so no text in the index can hide one: this is
     * how `withPagesWithoutText` of `kait-rag-pdf` finds its report. At most [limit] (1 or more) come back; fewer than
     * [limit] are all there are, and none is an empty list. Return them in the order of the text when the index knows it:
     * the model reads them in the order given.
     *
     * Optional, with [PassageAbility.FetchAt]: the default throws [UnsupportedOperationException], which says that this
     * index cannot look, never that nothing is there. An index that wraps another one passes the call on.
     */
    public suspend fun fetchAt(
        locator: String,
        scope: SearchScope,
        limit: Int,
        documentIds: Set<String>? = null,
    ): List<Passage> = throw UnsupportedOperationException(
        "This PassageSearch cannot read passages by their locator, so nothing was looked up. Override fetchAt with a " +
            "filter on the stored locator, joined with AND to the scope.",
    )

    /**
     * Returns the passages in [scope] that contain at least one of [terms], and with [documentIds] only those of these
     * documents. No ranking: every match is on one of the pages, in document order, which is one document after the
     * other in an order that the index keeps, and in each the order of its text.
     *
     * - [terms] are 1 to 10 words or phrases, none of them blank. A term is literal text, never a pattern, and case does
     *   not matter. It matches inside a longer word too. A run of white space in it matches any run of white space, because
     *   the text of a file breaks its lines anywhere.
     * - [PassageMatches.total] counts the matches in [scope] on all pages. An index that stops counting at a bound says so
     *   with [PassageMatches.totalIsAtLeast].
     * - At most [limit] (1 or more) come back. [cursor] is null for the first page, then [PassageMatches.nextCursor] of the
     *   page before, with the same [terms], [scope] and [documentIds]: any other cursor throws [CursorRefusedException]
     *   ([PassageCursor] does that check).
     *
     * Optional, with [PassageAbility.FindText]: the default throws [UnsupportedOperationException]. An index that wraps
     * another one passes the call on.
     */
    public suspend fun findText(
        terms: List<String>,
        scope: SearchScope,
        limit: Int,
        cursor: String? = null,
        documentIds: Set<String>? = null,
    ): PassageMatches = throw UnsupportedOperationException(
        "This PassageSearch cannot look for a text, so nothing was searched. Override findText with a filter on the stored " +
            "text that ignores case, joined with AND to the scope, and add PassageAbility.FindText to abilities.",
    )

    /**
     * Returns the documents in [scope], at most [limit] (1 or more), in an order that the index keeps. A document stored
     * under two scopes that [scope] admits is listed for each. [cursor] is null for the first page, then
     * [DocumentPage.nextCursor] of the page before, with the same [scope]: any other cursor throws
     * [CursorRefusedException] ([PassageCursor] does that check).
     *
     * Optional, with [PassageAbility.ListDocuments]: the default throws [UnsupportedOperationException]. An index that
     * wraps another one passes the call on.
     */
    public suspend fun listDocuments(scope: SearchScope, limit: Int, cursor: String? = null): DocumentPage =
        throw UnsupportedOperationException(
            "This PassageSearch cannot list its documents, so none were read. Override listDocuments with the scope as the " +
                "filter, and add PassageAbility.ListDocuments to abilities.",
        )
}

/**
 * Experimental: builds cursors that are bound to the scope and to the query, terms or list they were made for, for
 * authors of a [PassageSearch]. The binding is a check against mix-ups, not a signature: the model sees the cursor and
 * could write one, so the index applies the scope to every page all the same, and the position holds nothing secret.
 */
@ExperimentalKaitApi
public object PassageCursor {
    /** Returns the cursor for [position], an offset or a key the index chooses, of [query] in [scope]. */
    public fun of(position: String, query: String, scope: SearchScope): String = cursor(position, binding(query, scope))

    /** Returns the cursor for [position] of a [PassageSearch.findText] with [terms], in any order, and [documentIds]. */
    public fun of(position: String, terms: List<String>, scope: SearchScope, documentIds: Set<String>? = null): String =
        cursor(position, binding(terms, scope, documentIds))

    /** Returns the cursor for [position] of a [PassageSearch.listDocuments] in [scope]. */
    public fun of(position: String, scope: SearchScope): String = cursor(position, binding(scope))

    /** Returns the position in [cursor], or throws [CursorRefusedException] when it was not made for [query] in [scope]. */
    public fun positionOf(cursor: String, query: String, scope: SearchScope): String =
        position(
            cursor,
            binding(query, scope),
            "The cursor was not made for this query in this scope, so nothing was searched. " +
                "Pass the query unchanged with its cursor, or search again without a cursor.",
        )

    /** Returns the position in [cursor], or throws [CursorRefusedException] when it was made for anything else. */
    public fun positionOf(cursor: String, terms: List<String>, scope: SearchScope, documentIds: Set<String>? = null): String =
        position(
            cursor,
            binding(terms, scope, documentIds),
            "The cursor was not made for these terms and documents in this scope, so nothing was searched. " +
                "Pass the terms and documents unchanged with their cursor, or search again without a cursor.",
        )

    /** Returns the position in [cursor], or throws [CursorRefusedException] when it was not made for the list of [scope]. */
    public fun positionOf(cursor: String, scope: SearchScope): String =
        position(
            cursor,
            binding(scope),
            "The cursor was not made for the documents of this scope, so none were listed. " +
                "Pass the cursor of the page before, or list them again without a cursor.",
        )

    private fun cursor(position: String, binding: String): String {
        require(position.isNotBlank()) { "A cursor needs a position. Return no cursor on the last page." }
        return "$binding.$position"
    }

    private fun position(cursor: String, binding: String, refusal: String): String {
        val prefix = "$binding."
        if (!cursor.startsWith(prefix) || cursor.length == prefix.length) throw CursorRefusedException(refusal)
        return cursor.removePrefix(prefix)
    }

    private fun binding(query: String, scope: SearchScope): String = digest(query, *scope.canonical()).take(16)

    private fun binding(terms: List<String>, scope: SearchScope, documentIds: Set<String>?): String {
        val sorted = terms.toSortedSet()
        val ids = documentIds?.toSortedSet()
        return digest(
            "findText", "${sorted.size}", *sorted.toTypedArray(), "${ids?.size}", *ids.orEmpty().toTypedArray(), *scope.canonical(),
        ).take(16)
    }

    private fun binding(scope: SearchScope): String = digest("listDocuments", "", *scope.canonical()).take(16)
}

/**
 * Experimental: a [PassageSearch] refused a cursor: it is of another query, other terms or another scope, or the index did
 * not make it.
 */
@ExperimentalKaitApi
public class CursorRefusedException(message: String) : IllegalArgumentException(message)

internal fun SearchScope.canonical(): Array<String> =
    pairs.toSortedMap().flatMap { (key, value) -> listOf(key, value) }.toTypedArray()

/** SHA-256 in hex of [parts], each preceded by its length when there are several, so that no two lists share one. */
internal fun digest(vararg parts: String): String {
    val joined = if (parts.size == 1) parts[0] else parts.joinToString("") { "${it.length}:$it" }
    return MessageDigest.getInstance("SHA-256").digest(joined.toByteArray()).joinToString("") { "%02x".format(it) }
}

private const val MAX_NAME_CHARS = 256

/** The most terms of one [PassageSearch.findText]. */
internal const val MAX_TERMS = 10

private fun requireName(what: String, value: String) {
    require(value.isNotBlank() && value.length <= MAX_NAME_CHARS && value.none { it.isISOControl() }) {
        "The $what must be 1 to $MAX_NAME_CHARS characters, not blank and without control characters; " +
            "this one has ${value.length} characters."
    }
}

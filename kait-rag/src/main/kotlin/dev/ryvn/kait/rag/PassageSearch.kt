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
        requireName("id", id)
        requireName("documentId", documentId)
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
 * nothing; it never stands for a failure. A page without passages has no [nextCursor].
 */
@ExperimentalKaitApi
public class PassagePage(
    /** The passages found, best match first. */
    public val passages: List<Passage>,
    /** Cursor for the next page of the same query in the same scope, or null when this is the last. */
    public val nextCursor: String? = null,
) {
    init {
        require(passages.isNotEmpty() || nextCursor == null) {
            "A page without passages has a next cursor. An empty page means nothing was found: return it without a cursor."
        }
    }

    /** Returns a copy with [passages] replaced. */
    public fun withPassages(passages: List<Passage>): PassagePage = PassagePage(passages, nextCursor)

    /** Returns a copy with [nextCursor] replaced. */
    public fun withNextCursor(nextCursor: String?): PassagePage = PassagePage(passages, nextCursor)

    override fun equals(other: Any?): Boolean =
        other is PassagePage && passages == other.passages && nextCursor == other.nextCursor

    override fun hashCode(): Int = listOf(passages, nextCursor).hashCode()

    override fun toString(): String = "PassagePage(passages=$passages, nextCursor=$nextCursor)"
}

/**
 * Experimental: the one interface a document index implements for [searchTools]. The index can be anything: keywords,
 * vectors, a search service. Extend `PassageSearchContract` (this module's test fixtures) to check the rules:
 *
 * - The scope is joined with AND to every other condition, inside the index: filtering the best hits afterwards loses
 *   passages. It applies to each call again, [fetch], [fetchAt] and later pages included; a cache has the scope in its
 *   key.
 * - An empty page means nothing was found. Any failure throws, a partial one too; it is never an empty page.
 * - Calls run concurrently, for different callers.
 */
@ExperimentalKaitApi
public interface PassageSearch {
    /**
     * Returns at most [limit] (1 or more) passages in [scope] that match [query], best first. [cursor] is null for
     * the first page, then [PassagePage.nextCursor] of the page before, with the same [query] and [scope]: a cursor
     * of another query or scope, or one this index did not make, throws [CursorRefusedException] ([PassageCursor]
     * does that check).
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
     * how `withPagesWithoutText` of `kait-rag-pdf` finds its report. At most [limit] (1 or more) come back, in any order;
     * fewer than [limit] are all there are, and none is an empty list.
     *
     * Optional: the default throws [UnsupportedOperationException], which says that this index cannot look, never that
     * nothing is there. An index that wraps another one passes the call on.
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
}

/**
 * Experimental: builds cursors that are bound to the query and the scope they were made for, for authors of a
 * [PassageSearch]. The binding is a check against mix-ups, not a signature: the model sees the cursor and could write
 * one, so the index applies the scope to every page all the same, and the position holds nothing secret.
 */
@ExperimentalKaitApi
public object PassageCursor {
    /** Returns the cursor for [position], an offset or a key the index chooses, of [query] in [scope]. */
    public fun of(position: String, query: String, scope: SearchScope): String {
        require(position.isNotBlank()) { "A cursor needs a position. Return no cursor on the last page." }
        return binding(query, scope) + "." + position
    }

    /** Returns the position in [cursor], or throws [CursorRefusedException] when it was not made for [query] in [scope]. */
    public fun positionOf(cursor: String, query: String, scope: SearchScope): String {
        val prefix = binding(query, scope) + "."
        if (!cursor.startsWith(prefix) || cursor.length == prefix.length) {
            throw CursorRefusedException(
                "The cursor was not made for this query in this scope, so nothing was searched. " +
                    "Pass the query unchanged with its cursor, or search again without a cursor.",
            )
        }
        return cursor.removePrefix(prefix)
    }

    private fun binding(query: String, scope: SearchScope): String = digest(query, *scope.canonical()).take(16)
}

/** Experimental: a [PassageSearch] refused a cursor: it is of another query or scope, or the index did not make it. */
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

private fun requireName(what: String, value: String) {
    require(value.isNotBlank() && value.length <= MAX_NAME_CHARS && value.none { it.isISOControl() }) {
        "A passage's $what must be 1 to $MAX_NAME_CHARS characters, not blank and without control characters; " +
            "this one has ${value.length} characters."
    }
}

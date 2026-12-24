package dev.ryvn.kait

import java.io.InputStream
import java.time.Instant

/**
 * Experimental: where the bytes of files live, each under the run that owns it and the hash of its bytes. Kait's own
 * are `InMemoryFileStore` and `JdbcFileStore`; write one over object storage and prove it with `FileStoreContract` of
 * kait-test. Run ids and file ids are data: an implementation never builds a path or a statement from their text. A
 * failure of the storage is an exception from any of the four functions, never a null and never a file cut short.
 */
@ExperimentalKaitApi
public interface FileStore {
    /**
     * Stores the bytes [content] returns under ([runId], `file.id`), whole or not at all: no reader sees a part of a
     * file, also when this call is cancelled or its storage fails half way. A file that is already there is left as it
     * is and [content] is not called; else [content] may be called more than once, and what it returns is closed
     * here. Bytes that are not exactly `file.bytes` long, or whose SHA-256 is not `file.id`, throw
     * [IllegalArgumentException] and nothing is stored.
     */
    public suspend fun save(runId: String, file: FileContentPart, content: () -> InputStream)

    /**
     * The bytes stored under ([runId], [id]), or null when no such file is kept: never stored, deleted, or stored
     * under another run. The caller closes the stream; one that is deleted while it is read may fail with IOException.
     */
    public suspend fun open(runId: String, id: String): InputStream?

    /** Deletes the files [ids] of [runId], or every file of the run when [ids] is null, and returns how many there were. */
    public suspend fun delete(runId: String, ids: Set<String>? = null): Int

    /**
     * Up to [limit] files saved before [before], oldest first, those after [after] in that order when it is given:
     * pass the last file of one page to get the next. A file there for the whole listing is returned once.
     */
    public suspend fun saved(before: Instant, after: SavedFile? = null, limit: Int = 100): List<SavedFile>
}

/** Experimental: one file a [FileStore] holds, as [FileStore.saved] lists it. A plain class, so a field can be added later. */
@ExperimentalKaitApi
public class SavedFile(
    /** Id of the run the file is stored under. */
    public val runId: String,
    /** SHA-256 of the file's bytes in lower-case hex. */
    public val id: String,
    /** When the store saved it, by the store's clock. */
    public val savedAt: Instant,
) {
    /** Returns a copy with [runId] replaced. */
    public fun withRunId(runId: String): SavedFile = SavedFile(runId, id, savedAt)

    /** Returns a copy with [id] replaced. */
    public fun withId(id: String): SavedFile = SavedFile(runId, id, savedAt)

    /** Returns a copy with [savedAt] replaced. */
    public fun withSavedAt(savedAt: Instant): SavedFile = SavedFile(runId, id, savedAt)

    override fun equals(other: Any?): Boolean = other is SavedFile && runId == other.runId && id == other.id && savedAt == other.savedAt

    override fun hashCode(): Int = listOf(runId, id, savedAt).hashCode()

    override fun toString(): String = "SavedFile(runId=$runId, id=$id, savedAt=$savedAt)"
}

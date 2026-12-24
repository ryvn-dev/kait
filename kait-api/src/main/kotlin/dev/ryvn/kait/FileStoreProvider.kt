package dev.ryvn.kait

/**
 * Experimental: an execution store that has a file store over the same storage. An agent whose builder sets no
 * `fileStore` keeps its files there. The runtime finds this interface with an `is` check on the store it was given: a
 * store that wraps one and does not implement it hides it, and the agent then refuses the first file with KAIT-E247;
 * forward it with `override val fileStore: FileStore get() = inner.fileStore` (docs/stores.md, "Wrapping a store").
 */
@ExperimentalKaitApi
public interface FileStoreProvider {
    /** The file store over this store's storage; the same one on every call. */
    public val fileStore: FileStore
}

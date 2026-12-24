@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileStore
import dev.ryvn.kait.FileStoreProvider
import dev.ryvn.kait.KaitConfigurationException

/**
 * Where one agent keeps the bytes of files: what its builder [set]; else the file store of its [executionStore] when
 * that is a [FileStoreProvider]; else, without an execution store, memory. Decided at the first use, so building an
 * agent opens nothing.
 */
internal class AgentFiles(private val set: FileStore?, private val executionStore: ExecutionStore?) {
    private val followed: FileStore? by lazy {
        set ?: when (executionStore) {
            null -> InMemoryFileStore()
            is FileStoreProvider -> executionStore.fileStore
            else -> null
        }
    }

    /** The file store of the agent; KAIT-E247 when the execution store offers none and none was set. */
    fun store(): FileStore = followed ?: throw noFileStore(checkNotNull(executionStore))
}

/** KAIT-E247: [executionStore] offers no file store and the builder set none, so a file has nowhere to go. */
private fun noFileStore(executionStore: ExecutionStore): KaitConfigurationException = KaitConfigurationException(
    "KAIT-E247",
    "The agent's execution store, ${executionStore.javaClass.name}, offers no file store and the builder sets none, so the file " +
        "was not kept. Add fileStore = ... to the agent's builder, such as fileStore = JdbcFileStore(dataSource, dialect) or a " +
        "FileStore of your own; or make the execution store a FileStoreProvider: one that wraps a store of Kait forwards it with " +
        "override val fileStore: FileStore get() = inner.fileStore.",
)

/** The file store of [agent], an agent `createAgent` of this module built; where its first file is refused, this throws. */
internal fun fileStoreOf(agent: Agent<*>): FileStore {
    val built = requireNotNull(builtInAgent(agent)) { "fileStoreOf needs an agent that createAgent of kait-core built; got ${agent.javaClass.name}." }
    return built.files.store()
}
